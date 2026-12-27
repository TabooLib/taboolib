package taboolib.platform

import net.kyori.adventure.text.Component
import net.md_5.bungee.api.ChatColor
import net.md_5.bungee.api.chat.BaseComponent
import net.md_5.bungee.api.chat.TextComponent
import net.md_5.bungee.api.chat.TranslatableComponent
import org.bukkit.Bukkit
import org.bukkit.command.Command
import org.bukkit.command.CommandSender
import org.bukkit.command.PluginCommand
import org.bukkit.command.SimpleCommandMap
import org.bukkit.permissions.Permission
import org.bukkit.plugin.Plugin
import org.tabooproject.reflex.Reflex.Companion.getProperty
import org.tabooproject.reflex.Reflex.Companion.invokeMethod
import org.tabooproject.reflex.Reflex.Companion.setProperty
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.platform.Awake
import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.command.CommandCompleter
import taboolib.common.platform.command.CommandExecutor
import taboolib.common.platform.command.CommandStructure
import taboolib.common.platform.command.PermissionDefault
import taboolib.common.platform.command.component.CommandBase
import taboolib.common.platform.function.getAdapterService
import taboolib.common.platform.function.submit
import taboolib.common.platform.service.PlatformCommand
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common.util.unsafeLazy
import java.lang.reflect.Constructor
import java.util.concurrent.CopyOnWriteArrayList

/**
 * TabooLib
 * taboolib.platform.BukkitCommand
 *
 * 6.5.0 改造要点：
 * - 显式绑定 {@link PluginContext} 与原生 Bukkit {@link Plugin}；
 * - 命令执行器与补全器回调自动通过 {@link ScopedContext#runWith} 传播当前插件上下文；
 * - 精准记录本插件注册的 {@link PluginCommand}，卸载时通过 {@link #close()} 完整移除 `plugin:cmd`、主名与别名，
 *   且仅移除仍归属本实例的映射，不误删其他插件覆盖的同名命令。
 *
 * @author sky
 * @since 2021/6/26 2:33 下午
 */
class BukkitCommand(private val context: PluginContext) : PlatformCommand, AutoCloseable {

    constructor() : this(TabooLib.activeContext())

    private data class RegisteredCommandEntry(
        val structure: CommandStructure,
        val pluginCommand: PluginCommand,
        val namespaceKey: String,
    )

    private val stateLock = Any()
    private val registeredEntries = CopyOnWriteArrayList<RegisteredCommandEntry>()
    @Volatile
    private var closed = false

    init {
        context.registerCloseableOnce(BukkitCommand::class.java, this)
    }

    val nativePlugin: Plugin
        get() = BukkitPlatform.getNativePlugin(context)

    val plugin: Plugin
        get() = BukkitPlatform.getNativePlugin(context)

    val commandMap: SimpleCommandMap
        get() = resolveCommandMap()

    val knownCommands: MutableMap<String, Command>
        get() = resolveKnownCommands()

    val constructor: Constructor<PluginCommand>
        get() = pluginCommandConstructor

    val registeredCommands: List<CommandStructure>
        get() = registeredEntries.map { it.structure }

    private var isSupportedUnknownCommand = false

