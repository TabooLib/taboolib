package taboolib.module.kether

import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.env.RuntimeDependencies
import taboolib.common.env.RuntimeDependency
import taboolib.common.platform.Awake
import taboolib.common.platform.function.getDataFolder
import taboolib.common.platform.function.warning
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.library.kether.DefaultRegistry
import taboolib.library.kether.QuestAction
import taboolib.library.kether.QuestActionParser
import taboolib.library.kether.QuestContext
import taboolib.library.kether.QuestReader
import taboolib.library.kether.QuestRegistry
import taboolib.module.configuration.ConfigLoader
import taboolib.module.configuration.Configuration
import taboolib.module.configuration.Type
import taboolib.module.kether.action.ActionLiteral
import taboolib.module.kether.action.game.PlayerOperators
import taboolib.module.lang.Language
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

@RuntimeDependencies(
    RuntimeDependency(
        "!org.apache.commons:commons-jexl3:3.2.1",
        test = "!org.apache.commons.jexl3_3_2_1.JexlEngine",
        relocate = ["!org.apache.commons.jexl3", "!org.apache.commons.jexl3_3_2_1"],
        transitive = false
    ),
    RuntimeDependency(
        "!com.mojang:datafixerupper:4.0.26",
        test = "!com.mojang.datafixers.kinds.App",
        repository = "https://repo.tabooproject.org/repository/releases"
    )
)
object Kether {

    private class ActionEntry(
        val ownerCtx: PluginContext?,
        val namespace: String,
        val name: String,
        val parser: QuestActionParser,
    )

    private class PropertyEntry(
        val ownerCtx: PluginContext?,
        val bind: Class<*>,
        val id: String,
        val property: ScriptProperty<*>,
    )

    private class PlayerOperatorEntry(
        val ownerCtx: PluginContext?,
        val name: String,
        val operator: PlayerOperator,
    )

    /**
     * 单插件作用域状态（工作区、本地化配置、解析缓存、脚本引擎与宽容模式开关按插件隔离）。
     */
    class State(val ctx: PluginContext?) {
        @Volatile
        var isAllowToleranceParser: Boolean = true

        @Volatile
        internal var jexlAutoContext: Boolean = true

        @Volatile
        internal var cachedJexl: Any? = null

        @Volatile
        internal var cachedJsEngine: Any? = null

        val mainCache = KetherShell.Cache(allowWrite = ctx != null)
        val transferCacheMap = KetherShell.Cache(allowWrite = ctx != null)
        val transferNamespace = CopyOnWriteArrayList<String>()

        @Volatile
        private var cachedMainspace: Workspace? = null

        @Volatile
        private var cachedLocale: Configuration? = null

        val mainspace: Workspace
            get() {
                cachedMainspace?.let { return it }
                synchronized(this) {
                    cachedMainspace?.let { return it }
                    val folder = if (ctx != null) File(getDataFolder(ctx), "kether") else File("kether")
                    return Workspace(folder).also { cachedMainspace = it }
                }
            }

        val locale: Configuration
            get() {
                cachedLocale?.let { return it }
                if (ctx != null) {
                    ConfigLoader.filesFor(ctx)["kether.yml"]?.configuration?.let {
                        cachedLocale = it
                        return it
                    }
                }
                synchronized(this) {
                    cachedLocale?.let { return it }
                    val loaded = loadLocaleConfiguration(ctx)
                    cachedLocale = loaded
                    return loaded
                }
            }

        internal fun hasCachedLocale(): Boolean = cachedLocale != null

        internal fun cancelMainspace() {
            cachedMainspace?.cancelAll()
        }

        internal fun clearCaches() {
            mainCache.clear()
            transferCacheMap.clear()
            cachedJexl = null
            cachedJsEngine = null
        }

        internal fun <T : Any> getOrCreateJexl(factory: () -> T): T {
            @Suppress("UNCHECKED_CAST")
            (cachedJexl as? T)?.let { return it }
            return synchronized(this) {
                @Suppress("UNCHECKED_CAST")
                (cachedJexl as? T)?.let { return@synchronized it }
                factory().also { cachedJexl = it }
            }
        }

        internal fun <T : Any> getOrCreateJsEngine(factory: () -> T): T {
            @Suppress("UNCHECKED_CAST")
            (cachedJsEngine as? T)?.let { return it }
            return synchronized(this) {
                @Suppress("UNCHECKED_CAST")
                (cachedJsEngine as? T)?.let { return@synchronized it }
                factory().also { cachedJsEngine = it }
            }
        }
    }

