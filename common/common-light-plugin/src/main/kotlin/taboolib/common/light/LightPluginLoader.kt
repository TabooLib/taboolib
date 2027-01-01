package taboolib.common.light

import org.tabooproject.reflex.index.ClassIndex
import taboolib.boot.ClassLoaderRegistry
import taboolib.common.BinaryCache
import taboolib.common.LifeCycle
import taboolib.common.io.PluginClassIndex
import taboolib.common.io.TABOOLIB_INDEX_ENTRY
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.platform.PlatformProvider
import taboolib.common.runtime.platform.PlatformSession
import taboolib.loader.RuntimeLayers
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import java.util.jar.JarFile

/**
 * 单个轻插件的物理加载器：负责`.runtime/` 无锁暂存拷贝、共享核模块补挂以及生命周期挂载/回滚/卸载。
 *
 * 本类不持有任何已加载状态，已加载集合与依赖图由 [LightPluginContainer] 维护。
 */
class LightPluginLoader(
    /** 轻插件数据目录根，每个轻插件使用 `<dataRoot>/<id>`。 */
    val dataRoot: File,
    /** 暂存副本目录（`.runtime/`），运行期实际加载的是这里的拷贝。 */
    val stagingDir: File,
) {

    /** 预备阶段：暂存拷贝、单次 `JarFile` 提取自有类集合与编译期索引，并预读 `index-reflex` 缓存字节。 */
    fun prepare(sourceJar: File, descriptor: LightPluginDescriptor): PreparedLightPlugin {
        val stagedJar = runCatching { stageJar(sourceJar, descriptor.id) }
            .getOrElse { return PreparedLightPlugin(stageError = it) }
        var ownClasses: Set<String>? = null
        var classIndex: ClassIndex? = null
        runCatching {
            JarFile(stagedJar).use { jar ->
                ownClasses = LightPluginClassLoader.scanOwnClasses(jar)
                jar.getJarEntry(TABOOLIB_INDEX_ENTRY)?.let { entry ->
                    classIndex = runCatching {
                        jar.getInputStream(entry).use { ClassIndex.read(it, ClassIndex.currentJvmMajorVersion()) }
                    }.getOrNull()
                }
            }
        }
        val sourcePath = runCatching { sourceJar.canonicalPath }.getOrElse { sourceJar.absolutePath }
        val reflexBytes = if (classIndex != null) runCatching { PluginClassIndex.readReflexCacheBytes(descriptor.id, sourcePath, stagedJar) }.getOrNull() else null
        return PreparedLightPlugin(stagedJar, null, ownClasses, classIndex, reflexBytes)
    }

    /** 回收尚未进入挂载生命周期托管的预暂存副本。 */
    fun discard(prepared: PreparedLightPlugin?) {
        if (prepared != null && !prepared.consumed && prepared.stagedJar != null) {
            prepared.consumed = true
            deleteQuietly(prepared.stagedJar)
        }
    }

    /**
     * 将轻插件挂载到 [hostContext] 之下并推进生命周期至 `ENABLE`（宿主已 `ACTIVE` 时同步激活，否则排队等待宿主激活）。
     *
     * 任一步骤失败都会回滚已创建的会话、上下文、类加载器与暂存副本，不会抛出异常，失败原因通过 [LightPluginResult] 返回。
     *
     * @param hostContext 宿主插件上下文，提供父类加载器、原生插件实例与平台实现
     * @param sourceJar 轻插件源 JAR（仅用于暂存拷贝与缓存绑定，运行期不会被锁定）
     * @param descriptor 已解析的轻插件描述符
     * @param depLoaders 硬依赖与软依赖轻插件的类加载器，决定跨轻插件的类可见性
     */
    fun load(
        hostContext: PluginContext,
        provider: PlatformProvider?,
        sourceJar: File,
        descriptor: LightPluginDescriptor,
        depLoaders: List<LightPluginClassLoader>,
        parentLoader: ClassLoader? = null,
        nativeDepLoaders: List<ClassLoader> = emptyList(),
        prepared: PreparedLightPlugin? = null,
    ): LightPluginResult {
        val startNanos = System.nanoTime()
        val id = descriptor.id
        fun failure(message: String, cause: Throwable? = null): LightPluginResult {
            discard(prepared)
            return LightPluginResult(false, id, message, durationMs = elapsedMs(startNanos), cause = cause)
        }

        val hostId = hostContext.pluginId
        val hostLoader = parentLoader ?: hostContext.pluginClassLoader ?: return failure("Host context '$hostId' has no active ClassLoader.")
        val nativePlugin = hostContext.nativePlugin ?: return failure("Host context '$hostId' has no active native plugin.")
        if (provider == null) return failure("No PlatformProvider available for host '$hostId'.")

        // 若标准 TabooLib 插件在 manifest.properties 声明了额外共享模块，按需向存活的 CorePool 动态补挂
        if (descriptor.requiredModules.isNotEmpty()) {
            runCatching { ensureSharedCoreModules(sourceJar, descriptor) }
                .onFailure { return failure("Failed to mount required TabooLib modules for '$id': ${it.message}", it) }
        }
        if (prepared?.stageError != null) {
            return failure("Failed to stage light plugin JAR '${sourceJar.name}': ${prepared.stageError.message}", prepared.stageError)
        }
        val stagedJar = if (prepared?.stagedJar != null) {
            prepared.consumed = true
            prepared.stagedJar
        } else {
            runCatching { stageJar(sourceJar, id) }
                .getOrElse { return failure("Failed to stage light plugin JAR '${sourceJar.name}': ${it.message}", it) }
        }

        val dataFolder = File(dataRoot, id)
        // 记录已创建到哪一步，供 catch 中按实际进度回滚
        var classLoader: LightPluginClassLoader? = null
        var context: PluginContext? = null
        var session: PlatformSession? = null
        try {
            classLoader = LightPluginClassLoader(id, stagedJar, hostLoader, depLoaders, nativeDepLoaders, prepared?.ownClasses)
            context = PluginContext(nativePlugin, id, classLoader)
                .pluginVersion(descriptor.version)
                .dataFolder(dataFolder)
                .jarFile(stagedJar)
                .pluginPackage(descriptor.mainPackage)
                .parent(hostContext)
            // 二进制缓存按源 JAR 路径而非暂存副本归属，避免每次热重载因副本文件名变化导致缓存失效
            BinaryCache.bindSourcePath(context, runCatching { sourceJar.canonicalPath }.getOrElse { sourceJar.absolutePath })
            prepared?.classIndex?.let { PluginClassIndex.seed(context, it) }
            prepared?.reflexCacheBytes?.let { PluginClassIndex.seedReflexCache(context, it) }

            session = provider.open(context)
            context.putIfAbsent(PlatformProvider.CONTEXT_KEY, provider)
            session.start(hostContext)

            // 生命周期流程可能在启动阶段被中止，此时视为加载失败
            if (context.isStopped || context.isClosed) {
                rollback(session, context, classLoader, stagedJar)
                return LightPluginResult(false, id, "LightPlugin '$id' aborted during startup.", durationMs = elapsedMs(startNanos))
            }
            val plugin = LightPlugin(descriptor, sourceJar, stagedJar, dataFolder, classLoader, session)
            val elapsed = elapsedMs(startNanos)
            return LightPluginResult(true, id, "Loaded light plugin '$id' v${descriptor.version} in ${elapsed}ms.", plugin, elapsed)
        } catch (ex: Throwable) {
            rollback(session, context, classLoader, stagedJar)
            return LightPluginResult(false, id, "Failed to load light plugin '$id': ${ex.javaClass.simpleName}: ${ex.message}", durationMs = elapsedMs(startNanos), cause = ex)
        }
    }

    /**
     * 卸载轻插件：执行 `DISABLE` → 关闭类加载器 → 删除暂存副本。
     *
     * 每一步都会执行，前一步失败不会阻断后续清理；首个异常作为 [LightPluginResult.cause]，其余挂为 suppressed。
     */
    fun unload(plugin: LightPlugin): LightPluginResult {
        val startNanos = System.nanoTime()
        // DISABLE 失败时会话可能停在半关闭状态，强制 close 兜底
        val disableError = runCatching { plugin.session.lifeCycle(LifeCycle.DISABLE) }
            .onFailure { runCatching { plugin.session.close() } }
            .exceptionOrNull()
        val closeError = runCatching { plugin.classLoader.close() }.exceptionOrNull()
        deleteQuietly(plugin.stagedJar)

        val report = plugin.context.closeReport
        val cleanupError = if (report != null && report.failed > 0) IllegalStateException(report.toString()) else null
        val errors = listOfNotNull(disableError, cleanupError, closeError)
        val failure = errors.firstOrNull()
        errors.drop(1).forEach { failure?.addSuppressed(it) }
        val elapsed = elapsedMs(startNanos)
        return if (failure == null) {
            LightPluginResult(true, plugin.id, "Unloaded light plugin '${plugin.id}' in ${elapsed}ms.", durationMs = elapsed)
        } else {
            LightPluginResult(false, plugin.id, "Unloaded light plugin '${plugin.id}' with error: ${failure.message}", durationMs = elapsed, cause = failure)
        }
    }

    /**
     * 清空 [stagingDir] 中上次运行残留的暂存副本（例如进程被强杀后未能删除的文件）。
     */
    fun cleanupStaleStaging() {
        stagingDir.listFiles()?.forEach(::deleteQuietly)
    }

    /** 依次推进 CONST → ENABLE；宿主已进入 ACTIVE 时立即激活，否则跟随宿主排队激活。 */
    fun PlatformSession.start(hostContext: PluginContext) {
        STARTUP_STAGES.forEach { lifeCycle(it) }
        if (hostContext.currentLifeCycle >= LifeCycle.ACTIVE) lifeCycle(LifeCycle.ACTIVE) else scheduleActive()
    }

    /**
     * 按加载进度回滚：已到达 `ENABLE` 的会话走正常 `DISABLE` 流程以触发业务清理，否则直接关闭；
     * 会话尚未创建时只关闭上下文。所有步骤静默执行，不会抛出异常。
     */
    fun rollback(session: PlatformSession?, context: PluginContext?, classLoader: LightPluginClassLoader?, stagedJar: File) {
        runCatching {
            when {
                session == null -> context?.close()
                session.context.currentLifeCycle >= LifeCycle.ENABLE -> session.lifeCycle(LifeCycle.DISABLE)
                else -> session.close()
            }
        }
        runCatching { classLoader?.close() }
        deleteQuietly(stagedJar)
    }

    /**
     * 将源 JAR 拷贝为 `<safeId>-<seq>.jar` 暂存副本。递增序号保证热重载时新旧副本互不覆盖（旧类加载器可能仍未释放文件句柄）。
     */
    fun stageJar(sourceJar: File, pluginId: String): File {
        stagingDir.mkdirs()
        val staged = File(stagingDir, "${pluginId.replace(SAFE_ID_REGEX, "_")}-${STAGE_SEQ.incrementAndGet()}.jar")
        Files.newOutputStream(staged.toPath()).use { output -> Files.copy(sourceJar.toPath(), output) }
        runCatching { staged.setLastModified(sourceJar.lastModified()) }
        return staged
    }

    /** 尽力删除文件；Windows 下文件仍被占用时退化为 JVM 退出时删除。 */
    fun deleteQuietly(file: File) {
        runCatching { if (file.exists() && !file.delete()) file.deleteOnExit() }
    }

    /**
     * 请求共享核按 [sourceJar] 的 manifest 补挂缺失模块。
     *
     * `RuntimeLoader` 位于 loader 层，对本类所在的框架核类加载器不可见，因此先反查同系列的 loader 层，
     * 再经租约拿到其类加载器反射调用 `RuntimeLoader.ensureModules`。当前不处于共享核或 loader 层已关闭时直接跳过。
     */
    fun ensureSharedCoreModules(sourceJar: File, descriptor: LightPluginDescriptor) {
        val loaderId = RuntimeLayers.loaderIdOf(LightPluginLoader::class.java.classLoader) ?: return
        ClassLoaderRegistry.acquireExisting(loaderId, "taboolib:light-plugin-modules").use { lease ->
            if (lease == null) return
            val ensureModules = Class.forName("taboolib.loader.RuntimeLoader", true, lease.loader())
                .getMethod("ensureModules", File::class.java, String::class.java, Set::class.java)
            try {
                ensureModules.invoke(null, sourceJar, descriptor.runtimeSeries, descriptor.requiredModules)
            } catch (ex: InvocationTargetException) {
                // 解包反射异常，让调用方看到真实的失败原因
                throw ex.targetException ?: ex
            }
        }
    }

    fun elapsedMs(startNanos: Long): Long {
        return (System.nanoTime() - startNanos) / 1_000_000L
    }

    companion object {
        /** 暂存副本序号，进程内全局递增，保证同 ID 的多次加载不会生成同名副本。 */
        val STAGE_SEQ = AtomicLong(0L)

        /** 暂存文件名中不安全字符的替换规则。 */
        val SAFE_ID_REGEX = Regex("[^a-zA-Z0-9._-]")

        /** 挂载时同步推进的生命周期阶段，`ACTIVE` 视宿主状态单独处理。 */
        val STARTUP_STAGES = listOf(LifeCycle.CONST, LifeCycle.INIT, LifeCycle.LOAD, LifeCycle.ENABLE)
    }
}
