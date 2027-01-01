package taboolib.common.light

import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.light.LightPluginGraph.normalizeKey
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.function.getDataFolder
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.kernel.KernelHooks
import taboolib.common.runtime.platform.PlatformProvider
import java.io.File
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 管理轻插件的加载顺序和生命周期。私有容器随宿主关闭，内核容器可通过 [rebindHost] 交接宿主。
 *
 * 所有加载/卸载操作在同一把锁内串行执行，`*Locked` 后缀的私有方法要求调用方已持有该锁。
 */
class LightPluginContainer internal constructor(
    initialHostContext: PluginContext,
    /** 轻插件源 JAR 所在目录。 */
    val directory: File,
    /** 轻插件数据目录根，每个轻插件使用 `<dataRoot>/<id>`。 */
    val dataRoot: File,
    /** 暂存副本目录，运行期实际加载的是这里的拷贝。 */
    val stagingDir: File,
    /** 容器唯一标识：内核原生容器为 [LightPluginRuntime.CONTAINER_ID]，私有容器为宿主插件 ID。 */
    val containerId: String,
    /** 是否为内核托管的原生容器（生命周期由 [LightPluginRuntime] 管理，不随宿主关闭）。 */
    val isKernelManaged: Boolean,
    createDirIfMissing: Boolean,
) : AutoCloseable {

    /**
     * 创建绑定在 [hostContext] 上的私有容器，宿主关闭时自动关闭。
     */
    @JvmOverloads
    constructor(
        hostContext: PluginContext,
        directory: File,
        dataRoot: File = directory,
        stagingDir: File = File(directory, RUNTIME_DIR_NAME),
    ) : this(
        initialHostContext = hostContext,
        directory = directory,
        dataRoot = dataRoot,
        stagingDir = stagingDir,
        containerId = hostContext.pluginId,
        isKernelManaged = false,
        createDirIfMissing = true,
    )

    /** 当前承载宿主，宿主交接时由 [rebindHost] 切换。 */
    @Volatile
    var hostContext: PluginContext = initialHostContext
        private set

    val hostId: String
        get() = hostContext.pluginId

    val isClosed: Boolean
        get() = closed.get()

    private val lock = ReentrantLock()

    /** 已加载轻插件（键为归一化 ID），插入顺序即拓扑加载顺序。 */
    private val loaded = LinkedHashMap<String, LightPlugin>()
    private val failedUnloads = HashSet<String>()
    private val closed = AtomicBoolean(false)
    private val loader = LightPluginLoader(dataRoot, stagingDir)

    init {
        if (createDirIfMissing) {
            directory.mkdirs()
        }
        loader.cleanupStaleStaging()
        if (!isKernelManaged) {
            initialHostContext.registerCloseable(this)
        }
        registerContainer(this)
    }

    /**
     * 按 ID 查找已加载的轻插件（大小写不敏感）。
     */
    fun get(id: String): LightPlugin? {
        return lock.withLock { loaded[normalizeKey(id)] }
    }

    /**
     * 返回当前全部已加载轻插件的快照（按拓扑加载顺序排列）。
     */
    fun list(): List<LightPlugin> {
        return lock.withLock { loaded.values.toList() }
    }

    /**
     * 列出 [directory] 下全部可加载的 JAR（排除隐藏文件与子目录），按文件名大小写不敏感排序，保证扫描顺序稳定。
     */
    fun discoverJars(): List<File> {
        val files = directory.listFiles { file -> file.isFile && !file.name.startsWith(".") && file.isJar } ?: return emptyList()
        return files.sortedBy { it.name.lowercase(Locale.ROOT) }
    }

    /**
     * 将用户输入解析为实际存在的 JAR 文件，依次尝试：原路径 → [directory] 下同名文件 → [directory] 下补全 `.jar` 后缀。
     *
     * @return 找到的 JAR 文件，均不存在时返回 `null`
     */
    private fun resolveJar(jarFile: File): File? {
        val candidates = sequenceOf(
            jarFile,
            File(directory, jarFile.name),
            File(directory, "${jarFile.name}.jar").takeUnless { jarFile.isJar },
        )
        return candidates.filterNotNull().firstOrNull { it.isFile }
    }

    private val File.isJar: Boolean
        get() = name.endsWith(".jar", ignoreCase = true)

    /**
     * 加载单个轻插件 JAR（需保证同 ID 尚未加载且前置依赖均已就绪）。
     *
     * @param jarFile JAR 路径，也可以只给 [directory] 下的文件名（可省略 `.jar` 后缀）
     */
    fun load(jarFile: File): LightPluginResult {
        return lock.withLock {
            if (isInactive()) return closedResult(jarFile.nameWithoutExtension)
            val jar = resolveJar(jarFile) ?: return LightPluginResult(false, jarFile.nameWithoutExtension, "LightPlugin JAR not found: ${jarFile.path}")
            val provider = PlatformProvider.resolveFor(hostContext)
            val descriptor = runCatching { LightPluginDescriptor.read(jar, provider) }.getOrElse { return descriptorFailure(jar, it) }
            if (normalizeKey(descriptor.id) in loaded) {
                return LightPluginResult(false, descriptor.id, "LightPlugin '${descriptor.id}' is already loaded.")
            }
            mountLocked(jar, descriptor, provider)
        }
    }

    /**
     * 扫描 [directory] 中的全部 JAR，按 `depend` / `softdepend` 拓扑排序依次加载；单个失败不会阻断其余轻插件。
     * 已加载的轻插件会被跳过，不出现在返回结果中。
     */
    fun loadAll(): List<LightPluginResult> {
        return lock.withLock {
            if (isInactive()) return emptyList()
            val jars = discoverJars()
            if (jars.isEmpty()) return emptyList()
            val provider = PlatformProvider.resolveFor(hostContext)
            val results = ArrayList<LightPluginResult>()
            val pending = LinkedHashMap<String, Pair<File, LightPluginDescriptor>>()
            val parallel = jars.size >= PARALLEL_PREPARE_THRESHOLD
            val descriptors = if (parallel) {
                mapParallel(jars) { runCatching { LightPluginDescriptor.read(it, provider) } }
            } else {
                jars.map { runCatching { LightPluginDescriptor.read(it, provider) } }
            }
            for (i in jars.indices) {
                val jar = jars[i]
                val res = descriptors[i]
                val ex = res.exceptionOrNull()
                if (ex != null) {
                    results += descriptorFailure(jar, ex)
                    continue
                }
                val descriptor = res.getOrThrow()
                val key = normalizeKey(descriptor.id)
                if (key in loaded) continue
                if (key in pending) {
                    results += LightPluginResult(false, descriptor.id, "Duplicate light plugin id '${descriptor.id}' found in ${jar.name}.")
                } else {
                    pending[key] = jar to descriptor
                }
            }
            val ordered = LightPluginGraph.topologicalOrder(pending, loaded.keys, { isNativePresent(it, provider) }, results)
            if (!parallel || ordered.size < 2) {
                return ordered.mapTo(results) { (jar, descriptor) -> mountLocked(jar, descriptor, provider) }
            }
            val failedSnapshot = failedUnloads.toSet()
            val prepared = mapParallel(ordered) { (jar, descriptor) ->
                if (normalizeKey(descriptor.id) in failedSnapshot) null else loader.prepare(jar, descriptor)
            }
            try {
                for (i in ordered.indices) {
                    val (jar, descriptor) = ordered[i]
                    results += mountLocked(jar, descriptor, provider, prepared[i])
                }
            } finally {
                prepared.forEach(loader::discard)
            }
            results
        }
    }

    /**
     * 卸载指定轻插件：存在活跃硬依赖下游时拒绝卸载；否则逆序执行 `DISABLE` → 关闭 `PluginContext` → 关闭类加载器 → 删除临时副本。
     */
    fun unload(id: String): LightPluginResult {
        return lock.withLock {
            val key = normalizeKey(id)
            val plugin = loaded[key] ?: return LightPluginResult(false, id, "LightPlugin '$id' is not loaded.")
            val dependents = LightPluginGraph.hardDependents(key, loaded)
            if (dependents.isNotEmpty()) {
                return LightPluginResult(
                    false,
                    plugin.id,
                    "Cannot unload light plugin '${plugin.id}' while active light plugin(s) depend on it: ${dependents.joinToString(", ")}",
                )
            }
            unloadLocked(plugin)
        }
    }

    /**
     * 热重载指定轻插件（直接从源 JAR 读取最新字节码；若存在下游依赖或软依赖则自动逆序卸载并正序级联重建）。
     *
     * 返回结果以目标插件为准；目标成功但下游重建失败时仍视为成功，失败的下游列在消息中。
     */
    fun reload(id: String): LightPluginResult {
        return lock.withLock {
            if (isInactive()) return closedResult(id)
            val key = normalizeKey(id)
            val target = loaded[key] ?: return LightPluginResult(false, id, "LightPlugin '$id' is not loaded.")
            val startNanos = System.nanoTime()

            // 受影响链按原加载顺序排列：先逆序全部卸载，再正序重新挂载
            val affected = LightPluginGraph.dependentChain(key, loaded)
            val failuresOnClose = unloadChain(affected)
            if (failuresOnClose.isNotEmpty()) {
                return LightPluginResult(false, id, failuresOnClose.joinToString("; ") { it.message })
            }
            val provider = PlatformProvider.resolveFor(hostContext)
            val mounted = affected.map { remountLocked(it.sourceJar, provider) }
            val results = affected.zip(finishReload(mounted)).toMap()

            val primary = results.getValue(target)
            val failures = (results - target).values.filterNot { it.success }.map { "${it.id} (${it.message})" }
            val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
            val message = when {
                !primary.success -> "Failed to reload light plugin '${target.id}': ${primary.message}"
                failures.isNotEmpty() -> "Reloaded '${primary.id}' in ${elapsedMs}ms, but dependent reload failed: ${failures.joinToString("; ")}"
                affected.size > 1 -> "Reloaded light plugin '${primary.id}' v${primary.plugin?.version} (cascaded ${affected.size - 1} dependent(s)) in ${elapsedMs}ms."
                else -> "Reloaded light plugin '${primary.id}' v${primary.plugin?.version} in ${elapsedMs}ms."
            }
            primary.copy(message = message, durationMs = elapsedMs)
        }
    }

    /**
     * 逆序卸载当前全部轻插件并重新扫描目录加载。
     */
    fun reloadAll(): List<LightPluginResult> {
        return lock.withLock {
            if (isInactive()) return emptyList()
            val previous = loaded.keys.toSet()
            val failures = unloadAllLocked()
            if (failures.isNotEmpty()) return failures
            finishReload(loadAll(), previous)
        }
    }

    /**
     * 宿主交接（供内核级 [LightPluginRuntime] 在 `KernelHooks.onHostHandoff` 时平滑迁移宿主）：
     * 先在旧宿主停用前逆序卸载全部轻插件，
     * 切换至新宿主后立即按原拓扑顺序恢复加载。
     */
    internal fun rebindHost(newHost: PluginContext): List<LightPluginResult> {
        return lock.withLock {
            if (closed.get() || hostContext === newHost) return emptyList()
            val previousJars = loaded.values.map { it.sourceJar }
            val failures = unloadAllLocked()
            hostContext = newHost
            if (failures.isNotEmpty()) return failures
            val provider = PlatformProvider.resolveFor(newHost)
            // 交接期间源 JAR 已被删除的轻插件直接放弃，不计入失败
            previousJars.filter { it.isFile }.map { remountLocked(it, provider) }
        }
    }

    /**
     * 当某个被依赖的原生插件即将停用或分离时，按拓扑逆序卸载所有直接/间接依赖它的轻插件，
     * 确保轻插件在原生前置彻底关闭前完成清理，且不残留陈旧原生插件类加载器引用。
     */
    internal fun unloadNativeDependents(nativePluginId: String): List<LightPluginResult> {
        return lock.withLock {
            if (closed.get()) return emptyList()
            val affected = LightPluginGraph.nativeDependentChain(nativePluginId, loaded)
            if (affected.isEmpty()) return emptyList()
            val results = ArrayList<LightPluginResult>(affected.size)
            PlatformFactory.batchCacheEvictions {
                affected.asReversed().forEach { results += unloadLocked(it) }
            }
            results
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        unregisterContainer(this)
        lock.withLock {
            unloadAllLocked()
            loader.cleanupStaleStaging()
        }
    }

    private fun isInactive(): Boolean {
        return closed.get() || hostContext.isClosed
    }

    private fun closedResult(id: String): LightPluginResult {
        return LightPluginResult(false, id, "LightPluginContainer '$containerId' is closed.")
    }

    private fun descriptorFailure(jar: File, cause: Throwable): LightPluginResult {
        return LightPluginResult(false, jar.nameWithoutExtension, "Failed to read light-plugin descriptor: ${cause.message}", cause = cause)
    }

    /** 重新读取源 JAR 的描述符并挂载，用于热重载与宿主交接。 */
    private fun remountLocked(jar: File, provider: PlatformProvider?): LightPluginResult {
        val descriptor = runCatching { LightPluginDescriptor.read(jar, provider) }.getOrElse { return descriptorFailure(jar, it) }
        return mountLocked(jar, descriptor, provider)
    }

    /** 校验硬依赖均已就绪后挂载，硬依赖与软依赖中已加载的轻插件及原生插件类加载器均对其可见。 */
    private fun mountLocked(
        jar: File,
        descriptor: LightPluginDescriptor,
        provider: PlatformProvider?,
        prepared: PreparedLightPlugin? = null,
    ): LightPluginResult {
        if (normalizeKey(descriptor.id) in failedUnloads) {
            loader.discard(prepared)
            return LightPluginResult(false, descriptor.id, "Previous unload failed for '${descriptor.id}'. Restart required.")
        }
        val missing = descriptor.depends.filter { normalizeKey(it) !in loaded && !isNativePresent(it, provider) }
        if (missing.isNotEmpty()) {
            loader.discard(prepared)
            return LightPluginResult(false, descriptor.id, "LightPlugin '${descriptor.id}' is missing required plugin(s): ${missing.joinToString(", ")}")
        }
        val declared = descriptor.depends + descriptor.softDepends
        val depLoaders = declared.mapNotNull { loaded[normalizeKey(it)]?.classLoader }.distinct()
        val parentLoader = resolveParentClassLoader(declared)
        val nativeDepLoaders = resolveNativeDepLoaders(declared, provider, parentLoader)
        return loader.load(hostContext, provider, jar, descriptor, depLoaders, parentLoader, nativeDepLoaders, prepared).also { result ->
            result.plugin?.let { loaded[normalizeKey(it.id)] = it }
        }
    }

    /**
     * 在内核原生容器中，若轻插件显式声明依赖了某个活跃的 TabooLib 原生插件（如 Frontier），
     * 优先将该原生插件的类加载器作为父加载器（保留 TabooLib 共享路由且避免 Paper 跨插件未声明依赖告警）；
     * 私有容器始终以显式宿主类加载器作为父加载器。
     */
    private fun resolveParentClassLoader(declared: List<String>): ClassLoader? {
        if (!isKernelManaged) {
            return hostContext.pluginClassLoader
        }
        val activeTabooPlugins = KernelHooks.getActivePlugins()
        for (name in declared) {
            if (normalizeKey(name) in loaded) continue
            val matched = activeTabooPlugins.firstOrNull { !it.isClosed && it.pluginId.equals(name, ignoreCase = true) }
            val matchedLoader = matched?.pluginClassLoader
            if (matchedLoader != null) {
                return matchedLoader
            }
        }
        return hostContext.pluginClassLoader
    }

    /**
     * 解析声明在 `depend` / `softdepend` 中的原生平台插件类加载器（排除已作为父加载器的实例），
     * 供 [LightPluginClassLoader] 委托查找其公开类。
     */
    private fun resolveNativeDepLoaders(
        declared: List<String>,
        provider: PlatformProvider?,
        parentLoader: ClassLoader?,
    ): List<ClassLoader> {
        val activeTabooPlugins = KernelHooks.getActivePlugins()
        val result = ArrayList<ClassLoader>()
        for (name in declared) {
            if (normalizeKey(name) in loaded) continue
            val cl = activeTabooPlugins.firstOrNull { !it.isClosed && it.pluginId.equals(name, ignoreCase = true) }?.pluginClassLoader
                ?: provider?.resolveNativePluginClassLoader(name)
                ?: continue
            if (cl !== parentLoader && result.none { it === cl }) {
                result += cl
            }
        }
        return result
    }

    /** 只有整批挂载成功才分发；重扫中新发现的 JAR 只走首次加载。 */
    private fun finishReload(results: List<LightPluginResult>, previous: Set<String>? = null): List<LightPluginResult> {
        if (results.any { !it.success }) return results
        return results.map { result ->
            if (previous != null && normalizeKey(result.id) !in previous) return@map result
            try {
                result.plugin?.session?.lifeCycle(LifeCycle.RELOAD)
                result
            } catch (ex: Exception) {
                result.copy(success = false, message = "Reload hook failed for '${result.id}': ${ex.message}", cause = ex)
            }
        }
    }

    private fun unloadLocked(plugin: LightPlugin): LightPluginResult {
        loaded.remove(normalizeKey(plugin.id))
        val result = loader.unload(plugin)
        if (!result.success) failedUnloads.add(normalizeKey(plugin.id))
        return result
    }

    /** 按加载顺序的逆序卸载，保证下游先于上游卸载。 */
    private fun unloadAllLocked() = unloadChain(loaded.values.toList())

    private fun unloadChain(plugins: List<LightPlugin>): List<LightPluginResult> {
        val failures = ArrayList<LightPluginResult>()
        PlatformFactory.batchCacheEvictions {
            for (plugin in plugins.asReversed()) {
                val result = unloadLocked(plugin)
                if (!result.success) failures.add(result)
            }
        }
        return failures
    }

    /** 依赖也可以由平台原生插件满足（例如 Bukkit 上已加载的 Vault）。 */
    private fun isNativePresent(name: String, provider: PlatformProvider?): Boolean {
        return provider?.isNativePluginPresent(name) == true
    }

    companion object {

        const val RUNTIME_DIR_NAME = ".runtime"
        const val PARALLEL_PREPARE_THRESHOLD = 4
        val CONTAINER_KEY = ContextKey.of<LightPluginContainer>("LightPluginContainer.instance")
        val PREP_THREAD_SEQ = AtomicInteger(1)

        val PREPARE_EXECUTOR: ThreadPoolExecutor by lazy {
            val workers = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
            ThreadPoolExecutor(workers, workers, 5L, TimeUnit.SECONDS, LinkedBlockingQueue()) { r ->
                Thread(r, "TabooLib-LightPrep-${PREP_THREAD_SEQ.getAndIncrement()}").apply { isDaemon = true }
            }.apply { allowCoreThreadTimeOut(true) }
        }

        /** 全服存活容器（键为归一化容器 ID），供运维命令跨插件查找。 */
        val ACTIVE_CONTAINERS = ConcurrentHashMap<String, LightPluginContainer>()

        fun <T, R> mapParallel(items: List<T>, transform: (T) -> R): List<R> {
            return items.map { CompletableFuture.supplyAsync({ transform(it) }, PREPARE_EXECUTOR) }.map { it.join() }
        }

        private fun registerContainer(container: LightPluginContainer) {
            ACTIVE_CONTAINERS[normalizeKey(container.containerId)] = container
            // 私有容器挂到宿主上下文上，供 [of] 复用同一实例
            if (!container.isKernelManaged) {
                container.hostContext.put(CONTAINER_KEY, container)
            }
        }

        private fun unregisterContainer(container: LightPluginContainer) {
            ACTIVE_CONTAINERS.remove(normalizeKey(container.containerId), container)
        }

        /**
         * 获取或创建当前插件私有的轻插件容器（Kotlin `inline` 词法 O(1) 定位宿主上下文）。
         */
        @Suppress("NOTHING_TO_INLINE")
        inline fun of(directory: File? = null): LightPluginContainer {
            val ctx = TabooLib.callerContext()
            return of(ctx, directory)
        }

        /**
         * 获取或创建指定插件私有的轻插件容器（默认目录为 `<hostDataFolder>/light-plugins`）。
         */
        @JvmStatic
        @JvmOverloads
        fun of(hostContext: PluginContext, directory: File? = null): LightPluginContainer {
            hostContext.get(CONTAINER_KEY)?.takeUnless { it.isClosed }?.let { return it }
            return LightPluginContainer(hostContext, directory ?: File(getDataFolder(hostContext), "light-plugins"))
        }

        /**
         * 获取当前全服所有活跃轻插件容器（内核原生容器排在首位，供 `/taboo light` 等运维命令使用）。
         */
        @JvmStatic
        fun activeContainers(): List<LightPluginContainer> {
            LightPluginRuntime.ensureMaterialized()
            return ACTIVE_CONTAINERS.values.filterNot { it.isInactive() }
                .sortedWith(compareByDescending<LightPluginContainer> { it.isKernelManaged }.thenBy { it.containerId.lowercase(Locale.ROOT) })
        }

        /**
         * 按容器 ID（内核原生为 `"TabooLib"`，插件私有为插件名）查找活跃轻插件容器。
         */
        @JvmStatic
        fun find(containerId: String): LightPluginContainer? {
            LightPluginRuntime.ensureMaterialized()
            return ACTIVE_CONTAINERS[normalizeKey(containerId)]?.takeUnless { it.isInactive() }
        }
    }
}
