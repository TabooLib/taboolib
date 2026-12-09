package taboolib.module.ui

import org.bukkit.Bukkit
import org.bukkit.Color
import org.bukkit.Keyed
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Registry
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.enchantments.Enchantment
import org.bukkit.entity.HumanEntity
import org.bukkit.entity.Item
import org.bukkit.entity.Player
import org.bukkit.event.Event
import org.bukkit.event.inventory.ClickType as BukkitClickType
import org.bukkit.event.inventory.DragType
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.inventory.InventoryOpenEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.InventoryView
import org.bukkit.inventory.ItemFactory
import org.bukkit.inventory.ItemFlag
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import org.bukkit.inventory.meta.Damageable
import org.bukkit.inventory.meta.ItemMeta
import org.bukkit.metadata.MetadataValue
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginDescriptionFile
import org.bukkit.plugin.PluginManager
import org.bukkit.plugin.SimpleServicesManager
import org.bukkit.scheduler.BukkitScheduler
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.runtime.platform.PlatformSession
import taboolib.platform.BukkitRuntime
import java.io.File
import java.io.FileOutputStream
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.logging.Logger

internal object UiTestHarness {

    val onlinePlayers = CopyOnWriteArrayList<Player>()
    val calledEvents = CopyOnWriteArrayList<Event>()
    @Volatile
    var primaryThread = true

    fun installMockServer() {
        onlinePlayers.clear()
        calledEvents.clear()
        primaryThread = true
        val services = SimpleServicesManager()
        val itemFactory = createMockItemFactory()
        val pm = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(PluginManager::class.java)) { _, m, args ->
            when (m.name) {
                "getPlugins" -> emptyArray<Plugin>()
                "getPlugin" -> null
                "isPluginEnabled" -> false
                "callEvent" -> {
                    (args?.firstOrNull() as? Event)?.let { calledEvents += it }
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
                "getRegistry" -> createMockRegistry(args?.getOrNull(0) as? Class<*>)
                "getOnlinePlayers" -> onlinePlayers.toList()
                "getLogger" -> Logger.getLogger("BukkitUiTest")
                "getName" -> "Paper"
                "getVersion" -> "git-Paper-133 (MC: 1.21.4)"
                "getBukkitVersion" -> "1.21.4-R0.1-SNAPSHOT"
                "isPrimaryThread" -> primaryThread
                "createInventory" -> createInventoryFromArgs(args)
                else -> defaultReturn(m.returnType)
            }
        } as Server
        val serverField = Bukkit::class.java.getDeclaredField("server")
        serverField.isAccessible = true
        serverField.set(null, serverProxy)
    }

    private fun createInventoryFromArgs(args: Array<out Any?>?): Inventory {
        val list = args?.toList() ?: emptyList()
        val holder = list.getOrNull(0) as? InventoryHolder
        return when (val second = list.getOrNull(1)) {
            is Int -> createMockInventory(holder, second, InventoryType.CHEST)
            is InventoryType -> {
                val size = when (second) {
                    InventoryType.HOPPER -> 5
                    InventoryType.ANVIL -> 3
                    InventoryType.DISPENSER, InventoryType.DROPPER -> 9
                    else -> second.defaultSize.coerceAtLeast(1)
                }
                createMockInventory(holder, size, second)
            }
            else -> createMockInventory(holder, 27, InventoryType.CHEST)
        }
    }

