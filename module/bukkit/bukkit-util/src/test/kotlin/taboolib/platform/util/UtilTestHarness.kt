package taboolib.platform.util

import org.bukkit.Bukkit
import org.bukkit.Color
import org.bukkit.GameMode
import org.bukkit.Keyed
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Registry
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.enchantments.Enchantment
import org.bukkit.entity.Item
import org.bukkit.entity.Player
import org.bukkit.event.Event
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemFactory
import org.bukkit.inventory.ItemFlag
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import org.bukkit.inventory.meta.BookMeta
import org.bukkit.inventory.meta.Damageable
import org.bukkit.inventory.meta.EnchantmentStorageMeta
import org.bukkit.inventory.meta.ItemMeta
import org.bukkit.inventory.meta.LeatherArmorMeta
import org.bukkit.plugin.EventExecutor
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginDescriptionFile
import org.bukkit.plugin.PluginManager
import org.bukkit.plugin.SimpleServicesManager
import org.bukkit.scheduler.BukkitScheduler
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.platform.service.PlatformListener
import taboolib.common.runtime.kernel.KernelHooks
import taboolib.common.runtime.platform.PlatformSession
import taboolib.platform.BukkitListener
import taboolib.platform.BukkitRuntime
import java.io.File
import java.io.FileOutputStream
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.logging.Logger

internal object UtilTestHarness {

    data class RegisteredEventHook(
        val eventClass: Class<out Event>,
        val listener: Listener,
        val priority: EventPriority,
        val executor: EventExecutor,
        val plugin: Plugin,
        val ignoreCancelled: Boolean,
    )

    val onlinePlayers = CopyOnWriteArrayList<Player>()
    val registeredEventHooks = CopyOnWriteArrayList<RegisteredEventHook>()