    override fun registerCommand(
        command: CommandStructure,
        executor: CommandExecutor,
        completer: CommandCompleter,
        commandBuilder: CommandBase.() -> Unit,
    ) {
        val ctx = context
        synchronized(stateLock) {
            if (closed || ctx.isClosed) {
                return
            }
        }
        val ownerPlugin = try {
            BukkitPlatform.getNativePlugin(ctx)
        } catch (ex: IllegalStateException) {
            if (closed || ctx.isClosed) {
                return
            }
            throw ex
        }
        submit(now = true, executor = {
            synchronized(stateLock) {
                if (closed || ctx.isClosed) {
                    return@submit
                }
            }
            val pluginCommand = constructor.newInstance(command.name, ownerPlugin)
            pluginCommand.setExecutor { sender, _, label, args ->
                if (closed || ctx.isClosed) {
                    return@setExecutor false
                }
                ScopedContext.callWith(ctx) {
                    executor.execute(getAdapterService(ctx).adaptCommandSender(sender), command, label, args)
                }
            }
            pluginCommand.setTabCompleter { sender, _, label, args ->
                if (closed || ctx.isClosed) {
                    return@setTabCompleter emptyList()
                }
                ScopedContext.callWith(ctx) {
                    completer.execute(getAdapterService(ctx).adaptCommandSender(sender), command, label, args) ?: emptyList()
                }
            }
            val ownerNamespace = ctx.pluginId.ifBlank { ownerPlugin.name }.lowercase()
            val permission = command.permission.ifEmpty {
                val customProvider = getCustomPermissionProvider(ctx)
                if (customProvider != null) {
                    customProvider(command)
                } else {
                    "$ownerNamespace.command.${command.name}.use"
                }
            }
            // 修改属性（直接走 Bukkit 公开 API 与缓存反射字段，避免通过 Reflex 触发全量类结构分析）
            pluginCommand.description = command.description.ifEmpty { command.name }
            pluginCommand.usage = command.usage
            pluginCommand.aliases = command.aliases
            activeAliasesField?.set(pluginCommand, ArrayList(command.aliases))
            pluginCommand.permission = permission
            val permissionMessage = command.permissionMessage.ifEmpty { PlatformCommand.defaultPermissionMessage }
            @Suppress("DEPRECATION")
            pluginCommand.permissionMessage = permissionMessage
            // 注册权限
            fun registerPermission(permission: String, default: PermissionDefault) {
                if (Bukkit.getPluginManager().getPermission(permission) == null) {
                    try {
                        val p = Permission(permission, org.bukkit.permissions.PermissionDefault.values()[default.ordinal])
                        Bukkit.getPluginManager().addPermission(p)
                        Bukkit.getPluginManager().recalculatePermissionDefaults(p)
                        p.recalculatePermissibles()
                    } catch (t: Throwable) {
                        t.printStackTrace()
                    }
                }
            }
            registerPermission(permission, command.permissionDefault)
            command.permissionChildren.forEach {
                registerPermission(it.key, it.value)
            }
            // 注册命令
            val namespaceKey = "$ownerNamespace:${pluginCommand.name}"
            val entry = RegisteredCommandEntry(command, pluginCommand, namespaceKey)
            knownCommands.remove(command.name)
            knownCommands[namespaceKey] = pluginCommand
            knownCommands[pluginCommand.name] = pluginCommand
            pluginCommand.aliases.forEach {
                knownCommands[it] = pluginCommand
            }
            pluginCommand.register(commandMap)
            // 1.8 patch（缓存 Field/Method，避免现代服务端每注册命令都走 Reflex 扫描）
            val tField = commandTimingsField
            val tMethod = timingsGetCommandTimingMethod
            if (tField != null && tMethod != null) {
                runCatching {
                    if (tField.get(pluginCommand) == null) {
                        tField.set(pluginCommand, tMethod.invoke(null, ownerPlugin.name, pluginCommand))
                    }
                }
            }
            var rollback = false
            synchronized(stateLock) {
                if (closed || ctx.isClosed) {
                    rollback = true
                } else {
                    registeredEntries.add(entry)
                }
            }
            if (rollback) {
                cleanupEntry(entry)
                requestSync()
            } else if (serverBootCompleted.get() || ctx.currentLifeCycle.ordinal >= LifeCycle.ACTIVE.ordinal) {
                // 运行期动态注册或热重载合并到下一 tick 统一同步命令树，避免同 tick 卸载/重注册与 Paper 异步命令构建线程并发冲突
                requestSync()
            }
        }, ctx = ctx)
    }