    private val actionStacks = ConcurrentHashMap<Pair<String, String>, ArrayDeque<ActionEntry>>()
    private val propertyStacks = ConcurrentHashMap<Pair<Class<*>, String>, ArrayDeque<PropertyEntry>>()
    private val playerOperatorStacks = ConcurrentHashMap<String, ArrayDeque<PlayerOperatorEntry>>()

    /** 全服统一的 Kether 动作注册表（内置动作与全部插件动作共用一份，靠 namespace 隔离、按 PluginContext 托管生命周期）。 */
    private val registry: DefaultRegistry = DefaultRegistry().also { reg ->
        try {
            val noopParser = QuestActionParser.of { QuestAction.noop<Any>() }
            val literalParser = ActionLiteral.parser()
            reg.registerAction("noop", noopParser)
            reg.registerAction("literal", literalParser)
            actionStacks["kether" to "noop"] = ArrayDeque<ActionEntry>().apply {
                add(ActionEntry(null, "kether", "noop", noopParser))
            }
            actionStacks["kether" to "literal"] = ArrayDeque<ActionEntry>().apply {
                add(ActionEntry(null, "kether", "literal", literalParser))
            }
        } catch (ex: Throwable) {
            ex.printStackTrace()
            error(ex.toString())
        }
    }

    /** 全服统一的 ScriptProperty 注册表。 */
    val registeredScriptProperty: MutableMap<Class<*>, MutableMap<String, ScriptProperty<*>>> = ConcurrentHashMap()

    /** 全服统一的 PlayerOperator 注册表（首次访问时懒初始化内置项，避免 Kether 静态初始化时加载全部 PlayerOperators 枚举子类）。 */
    val registeredPlayerOperator: MutableMap<String, PlayerOperator> by lazy {
        val map = ConcurrentHashMap<String, PlayerOperator>()
        synchronized(playerOperatorStacks) {
            PlayerOperators.values().forEach {
                val op = it.build()
                map[it.name] = op
                playerOperatorStacks[it.name] = ArrayDeque<PlayerOperatorEntry>().apply {
                    add(PlayerOperatorEntry(null, it.name, op))
                }
            }
        }
        map
    }

    private val STATE_KEY = ContextKey.of<State>("Kether.state")
    internal val fallbackState = State(null)

    private val ownedActions = ConcurrentHashMap<PluginContext, MutableSet<Pair<String, String>>>()
    private val ownedProperties = ConcurrentHashMap<PluginContext, MutableSet<Pair<Class<*>, String>>>()
    private val ownedPlayerOperators = ConcurrentHashMap<PluginContext, MutableSet<String>>()
    private val registeredCloseables = Collections.newSetFromMap(ConcurrentHashMap<PluginContext, Boolean>())
    private val knownCaches = Collections.newSetFromMap(WeakHashMap<KetherShell.Cache, Boolean>())
    private val parsingDependencies = ThreadLocal<MutableSet<PluginContext>?>()

    internal fun currentState(): State {
        val ctx = TabooLib.activeContextOrNull()
        return if (ctx != null) stateFor(ctx) else fallbackState
    }

    fun stateFor(ctx: PluginContext): State {
        ctx.get(STATE_KEY)?.let { return it }
        return ctx.getOrPut(STATE_KEY) {
            ensureCleanupHook(ctx)
            State(ctx)
        }
    }

    private fun ensureCleanupHook(ctx: PluginContext) {
        if (registeredCloseables.add(ctx)) {
            ctx.registerCloseableOnce(Kether, AutoCloseable {
                cleanupContext(ctx)
            })
        }
    }

    internal fun registerCache(cache: KetherShell.Cache) {
        synchronized(knownCaches) {
            knownCaches.add(cache)
        }
    }

    internal fun <T> trackParsingDependencies(deps: MutableSet<PluginContext>, block: () -> T): T {
        val prev = parsingDependencies.get()
        parsingDependencies.set(deps)
        return try {
            block()
        } finally {
            if (prev != null) {
                prev.addAll(deps)
                parsingDependencies.set(prev)
            } else {
                parsingDependencies.remove()
            }
        }
    }