    fun createMockInventory(
        holder: InventoryHolder? = null,
        size: Int = 27,
        type: InventoryType = InventoryType.CHEST,
    ): Inventory {
        val slots = arrayOfNulls<ItemStack>(size)
        val viewers = mutableListOf<HumanEntity>()
        lateinit var proxy: Inventory
        proxy = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Inventory::class.java)) { _, m, args ->
            when (m.name) {
                "getSize" -> size
                "getMaxStackSize" -> 64
                "getType" -> type
                "getHolder" -> holder
                "getViewers" -> viewers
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
                    for (i in 0 until size) {
                        slots[i] = items.getOrNull(i) as? ItemStack
                    }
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
                "addItem" -> addItemsToArray(slots, size, args[0] as Array<out ItemStack?>)
                "iterator" -> slots.toMutableList().listIterator()
                "equals" -> args[0] === proxy
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "MockInventory(size=$size,type=$type)"
                else -> defaultReturn(m.returnType)
            }
        } as Inventory
        return proxy
    }

    fun createMockPlayerInventory(size: Int = 41): PlayerInventory {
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
                "getChestplate" -> slots.getOrNull(38)
                "getLeggings" -> slots.getOrNull(37)
                "getBoots" -> slots.getOrNull(36)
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
                "addItem" -> addItemsToArray(slots, minOf(36, size), args[0] as Array<out ItemStack?>)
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

    private fun addItemsToArray(slots: Array<ItemStack?>, limit: Int, items: Array<out ItemStack?>): HashMap<Int, ItemStack> {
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
        var cursor: ItemStack? = null
        var openView: InventoryView? = null
        val openedInventories = mutableListOf<Inventory>()
        var closeCount = 0
        val metadata = mutableMapOf<String, MutableList<MetadataValue>>()
        val droppedItems = mutableListOf<ItemStack>()
        lateinit var player: Player
    }

    fun createMockPlayer(name: String, uuid: UUID = UUID.randomUUID()): MockPlayerState {
        val state = MockPlayerState(name, uuid)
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
        val location = Location(world, 0.0, 64.0, 0.0)
        val defaultTop = createMockInventory(null, 9, InventoryType.CRAFTING)
        lateinit var playerProxy: Player
        playerProxy = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Player::class.java)) { _, m, args ->
            when (m.name) {
                "getName" -> state.name
                "getUniqueId" -> state.uuid
                "isOnline" -> true
                "getInventory" -> state.playerInventory
                "getWorld" -> world
                "getLocation", "getEyeLocation" -> location.clone()
                "getItemOnCursor" -> state.cursor ?: ItemStack(Material.AIR)
                "setItemOnCursor" -> {
                    val item = args[0] as? ItemStack
                    state.cursor = item?.takeUnless { it.type == Material.AIR || it.amount <= 0 }
                    null
                }
                "getOpenInventory" -> state.openView ?: createMockView(playerProxy, defaultTop, state.playerInventory, "Crafting")
                "openInventory" -> {
                    val arg = args[0]
                    val view = when (arg) {
                        is Inventory -> {
                            state.openedInventories += arg
                            @Suppress("UNCHECKED_CAST")
                            (arg.viewers as MutableList<HumanEntity>).add(playerProxy)
                            createMockView(playerProxy, arg, state.playerInventory, (MenuHolder.fromInventory(arg)?.title) ?: "Inventory")
                        }
                        is InventoryView -> arg
                        else -> null
                    }
                    state.openView = view
                    view
                }
                "closeInventory" -> {
                    state.closeCount++
                    val prev = state.openView?.topInventory
                    @Suppress("UNCHECKED_CAST")
                    (prev?.viewers as? MutableList<HumanEntity>)?.remove(playerProxy)
                    state.openView = createMockView(playerProxy, defaultTop, state.playerInventory, "Crafting")
                    null
                }
                "updateInventory" -> null
                "setMetadata" -> {
                    val key = args[0] as String
                    val value = args[1] as MetadataValue
                    state.metadata.computeIfAbsent(key) { mutableListOf() }.add(value)
                    null
                }
                "getMetadata" -> state.metadata[args[0] as String]?.toList() ?: emptyList<MetadataValue>()
                "hasMetadata" -> state.metadata[args[0] as String]?.isNotEmpty() == true
                "removeMetadata" -> {
                    val key = args[0] as String
                    val plugin = args[1] as Plugin
                    state.metadata[key]?.removeIf { it.owningPlugin === plugin }
                    null
                }
                "equals" -> args[0] === playerProxy
                "hashCode" -> state.uuid.hashCode()
                "toString" -> "MockPlayer(${state.name})"
                else -> defaultReturn(m.returnType)
            }
        } as Player
        state.player = playerProxy
        state.openView = createMockView(playerProxy, defaultTop, state.playerInventory, "Crafting")
        return state
    }

    fun createMockView(
        player: Player,
        top: Inventory,
        bottom: Inventory = player.inventory,
        title: String = "Menu",
        initialCursor: ItemStack? = null,
    ): InventoryView {
        var cursor: ItemStack? = initialCursor
        lateinit var viewProxy: InventoryView
        viewProxy = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(InventoryView::class.java)) { _, m, args ->
            when (m.name) {
                "getTopInventory" -> top
                "getBottomInventory" -> bottom
                "getPlayer" -> player
                "getType" -> top.type
                "getTitle", "getOriginalTitle" -> title
                "getCursor" -> cursor
                "setCursor" -> {
                    cursor = args[0] as? ItemStack
                    null
                }
                "getInventory" -> {
                    val rawSlot = args[0] as Int
                    when {
                        rawSlot < 0 -> null
                        rawSlot < top.size -> top
                        else -> bottom
                    }
                }
                "convertSlot" -> {
                    val rawSlot = args[0] as Int
                    if (rawSlot < top.size) {
                        rawSlot
                    } else {
                        val bottomIdx = rawSlot - top.size
                        // 0..26 -> main storage (9..35), 27..35 -> hotbar (0..8)
                        if (bottomIdx >= 27) bottomIdx - 27 else bottomIdx + 9
                    }
                }
                "getSlotType" -> {
                    val rawSlot = args[0] as Int
                    when {
                        rawSlot < 0 -> InventoryType.SlotType.OUTSIDE
                        rawSlot < top.size -> InventoryType.SlotType.CONTAINER
                        else -> InventoryType.SlotType.QUICKBAR
                    }
                }
                "getItem" -> {
                    val rawSlot = args[0] as Int
                    if (rawSlot in 0 until top.size) top.getItem(rawSlot)
                    else {
                        val converted = if (rawSlot - top.size >= 27) rawSlot - top.size - 27 else rawSlot - top.size + 9
                        bottom.getItem(converted)
                    }
                }
                "setItem" -> {
                    val rawSlot = args[0] as Int
                    val item = args[1] as? ItemStack
                    if (rawSlot in 0 until top.size) top.setItem(rawSlot, item)
                    else {
                        val converted = if (rawSlot - top.size >= 27) rawSlot - top.size - 27 else rawSlot - top.size + 9
                        bottom.setItem(converted, item)
                    }
                    null
                }
                "equals" -> args[0] === viewProxy
                "hashCode" -> System.identityHashCode(viewProxy)
                "toString" -> "MockInventoryView($title)"
                else -> defaultReturn(m.returnType)
            }
        } as InventoryView
        return viewProxy
    }

    fun createClickEvent(
        view: InventoryView,
        rawSlot: Int,
        click: BukkitClickType = BukkitClickType.LEFT,
        action: InventoryAction = InventoryAction.PICKUP_ALL,
        hotbarButton: Int = -1,
    ): InventoryClickEvent {
        val slotType = view.getSlotType(rawSlot)
        return if (hotbarButton >= 0) {
            InventoryClickEvent(view, slotType, rawSlot, click, action, hotbarButton)
        } else {
            InventoryClickEvent(view, slotType, rawSlot, click, action)
        }
    }

    fun createDragEvent(
        view: InventoryView,
        oldCursor: ItemStack,
        newCursor: ItemStack?,
        dragType: DragType,
        newItems: Map<Int, ItemStack>,
    ): InventoryDragEvent {
        return InventoryDragEvent(view, newCursor, oldCursor, dragType == DragType.SINGLE, newItems)
    }

    fun createOpenEvent(view: InventoryView): InventoryOpenEvent = InventoryOpenEvent(view)

    fun createCloseEvent(view: InventoryView): InventoryCloseEvent = InventoryCloseEvent(view)

    fun createPluginSession(name: String, tempDir: Path): PlatformSession {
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
        val syncExecutor = object : PlatformExecutor {
            override fun start() {}
            override fun submit(runnable: PlatformExecutor.PlatformRunnable): PlatformExecutor.PlatformTask {
                val task = object : PlatformExecutor.PlatformTask {
                    override fun cancel() {}
                }
                runnable.executor(task)
                return task
            }
        }
        PlatformFactory.registerService<PlatformExecutor>(syncExecutor, session.context)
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
        var unbreakable: Boolean = false,
        var customModelData: Int? = null,
        var color: Color? = null,
        var damage: Int = 0,
    ) {
        fun copy(): MetaData = MetaData(
            displayName = displayName,
            itemName = itemName,
            lore = lore?.toMutableList(),
            flags = flags.toMutableSet(),
            enchants = enchants.toMutableMap(),
            unbreakable = unbreakable,
            customModelData = customModelData,
            color = color,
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
                unbreakable == other.unbreakable &&
                customModelData == other.customModelData &&
                color == other.color &&
                damage == other.damage
        }

        override fun hashCode(): Int = listOf(displayName, itemName, lore, flags, enchants, unbreakable, customModelData, color, damage).hashCode()
    }

    private val metaBackingMap = java.util.IdentityHashMap<ItemMeta, MetaData>()

    private fun createMockItemMeta(data: MetaData = MetaData()): ItemMeta {
        lateinit var proxy: ItemMeta
        proxy = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ItemMeta::class.java, Damageable::class.java)) { _, m, args ->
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
                "clone" -> createMockItemMeta(data.copy())
                "equals" -> {
                    val other = args[0] as? ItemMeta
                    other != null && metaBackingMap[other] == data
                }
                "hashCode" -> data.hashCode()
                "toString" -> "MockItemMeta($data)"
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
                    if (mat == Material.AIR) null else createMockItemMeta()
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
                    meta?.clone() ?: createMockItemMeta()
                }
                "updateMaterial" -> args[1] as Material
                else -> defaultReturn(m.returnType)
            }
        } as ItemFactory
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

    private fun createMockRegistryEntry(type: Class<*>, key: NamespacedKey): Any {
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