    override fun unregisterCommand(command: String) {
        val matched = ArrayList<RegisteredCommandEntry>()
        synchronized(stateLock) {
            val it = registeredEntries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.structure.name.equals(command, ignoreCase = true) || entry.structure.aliases.any { it.equals(command, ignoreCase = true) }) {
                    it.remove()
                    matched.add(entry)
                }
            }
        }
        if (matched.isNotEmpty()) {
            matched.forEach { cleanupEntry(it) }
        } else {
            knownCommands.remove(command)
        }
        requestSync()
    }

    override fun unregisterCommands() {
        val entries: List<RegisteredCommandEntry>
        synchronized(stateLock) {
            entries = ArrayList(registeredEntries)
            registeredEntries.clear()
        }
        if (entries.isEmpty()) {
            return
        }
        entries.forEach { cleanupEntry(it) }
        requestSync()
    }

    override fun close() {
        val entries: List<RegisteredCommandEntry>
        synchronized(stateLock) {
            if (closed) {
                return
            }
            closed = true
            entries = ArrayList(registeredEntries)
            registeredEntries.clear()
        }
        if (entries.isEmpty()) {
            return
        }
        entries.forEach { cleanupEntry(it) }
        runCatching { requestSync() }
    }

    private fun cleanupEntry(entry: RegisteredCommandEntry) {
        removeIfOwned(entry.namespaceKey, entry.pluginCommand)
        removeIfOwned(entry.structure.name, entry.pluginCommand)
        entry.structure.aliases.forEach { alias ->
            removeIfOwned(alias, entry.pluginCommand)
        }
        runCatching { entry.pluginCommand.unregister(commandMap) }
    }

    private fun removeIfOwned(key: String, owned: PluginCommand) {
        if (knownCommands[key] === owned) {
            knownCommands.remove(key)
        }
    }

    override fun unknownCommand(sender: ProxyCommandSender, command: String, state: Int) {
        when (state) {
            1 -> sender.cast<CommandSender>().spigot().sendMessage(TranslatableComponent("command.unknown.command").also {
                it.color = ChatColor.RED
            })
            2 -> sender.cast<CommandSender>().spigot().sendMessage(TranslatableComponent("command.unknown.argument").also {
                it.color = ChatColor.RED
            })
            else -> return
        }
        val components = ArrayList<BaseComponent>()
        components += TextComponent(command).also {
            it.color = ChatColor.GRAY
        }
        components += TranslatableComponent("command.context.here").also {
            it.color = ChatColor.RED
            it.isItalic = true
        }
        sender.cast<CommandSender>().spigot().sendMessage(*components.toTypedArray())
    }

    override fun isSupportedUnknownCommand(): Boolean {
        if (!isSupportedUnknownCommand && syncCommandsMethod != null) {
            isSupportedUnknownCommand = true
        }
        return isSupportedUnknownCommand
    }

    /**
     * 将同一 tick 内的命令注销/重注册合并为下一 tick 单次同步，避免热重载期间修改命令树与 Paper 异步命令构建线程并发冲突。
     */
    private fun requestSync() {
        if (syncCommandsMethod == null) {
            return
        }
        if (!syncScheduled.compareAndSet(false, true)) {
            return
        }
        val scheduled = runCatching {
            val hostPlugin = resolveSyncHostPlugin(context)
            if (hostPlugin != null && hostPlugin.isEnabled) {
                Bukkit.getScheduler().runTaskLater(hostPlugin, Runnable {
                    syncScheduled.set(false)
                    sync()
                }, 1L)
                true
            } else {
                false
            }
        }.getOrDefault(false)
        if (!scheduled) {
            syncScheduled.set(false)
            sync()
        }
    }

    fun sync() {
        // 1.13 sync commands
        val method = syncCommandsMethod ?: return
        runCatching {
            method.invoke(Bukkit.getServer())
            // Paper 1.20.5+ Brigadier 下 CraftServer.syncCommands() 已向所有在线玩家异步派发 sendCommands，避免重复触发第二轮并发构建
            if (!hasPaperBrigadierCommands) {
                val players = Bukkit.getOnlinePlayers()
                if (players.isNotEmpty()) {
                    players.forEach { it.invokeMethod<Void>("updateCommands") }
                }
            }
            isSupportedUnknownCommand = true
        }
    }

    companion object {

        private val serverBootCompleted = java.util.concurrent.atomic.AtomicBoolean(false)

        private val syncScheduled = java.util.concurrent.atomic.AtomicBoolean(false)

        private val hasPaperBrigadierCommands: Boolean by unsafeLazy {
            runCatching {
                Class.forName("io.papermc.paper.command.brigadier.PaperCommands")
                true
            }.getOrDefault(false)
        }

        private val syncCommandsMethod: java.lang.reflect.Method? by unsafeLazy {
            runCatching {
                Bukkit.getServer().javaClass.getMethod("syncCommands")
            }.getOrNull()
        }

        private fun resolveSyncHostPlugin(context: PluginContext): Plugin? {
            val own = runCatching { BukkitPlatform.getNativePlugin(context) }.getOrNull()
            if (own != null && own.isEnabled) {
                return own
            }
            return runCatching {
                Bukkit.getPluginManager().plugins.firstOrNull { it.isEnabled }
            }.getOrNull()
        }

        @Awake(LifeCycle.ACTIVE)
        private fun markServerBootCompleted() {
            serverBootCompleted.set(true)
        }

        private val CUSTOM_PERMISSION_PROVIDER_KEY = ContextKey.of<(CommandStructure) -> String>("BukkitCommand.customPermissionProvider")

        @Volatile
        private var cachedPluginManager: Any? = null

        @Volatile
        private var cachedCommandMap: SimpleCommandMap? = null

        @Volatile
        private var cachedKnownCommands: MutableMap<String, Command>? = null

        private val pluginCommandConstructor: Constructor<PluginCommand> by unsafeLazy {
            PluginCommand::class.java.getDeclaredConstructor(String::class.java, Plugin::class.java).also {
                it.isAccessible = true
            }
        }

        private val activeAliasesField: java.lang.reflect.Field? by unsafeLazy {
            findDeclaredField(Command::class.java, "activeAliases")
        }

        private val commandTimingsField: java.lang.reflect.Field? by unsafeLazy {
            findDeclaredField(Command::class.java, "timings")
        }

        private val timingsGetCommandTimingMethod: java.lang.reflect.Method? by unsafeLazy {
            runCatching {
                val cls = Class.forName("co.aikar.timings.TimingsManager")
                cls.getMethod("getCommandTiming", String::class.java, Command::class.java)
            }.getOrNull()
        }

        private fun findDeclaredField(type: Class<*>, name: String): java.lang.reflect.Field? {
            var cur: Class<*>? = type
            while (cur != null && cur != Any::class.java) {
                try {
                    return cur.getDeclaredField(name).also { it.isAccessible = true }
                } catch (_: NoSuchFieldException) {
                    cur = cur.superclass
                }
            }
            return null
        }

        @Suppress("UNCHECKED_CAST")
        private fun resolveCommandMap(): SimpleCommandMap {
            val pm = Bukkit.getPluginManager()
            val cached = cachedCommandMap
            if (cached != null && cachedPluginManager === pm) {
                return cached
            }
            val map = (findDeclaredField(pm.javaClass, "commandMap")?.get(pm) as? SimpleCommandMap)
                ?: pm.getProperty<SimpleCommandMap>("commandMap")!!
            val known = (findDeclaredField(map.javaClass, "knownCommands")?.get(map) as? MutableMap<String, Command>)
                ?: map.getProperty<MutableMap<String, Command>>("knownCommands")!!
            cachedKnownCommands = known
            cachedCommandMap = map
            cachedPluginManager = pm
            return map
        }

        private fun resolveKnownCommands(): MutableMap<String, Command> {
            resolveCommandMap()
            return cachedKnownCommands!!
        }

        fun getCustomPermissionProvider(ctx: PluginContext): ((command: CommandStructure) -> String)? {
            return ctx.get(CUSTOM_PERMISSION_PROVIDER_KEY)
        }

        fun setCustomPermissionProvider(provider: ((command: CommandStructure) -> String)?, ctx: PluginContext) {
            if (provider == null) {
                ctx.remove(CUSTOM_PERMISSION_PROVIDER_KEY)
            } else {
                ctx.put(CUSTOM_PERMISSION_PROVIDER_KEY, provider)
            }
        }

        fun getPermissionProvider(ctx: PluginContext): (command: CommandStructure) -> String {
            return getCustomPermissionProvider(ctx) ?: { command ->
                val ns = ctx.pluginId.ifBlank { BukkitPlatform.getNativePlugin(ctx).name }.lowercase()
                "$ns.command.${command.name}.use"
            }
        }

        fun setPermissionProvider(value: (command: CommandStructure) -> String, ctx: PluginContext) {
            setCustomPermissionProvider(value, ctx)
        }

        var permissionProvider: (command: CommandStructure) -> String
            inline get() = getPermissionProvider(TabooLib.callerContext())
            @Suppress("NOTHING_TO_INLINE")
            inline set(noinline value) {
                setPermissionProvider(value, TabooLib.callerContext())
            }
    }
}