    /**
     * 向全服统一注册表注册动作解析器。
     * 若绑定了插件上下文 [ownerCtx]，则自动包装上下文切换、在跨插件覆盖时告警，并在插件卸载时按归属安全摘除或恢复下层动作。
     */
    internal fun registerAction(ownerCtx: PluginContext?, names: Array<String>, namespace: String, parser: ScriptActionParser<*>) {
        if (ownerCtx == null) {
            synchronized(actionStacks) {
                names.forEach { name ->
                    val key = namespace to name
                    val stack = actionStacks.computeIfAbsent(key) { ArrayDeque() }
                    stack.removeIf { it.ownerCtx == null || it.ownerCtx.isClosed }
                    stack.addFirst(ActionEntry(null, namespace, name, parser))
                    if (stack.size == 1) {
                        registry.registerAction(namespace, name, parser)
                    }
                }
            }
            return
        }
        if (ownerCtx.isClosed) return
        ensureCleanupHook(ownerCtx)
        val wrapped = wrapParserWithContext(ownerCtx, parser)
        val owned = ownedActions.computeIfAbsent(ownerCtx) { ConcurrentHashMap.newKeySet() }
        synchronized(actionStacks) {
            names.forEach { name ->
                val key = namespace to name
                val stack = actionStacks.computeIfAbsent(key) { ArrayDeque() }
                stack.removeIf { it.ownerCtx != null && it.ownerCtx.isClosed }
                val prevTop = stack.lastOrNull()
                if (prevTop != null && prevTop.ownerCtx != null && prevTop.ownerCtx !== ownerCtx) {
                    runCatching {
                        warning("Kether action '$namespace:$name' from plugin '${ownerCtx.pluginId}' overrides existing action owned by '${prevTop.ownerCtx.pluginId}'.")
                    }
                }
                stack.removeIf { it.ownerCtx === ownerCtx }
                stack.addLast(ActionEntry(ownerCtx, namespace, name, wrapped))
                owned.add(key)
                registry.registerAction(namespace, name, wrapped)
            }
        }
    }

    /**
     * 向全服统一注册表注册属性处理器。
     * 若绑定了插件上下文 [ownerCtx]，则自动包装上下文切换、在跨插件覆盖时告警，并在插件卸载时按归属安全摘除或恢复下层属性。
     */
    internal fun registerProperty(ownerCtx: PluginContext?, bind: Class<*>, property: ScriptProperty<*>) {
        if (ownerCtx == null) {
            val key = bind to property.id
            synchronized(propertyStacks) {
                val stack = propertyStacks.computeIfAbsent(key) { ArrayDeque() }
                stack.removeIf { it.ownerCtx == null || it.ownerCtx.isClosed }
                stack.addFirst(PropertyEntry(null, bind, property.id, property))
                if (stack.size == 1) {
                    registeredScriptProperty.computeIfAbsent(bind) { ConcurrentHashMap() }[property.id] = property
                }
            }
            return
        }
        if (ownerCtx.isClosed) return
        ensureCleanupHook(ownerCtx)
        val wrapped = wrapPropertyWithContext(ownerCtx, property)
        val key = bind to property.id
        val owned = ownedProperties.computeIfAbsent(ownerCtx) { ConcurrentHashMap.newKeySet() }
        synchronized(propertyStacks) {
            val stack = propertyStacks.computeIfAbsent(key) { ArrayDeque() }
            stack.removeIf { it.ownerCtx != null && it.ownerCtx.isClosed }
            val prevTop = stack.lastOrNull()
            if (prevTop != null && prevTop.ownerCtx != null && prevTop.ownerCtx !== ownerCtx) {
                runCatching {
                    warning("Kether property '${bind.simpleName}#${property.id}' from plugin '${ownerCtx.pluginId}' overrides existing property owned by '${prevTop.ownerCtx.pluginId}'.")
                }
            }
            stack.removeIf { it.ownerCtx === ownerCtx }
            stack.addLast(PropertyEntry(ownerCtx, bind, property.id, wrapped))
            owned.add(key)
            registeredScriptProperty.computeIfAbsent(bind) { ConcurrentHashMap() }[wrapped.id] = wrapped
        }
    }