    fun installMockServer() {
        onlinePlayers.clear()
        registeredEventHooks.clear()
        val services = SimpleServicesManager()
        val itemFactory = createMockItemFactory()
        val pm = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(PluginManager::class.java)) { _, m, args ->
            when (m.name) {
                "getPlugins" -> emptyArray<Plugin>()
                "getPlugin" -> null
                "isPluginEnabled" -> false
                "registerEvent" -> {
                    @Suppress("UNCHECKED_CAST")
                    val eventClass = args[0] as Class<out Event>
                    val listener = args[1] as Listener
                    val priority = args[2] as EventPriority
                    val executor = args[3] as EventExecutor
                    val plugin = args[4] as Plugin
                    val ignoreCancelled = if (args.size >= 6) args[5] as Boolean else false
                    registeredEventHooks += RegisteredEventHook(eventClass, listener, priority, executor, plugin, ignoreCancelled)
                    null
                }
                "callEvent" -> {
                    val event = args[0] as Event
                    registeredEventHooks.forEach { hook ->
                        if (hook.eventClass.isInstance(event)) {
                            hook.executor.execute(hook.listener, event)
                        }
                    }
                    null
                }
                else -> defaultReturn(m.returnType)
            }
        } as PluginManager
        val scheduler = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(BukkitScheduler::class.java)) { _, m, args ->
            if ((m.name == "runTask" || m.name == "runTaskAsynchronously") && args != null) {
                (args.firstOrNull { it is Runnable } as? Runnable)?.run()
            }
            null
        } as BukkitScheduler
        val serverProxy = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Server::class.java)) { _, m, args ->
            when (m.name) {
                "getPluginManager" -> pm
                "getServicesManager" -> services
                "getScheduler" -> scheduler
                "getItemFactory" -> itemFactory
                "getUnsafe" -> createMockUnsafeValues()
                "getRegistry" -> createMockRegistry(args?.getOrNull(0) as? Class<*>)
                "getOnlinePlayers" -> onlinePlayers.toList()
                "getLogger" -> Logger.getLogger("BukkitUtilTest")
                "getName" -> "Paper"
                "getVersion" -> "git-Paper-133 (MC: 1.21.1)"
                "getBukkitVersion" -> "1.21.1-R0.1-SNAPSHOT"
                "isPrimaryThread" -> true
                else -> defaultReturn(m.returnType)
            }
        } as Server
        val serverField = Bukkit::class.java.getDeclaredField("server")
        serverField.isAccessible = true
        serverField.set(null, serverProxy)
    }

    fun createMockInventory(size: Int = 27, type: InventoryType = InventoryType.CHEST): Inventory {
        val slots = arrayOfNulls<ItemStack>(size)
        lateinit var proxy: Inventory
        proxy = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Inventory::class.java)) { _, m, args ->
            when (m.name) {
                "getSize" -> size
                "getMaxStackSize" -> 64
                "getType" -> type
                "getItem" -> {
                    val idx = args[0] as Int
                    if (idx in 0 until size) slots[idx] else null
                }
                "setItem" -> {
                    val idx = args[0] as Int
                    val item = args[1] as? ItemStack
                    if (idx in 0 until size) {
                        slots[idx] = item?.takeUnless { it.type == Material.AIR || it.amount <= 0 }
                    }
                    null
                }
                "getContents" -> slots.copyOf()
                "setContents" -> {
                    val items = args[0] as Array<*>
                    for (i in 0 until size) slots[i] = items.getOrNull(i) as? ItemStack
                    null
                }
                "clear" -> {
                    if (args == null || args.isEmpty()) slots.fill(null)
                    else {
                        val idx = args[0] as Int
                        if (idx in 0 until size) slots[idx] = null
                    }
                    null
                }
                "addItem" -> addItemsToArray(slots, size, args[0] as Array<out ItemStack?>, mutateInput = false)
                "equals" -> args[0] === proxy
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "MockInventory(size=$size)"
                else -> defaultReturn(m.returnType)
            }
        } as Inventory
        return proxy
    }

    fun createMockPlayerInventory(size: Int = 41, mutateOnAddItem: Boolean = false): PlayerInventory {
        val slots = arrayOfNulls<ItemStack>(size)
        var heldSlot = 0
        lateinit var proxy: PlayerInventory
        proxy = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(PlayerInventory::class.java)) { _, m, args ->
            when (m.name) {
                "getSize" -> size
                "getMaxStackSize" -> 64
                "getType" -> InventoryType.PLAYER
                "getHeldItemSlot" -> heldSlot
                "setHeldItemSlot" -> {
                    heldSlot = args[0] as Int
                    null
                }
                "getItemInMainHand" -> slots[heldSlot] ?: ItemStack(Material.AIR)
                "setItemInMainHand" -> {
                    slots[heldSlot] = args[0] as? ItemStack
                    null
                }
                "getItemInOffHand" -> slots.getOrNull(40) ?: ItemStack(Material.AIR)
                "setItemInOffHand" -> {
                    if (size > 40) slots[40] = args[0] as? ItemStack
                    null
                }
                "getHelmet" -> slots.getOrNull(39)
                "setHelmet" -> {
                    if (size > 39) slots[39] = args[0] as? ItemStack
                    null
                }
                "getChestplate" -> slots.getOrNull(38)
                "setChestplate" -> {
                    if (size > 38) slots[38] = args[0] as? ItemStack
                    null
                }
                "getLeggings" -> slots.getOrNull(37)
                "setLeggings" -> {
                    if (size > 37) slots[37] = args[0] as? ItemStack
                    null
                }
                "getBoots" -> slots.getOrNull(36)
                "setBoots" -> {
                    if (size > 36) slots[36] = args[0] as? ItemStack
                    null
                }
                "getStorageContents" -> slots.copyOfRange(0, minOf(36, size))
                "getContents" -> slots.copyOf()
                "getItem" -> {
                    val idx = args[0] as Int
                    if (idx in 0 until size) slots[idx] else null
                }
                "setItem" -> {
                    val idx = args[0] as Int
                    val item = args[1] as? ItemStack
                    if (idx in 0 until size) {
                        slots[idx] = item?.takeUnless { it.type == Material.AIR || it.amount <= 0 }
                    }
                    null
                }
                "addItem" -> addItemsToArray(slots, minOf(36, size), args[0] as Array<out ItemStack?>, mutateInput = mutateOnAddItem)
                "clear" -> {
                    if (args == null || args.isEmpty()) slots.fill(null)
                    else {
                        val idx = args[0] as Int
                        if (idx in 0 until size) slots[idx] = null
                    }
                    null
                }
                "equals" -> args[0] === proxy
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "MockPlayerInventory"
                else -> defaultReturn(m.returnType)
            }
        } as PlayerInventory
        return proxy
    }

    private fun addItemsToArray(
        slots: Array<ItemStack?>,
        limit: Int,
        items: Array<out ItemStack?>,
        mutateInput: Boolean,
    ): HashMap<Int, ItemStack> {
        val leftover = HashMap<Int, ItemStack>()
        items.forEachIndexed { idx, raw ->
            if (raw == null || raw.type == Material.AIR || raw.amount <= 0) return@forEachIndexed
            var remaining = raw.amount
            val maxStack = raw.maxStackSize.coerceAtLeast(1)
            for (i in 0 until limit) {
                val existing = slots[i]
                if (existing != null && existing.isSimilar(raw) && existing.amount < maxStack) {
                    val add = minOf(maxStack - existing.amount, remaining)
                    existing.amount += add
                    remaining -= add
                    if (remaining <= 0) break
                }
            }
            if (remaining > 0) {
                for (i in 0 until limit) {
                    if (slots[i] == null || slots[i]!!.type == Material.AIR) {
                        val put = minOf(maxStack, remaining)
                        slots[i] = raw.clone().apply { amount = put }
                        remaining -= put
                        if (remaining <= 0) break
                    }
                }
            }
            if (mutateInput) {
                // 模拟 CraftInventory.addItem 修改入参 amount 的真实行为
                raw.amount = remaining
            }
            if (remaining > 0) {
                leftover[idx] = raw.clone().apply { amount = remaining }
            }
        }
        return leftover
    }

    class MockPlayerState(
        val name: String,
        val uuid: UUID = UUID.randomUUID(),
        val playerInventory: PlayerInventory = createMockPlayerInventory(),
    ) {
        var isFlying: Boolean = false
        var gameMode: GameMode = GameMode.SURVIVAL
        val droppedItems = mutableListOf<ItemStack>()
        lateinit var world: World
        lateinit var player: Player
    }

    fun createMockPlayer(
        name: String,
        uuid: UUID = UUID.randomUUID(),
        mutateOnAddItem: Boolean = false,
    ): MockPlayerState {
        val state = MockPlayerState(name, uuid, createMockPlayerInventory(mutateOnAddItem = mutateOnAddItem))
        val world = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(World::class.java)) { _, m, args ->
            when (m.name) {
                "getName" -> "world"
                "dropItem" -> {
                    val item = args[1] as ItemStack
                    state.droppedItems += item.clone()
                    Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Item::class.java)) { _, im, _ ->
                        defaultReturn(im.returnType)
                    } as Item
                }
                else -> defaultReturn(m.returnType)
            }
        } as World
        state.world = world
        val location = Location(world, 0.0, 64.0, 0.0)
        lateinit var proxy: Player
        proxy = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Player::class.java)) { _, m, args ->
            when (m.name) {
                "getName" -> state.name
                "getUniqueId" -> state.uuid
                "isOnline" -> true
                "getInventory" -> state.playerInventory
                "getWorld" -> world
                "getLocation", "getEyeLocation" -> location.clone()
                "isFlying" -> state.isFlying
                "getGameMode" -> state.gameMode
                "equals" -> args[0] === proxy
                "hashCode" -> state.uuid.hashCode()
                "toString" -> "MockPlayer(${state.name})"
                else -> defaultReturn(m.returnType)
            }
        } as Player
        state.player = proxy
        return state
    }

    class ControllableExecutor(var queueDelayedTasks: Boolean = false) : PlatformExecutor {
        data class ScheduledEntry(val runnable: PlatformExecutor.PlatformRunnable, val task: PlatformExecutor.PlatformTask) {
            var cancelled = false
        }

        val queuedTasks = mutableListOf<ScheduledEntry>()

        override fun start() {}

        override fun submit(runnable: PlatformExecutor.PlatformRunnable): PlatformExecutor.PlatformTask {
            lateinit var entry: ScheduledEntry
            val task = object : PlatformExecutor.PlatformTask {
                override fun cancel() {
                    entry.cancelled = true
                }
            }
            entry = ScheduledEntry(runnable, task)
            if (queueDelayedTasks && runnable.delay > 0) {
                queuedTasks += entry
            } else {
                runnable.executor(task)
            }
            return task
        }

        fun runQueued() {
            val snapshot = queuedTasks.toList()
            queuedTasks.clear()
            snapshot.forEach {
                if (!it.cancelled) {
                    it.runnable.executor(it.task)
                }
            }
        }
    }

    fun createPluginSession(
        name: String,
        tempDir: Path,
        executor: PlatformExecutor = ControllableExecutor(queueDelayedTasks = false),
    ): PlatformSession {
        val dataFolder = tempDir.resolve(name).toFile().apply { mkdirs() }
        val jarFile = createValidEmptyJar(tempDir.resolve("$name.jar").toFile())
        val session = BukkitRuntime.createAndAttach(
            createMockPlugin(name, dataFolder),
            name,
            "1.0.0",
            dataFolder,
            jarFile,
            javaClass.classLoader,
            "com.test.${name.lowercase()}"
        )
        PlatformFactory.registerService<PlatformExecutor>(executor, session.context)
        PlatformFactory.registerService<PlatformListener>(BukkitListener(session.context), session.context)
        KernelHooks.onPluginAttach(session.context)
        session.context.registerCloseable(AutoCloseable {
            KernelHooks.onPluginDetach(session.context)
        })
        return session
    }

    private fun createValidEmptyJar(file: File): File {
        JarOutputStream(FileOutputStream(file)).use { jos ->
            jos.putNextEntry(JarEntry("META-INF/MANIFEST.MF"))
            jos.write("Manifest-Version: 1.0\n".toByteArray())
            jos.closeEntry()
        }
        return file
    }

    private fun createMockPlugin(name: String, dataFolder: File): Plugin {
        val desc = PluginDescriptionFile(name, "1.0.0", "com.test.$name.Main")
        lateinit var proxy: Plugin
        proxy = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Plugin::class.java)) { _, m, args ->
            when (m.name) {
                "getName" -> name
                "getDescription" -> desc
                "getDataFolder" -> dataFolder
                "getLogger" -> Logger.getLogger(name)
                "isEnabled" -> true
                "getServer" -> Bukkit.getServer()
                "equals" -> args[0] === proxy
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "MockPlugin($name)"
                else -> defaultReturn(m.returnType)
            }
        } as Plugin
        return proxy
    }

    private class MetaData(
        var displayName: String? = null,
        var itemName: String? = null,
        var lore: MutableList<String>? = null,
        val flags: MutableSet<ItemFlag> = linkedSetOf(),
        val enchants: MutableMap<Enchantment, Int> = linkedMapOf(),
        val storedEnchants: MutableMap<Enchantment, Int> = linkedMapOf(),
        var unbreakable: Boolean = false,
        var customModelData: Int? = null,
        var color: Color? = null,
        var bookTitle: String? = null,
        var bookAuthor: String? = null,
        val bookPages: MutableList<String> = mutableListOf(),
        var damage: Int = 0,
    ) {
        fun copy(): MetaData = MetaData(
            displayName = displayName,
            itemName = itemName,
            lore = lore?.toMutableList(),
            flags = flags.toMutableSet(),
            enchants = enchants.toMutableMap(),
            storedEnchants = storedEnchants.toMutableMap(),
            unbreakable = unbreakable,
            customModelData = customModelData,
            color = color,
            bookTitle = bookTitle,
            bookAuthor = bookAuthor,
            bookPages = bookPages.toMutableList(),
            damage = damage
        )

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is MetaData) return false
            return displayName == other.displayName &&
                itemName == other.itemName &&
                lore == other.lore &&
                flags == other.flags &&
                enchants == other.enchants &&
                storedEnchants == other.storedEnchants &&
                unbreakable == other.unbreakable &&
                customModelData == other.customModelData &&
                color == other.color &&
                bookTitle == other.bookTitle &&
                bookAuthor == other.bookAuthor &&
                bookPages == other.bookPages &&
                damage == other.damage
        }

        override fun hashCode(): Int = listOf(displayName, itemName, lore, flags, enchants, storedEnchants, unbreakable, customModelData, color, bookTitle, bookAuthor, bookPages, damage).hashCode()
    }

    private val metaBackingMap = IdentityHashMap<ItemMeta, MetaData>()

    private interface MockItemMeta : ItemMeta, Damageable {
        override fun clone(): MockItemMeta
    }

    private interface MockBookMeta : BookMeta, Damageable {
        override fun clone(): MockBookMeta
    }

    private interface MockEnchantmentStorageMeta : EnchantmentStorageMeta, Damageable {
        override fun clone(): MockEnchantmentStorageMeta
    }

    private interface MockLeatherArmorMeta : LeatherArmorMeta, Damageable {
        override fun clone(): MockLeatherArmorMeta
    }

    fun createMockBookMeta(lore: List<String>?, pages: List<String>): BookMeta {
        return createMockMeta(
            MockBookMeta::class.java,
            MetaData(lore = lore?.toMutableList(), bookPages = pages.toMutableList())
        ) as BookMeta
    }

    private fun createMockMeta(metaInterface: Class<out ItemMeta>, data: MetaData = MetaData()): ItemMeta {
        lateinit var proxy: ItemMeta
        proxy = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(metaInterface)) { _, m, args ->
            when (m.name) {
                "hasDamage" -> data.damage > 0
                "getDamage" -> data.damage
                "setDamage" -> {
                    data.damage = args[0] as Int
                    null
                }
                "hasDisplayName" -> data.displayName != null
                "getDisplayName" -> data.displayName ?: ""
                "setDisplayName" -> {
                    data.displayName = args[0] as? String
                    null
                }
                "hasItemName" -> data.itemName != null
                "getItemName" -> data.itemName ?: ""
                "setItemName" -> {
                    data.itemName = args[0] as? String
                    null
                }
                "hasLore" -> !data.lore.isNullOrEmpty()
                "getLore" -> data.lore?.toMutableList()
                "setLore" -> {
                    @Suppress("UNCHECKED_CAST")
                    data.lore = (args[0] as? List<String>)?.toMutableList()
                    null
                }
                "addItemFlags" -> {
                    @Suppress("UNCHECKED_CAST")
                    (args[0] as Array<ItemFlag>).forEach { data.flags += it }
                    null
                }
                "getItemFlags" -> data.flags.toSet()
                "hasItemFlag" -> data.flags.contains(args[0])
                "addEnchant" -> {
                    data.enchants[args[0] as Enchantment] = args[1] as Int
                    true
                }
                "getEnchants" -> data.enchants.toMap()
                "addStoredEnchant" -> {
                    data.storedEnchants[args[0] as Enchantment] = args[1] as Int
                    true
                }
                "getStoredEnchants" -> data.storedEnchants.toMap()
                "isUnbreakable" -> data.unbreakable
                "setUnbreakable" -> {
                    data.unbreakable = args[0] as Boolean
                    null
                }
                "hasCustomModelData" -> data.customModelData != null
                "getCustomModelData" -> data.customModelData ?: 0
                "setCustomModelData" -> {
                    data.customModelData = args[0] as? Int
                    null
                }
                "getColor" -> data.color ?: Color.WHITE
                "setColor" -> {
                    data.color = args[0] as? Color
                    null
                }
                "getTitle" -> data.bookTitle
                "setTitle" -> {
                    data.bookTitle = args[0] as? String
                    true
                }
                "getAuthor" -> data.bookAuthor
                "setAuthor" -> {
                    data.bookAuthor = args[0] as? String
                    null
                }
                "getPages" -> data.bookPages.toList()
                "setPages" -> {
                    data.bookPages.clear()
                    val first = args[0]
                    if (first is List<*>) first.forEach { data.bookPages += it.toString() }
                    else if (first is Array<*>) first.forEach { data.bookPages += it.toString() }
                    null
                }
                "addPage" -> {
                    @Suppress("UNCHECKED_CAST")
                    (args[0] as Array<String>).forEach { data.bookPages += it }
                    null
                }
                "clone" -> createMockMeta(metaInterface, data.copy())
                "equals" -> {
                    val other = args[0] as? ItemMeta
                    other != null && metaBackingMap[other] == data
                }
                "hashCode" -> data.hashCode()
                "toString" -> "MockMeta(${metaInterface.simpleName})"
                else -> defaultReturn(m.returnType)
            }
        } as ItemMeta
        metaBackingMap[proxy] = data
        return proxy
    }

    private fun createMockItemFactory(): ItemFactory {
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ItemFactory::class.java)) { _, m, args ->
            when (m.name) {
                "getItemMeta" -> {
                    val mat = args[0] as Material
                    when (mat) {
                        Material.AIR, Material.CAVE_AIR, Material.VOID_AIR -> null
                        Material.WRITABLE_BOOK, Material.WRITTEN_BOOK -> createMockMeta(MockBookMeta::class.java)
                        Material.ENCHANTED_BOOK -> createMockMeta(MockEnchantmentStorageMeta::class.java)
                        Material.LEATHER_HELMET, Material.LEATHER_CHESTPLATE, Material.LEATHER_LEGGINGS, Material.LEATHER_BOOTS ->
                            createMockMeta(MockLeatherArmorMeta::class.java)
                        else -> createMockMeta(MockItemMeta::class.java)
                    }
                }
                "isApplicable" -> true
                "equals" -> {
                    val a = args[0] as? ItemMeta
                    val b = args[1] as? ItemMeta
                    when {
                        a === b -> true
                        a == null && b == null -> true
                        a == null || b == null -> false
                        else -> metaBackingMap[a] == metaBackingMap[b]
                    }
                }
                "asMetaFor" -> {
                    val meta = args[0] as? ItemMeta
                    meta?.clone() ?: createMockMeta(ItemMeta::class.java)
                }
                "updateMaterial" -> args[1] as Material
                else -> defaultReturn(m.returnType)
            }
        } as ItemFactory
    }

    private fun createMockUnsafeValues(): org.bukkit.UnsafeValues {
        @Suppress("DEPRECATION")
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(org.bukkit.UnsafeValues::class.java)) { _, m, _ ->
            if (m.name == "createDamageSourceBuilder") {
                val damageSource = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(org.bukkit.damage.DamageSource::class.java)) { _, dm, _ ->
                    defaultReturn(dm.returnType)
                } as org.bukkit.damage.DamageSource
                lateinit var builder: org.bukkit.damage.DamageSource.Builder
                builder = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(org.bukkit.damage.DamageSource.Builder::class.java)) { _, bm, _ ->
                    when (bm.name) {
                        "build" -> damageSource
                        else -> builder
                    }
                } as org.bukkit.damage.DamageSource.Builder
                builder
            } else {
                defaultReturn(m.returnType)
            }
        } as org.bukkit.UnsafeValues
    }

    private val registryCache = java.util.concurrent.ConcurrentHashMap<Class<*>, Registry<*>>()

    private fun createMockRegistry(type: Class<*>?): Registry<*> {
        val targetType = type ?: Keyed::class.java
        return registryCache.computeIfAbsent(targetType) {
            val entries = java.util.concurrent.ConcurrentHashMap<NamespacedKey, Any>()
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Registry::class.java)) { _, m, args ->
                when (m.name) {
                    "get", "getOrThrow" -> {
                        val key = args[0] as NamespacedKey
                        entries.computeIfAbsent(key) { createMockRegistryEntry(targetType, key) }
                    }
                    "iterator" -> entries.values.iterator()
                    "stream" -> entries.values.stream()
                    else -> defaultReturn(m.returnType)
                }
            } as Registry<*>
        }
    }

    @Suppress("DEPRECATION")
    private fun createMockRegistryEntry(type: Class<*>, key: NamespacedKey): Any {
        if (type == Enchantment::class.java) {
            return object : Enchantment() {
                override fun getKey(): NamespacedKey = key
                override fun getKeyOrThrow(): NamespacedKey = key
                override fun getKeyOrNull(): NamespacedKey = key
                override fun isRegistered(): Boolean = true
                override fun getName(): String = key.key.uppercase()
                override fun getMaxLevel(): Int = 5
                override fun getStartLevel(): Int = 1
                override fun getItemTarget(): org.bukkit.enchantments.EnchantmentTarget = org.bukkit.enchantments.EnchantmentTarget.ALL
                override fun isTreasure(): Boolean = false
                override fun isCursed(): Boolean = false
                override fun conflictsWith(other: Enchantment): Boolean = false
                override fun canEnchantItem(item: ItemStack): Boolean = true
                override fun getTranslationKey(): String = "enchantment.${key.namespace}.${key.key}"
            }
        }
        val targetInterface = when {
            type == org.bukkit.inventory.MenuType::class.java -> org.bukkit.inventory.MenuType.Typed::class.java
            type.isInterface -> type
            else -> null
        }
        if (targetInterface != null) {
            return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(targetInterface)) { proxy, m, args ->
                when (m.name) {
                    "getKey" -> key
                    "equals" -> args[0] === proxy
                    "hashCode" -> key.hashCode()
                    "toString" -> "${targetInterface.simpleName}($key)"
                    else -> defaultReturn(m.returnType)
                }
            }
        }
        return object : Keyed {
            override fun getKey(): NamespacedKey = key
        }
    }

    private fun defaultReturn(type: Class<*>): Any? = when (type) {
        java.lang.Boolean.TYPE -> false
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Double.TYPE -> 0.0
        java.lang.Float.TYPE -> 0f
        java.lang.Short.TYPE -> 0.toShort()
        java.lang.Byte.TYPE -> 0.toByte()
        java.lang.Character.TYPE -> '\u0000'
        else -> null
    }
}