    /**
     * 向全服统一注册表注册玩家属性操作器。
     */
    internal fun registerPlayerOperator(ownerCtx: PluginContext?, name: String, operator: PlayerOperator) {
        val operators = registeredPlayerOperator
        if (ownerCtx == null) {
            synchronized(playerOperatorStacks) {
                val stack = playerOperatorStacks.computeIfAbsent(name) { ArrayDeque() }
                stack.removeIf { it.ownerCtx == null || it.ownerCtx.isClosed }
                stack.addFirst(PlayerOperatorEntry(null, name, operator))
                if (stack.size == 1) {
                    operators[name] = operator
                }
            }
            return
        }
        if (ownerCtx.isClosed) return
        ensureCleanupHook(ownerCtx)
        val wrapped = wrapPlayerOperatorWithContext(ownerCtx, operator)
        val owned = ownedPlayerOperators.computeIfAbsent(ownerCtx) { ConcurrentHashMap.newKeySet() }
        synchronized(playerOperatorStacks) {
            val stack = playerOperatorStacks.computeIfAbsent(name) { ArrayDeque() }
            stack.removeIf { it.ownerCtx != null && it.ownerCtx.isClosed }
            val prevTop = stack.lastOrNull()
            if (prevTop != null && prevTop.ownerCtx != null && prevTop.ownerCtx !== ownerCtx) {
                runCatching {
                    warning("Kether player operator '$name' from plugin '${ownerCtx.pluginId}' overrides existing operator owned by '${prevTop.ownerCtx.pluginId}'.")
                }
            }
            stack.removeIf { it.ownerCtx === ownerCtx }
            stack.addLast(PlayerOperatorEntry(ownerCtx, name, wrapped))
            owned.add(name)
            operators[name] = wrapped
        }
    }

    internal fun cleanupContext(ctx: PluginContext) {
        registeredCloseables.remove(ctx)
        ctx.get(STATE_KEY)?.let { state ->
            state.cancelMainspace()
            state.clearCaches()
        }
        val cachesSnapshot = synchronized(knownCaches) { knownCaches.toList() }
        cachesSnapshot.forEach { it.evictClosed(ctx) }
        synchronized(actionStacks) {
            ownedActions.remove(ctx)?.forEach { key ->
                val stack = actionStacks[key] ?: return@forEach
                val wasTop = stack.lastOrNull()?.ownerCtx === ctx
                stack.removeIf { it.ownerCtx === ctx || (it.ownerCtx != null && it.ownerCtx.isClosed) }
                if (stack.isEmpty()) {
                    actionStacks.remove(key)
                    registry.unregisterAction(key.first, key.second)
                } else if (wasTop) {
                    registry.registerAction(key.first, key.second, stack.last().parser)
                }
            }
        }
        synchronized(propertyStacks) {
            ownedProperties.remove(ctx)?.forEach { key ->
                val (bind, id) = key
                val stack = propertyStacks[key] ?: return@forEach
                val wasTop = stack.lastOrNull()?.ownerCtx === ctx
                stack.removeIf { it.ownerCtx === ctx || (it.ownerCtx != null && it.ownerCtx.isClosed) }
                if (stack.isEmpty()) {
                    propertyStacks.remove(key)
                    registeredScriptProperty.computeIfPresent(bind) { _, map ->
                        map.remove(id)
                        if (map.isEmpty()) null else map
                    }
                } else if (wasTop) {
                    registeredScriptProperty.computeIfAbsent(bind) { ConcurrentHashMap() }[id] = stack.last().property
                }
            }
        }
        val ownedOps = ownedPlayerOperators.remove(ctx)
        if (!ownedOps.isNullOrEmpty()) {
            val operators = registeredPlayerOperator
            synchronized(playerOperatorStacks) {
                ownedOps.forEach { name ->
                    val stack = playerOperatorStacks[name] ?: return@forEach
                    val wasTop = stack.lastOrNull()?.ownerCtx === ctx
                    stack.removeIf { it.ownerCtx === ctx || (it.ownerCtx != null && it.ownerCtx.isClosed) }
                    if (stack.isEmpty()) {
                        playerOperatorStacks.remove(name)
                        operators.remove(name)
                    } else if (wasTop) {
                        operators[name] = stack.last().operator
                    }
                }
            }
        }
    }

    private fun wrapParserWithContext(ownerCtx: PluginContext, delegate: ScriptActionParser<*>): QuestActionParser {
        return QuestActionParser.of { reader: QuestReader ->
            parsingDependencies.get()?.add(ownerCtx)
            val action = ScopedContext.callWith(ownerCtx) { delegate.resolve<Any>(reader) }
            object : QuestAction<Any>() {
                override fun process(frame: QuestContext.Frame): CompletableFuture<Any> {
                    if (ownerCtx.isClosed) {
                        return CompletableFuture.completedFuture(null)
                    }
                    return ScopedContext.callWith(ownerCtx) { action.process(frame) }
                }
            }
        }
    }

    private fun wrapPlayerOperatorWithContext(ownerCtx: PluginContext, delegate: PlayerOperator): PlayerOperator {
        val wrappedReader = delegate.reader?.let { reader ->
            PlayerOperator.Reader { player ->
                if (ownerCtx.isClosed) null else ScopedContext.callWith(ownerCtx) { reader.func(player) }
            }
        }
        val wrappedWriter = delegate.writer?.let { writer ->
            PlayerOperator.Writer { player, method, value ->
                if (!ownerCtx.isClosed) {
                    ScopedContext.runWith(ownerCtx) { writer.func(player, method, value) }
                }
            }
        }
        return PlayerOperator(wrappedReader, wrappedWriter, delegate.usable)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> wrapPropertyWithContext(ownerCtx: PluginContext, delegate: ScriptProperty<T>): ScriptProperty<T> {
        return object : ScriptProperty<T>(delegate.id) {
            override fun read(instance: T, key: String): Any? {
                if (ownerCtx.isClosed) return UNSUPPORTED
                return ScopedContext.callWith(ownerCtx) { delegate.read(instance, key) }
            }

            override fun write(instance: T, key: String, value: Any?): Boolean {
                if (ownerCtx.isClosed) return false
                return ScopedContext.callWith(ownerCtx) { delegate.write(instance, key, value) }
            }
        }
    }

    private fun loadLocaleConfiguration(ctx: PluginContext?): Configuration {
        if (ctx != null) {
            val dataFolder = runCatching { getDataFolder(ctx) }.getOrNull()
            if (dataFolder != null) {
                val file = File(dataFolder, "kether.yml")
                if (file.isFile && file.length() > 0L) {
                    return Configuration.loadFromFile(file)
                }
            }
            ctx.pluginClassLoader?.getResourceAsStream("kether.yml")?.use {
                return Configuration.loadFromString(it.readBytes().toString(StandardCharsets.UTF_8), Type.YAML)
            }
        }
        Kether::class.java.classLoader?.getResourceAsStream("kether.yml")?.use {
            return Configuration.loadFromString(it.readBytes().toString(StandardCharsets.UTF_8), Type.YAML)
        }
        return Configuration.empty(Type.YAML)
    }

    @Awake(LifeCycle.INIT)
    fun init() {
        try {
            if (!Language.textTransfer.contains(KetherTransfer)) {
                Language.textTransfer += KetherTransfer
            }
        } catch (_: NoClassDefFoundError) {
        }
    }

    /**
     * 是否启用宽容解析器
     * 禁用时：
     * tell literal "HelloWorld!" 或 tell *"HelloWorld!"
     * 启用时：
     * tell "HelloWorld!"
     */
    var isAllowToleranceParser: Boolean
        get() = currentState().isAllowToleranceParser
        set(value) { currentState().isAllowToleranceParser = value }

    val scriptService: ScriptService
        get() = ScriptService

    val scriptRegistry: QuestRegistry
        get() = registry

    internal fun removeAction(name: String, namespace: String? = null) {
        val ns = namespace ?: "kether"
        synchronized(actionStacks) {
            actionStacks.remove(ns to name)
            registry.unregisterAction(ns, name)
        }
    }

    internal fun addPlayerOperator(name: String, operator: PlayerOperator) {
        registerPlayerOperator(TabooLib.activeContextOrNull(), name, operator)
    }

    internal fun addScriptProperty(clazz: Class<*>, property: ScriptProperty<*>) {
        registerProperty(TabooLib.activeContextOrNull(), clazz, property)
    }

    internal fun removeScriptProperty(clazz: Class<*>, id: String) {
        synchronized(propertyStacks) {
            propertyStacks.remove(clazz to id)
            registeredScriptProperty.computeIfPresent(clazz) { _, map ->
                map.remove(id)
                if (map.isEmpty()) null else map
            }
        }
    }
}
