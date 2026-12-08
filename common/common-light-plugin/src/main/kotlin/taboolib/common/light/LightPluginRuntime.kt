package taboolib.common.light

import taboolib.boot.Environment
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.platform.function.getDataFolder
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.kernel.KernelHooks
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * TabooLib 原生轻插件运行时，由全服首个加载的 TabooLib 插件经 [LightPluginKernelHook] SPI 自动激活：
 * - `0 -> 1`（首插件启用）：挂载全服共享的原生 [LightPluginContainer] 并在宿主进入 [LifeCycle.ACTIVE] 后加载目录内全部轻插件；
 * - 宿主交接（首插件卸载或热重载）：自动将全部原生轻插件无损迁移至下一存活宿主，保证旧宿主类加载器零泄漏；
 * - `1 -> 0`（最后插件卸载或停服）：按拓扑逆序卸载全部原生轻插件并清理 `.runtime` 暂存副本。
 */
object LightPluginRuntime {

    /** 全服原生轻插件容器的固定标识。 */
    const val CONTAINER_ID = "TabooLib"

    /** 向 [KernelHooks] 注册的宿主钩子唯一标识。 */
    const val HANDLER_ID = "taboolib:light-plugins"

    /** 保护 [nativeContainer] 启停与交接切换的互斥锁。 */
    private val lock = Any()

    /** 标记首轮目录全量自动加载是否已执行（防重复触发）。 */
    private val initialBootDone = AtomicBoolean(false)

    /** 当前全服存活的原生轻插件容器实例（停服后置空）。 */
    @Volatile
    private var nativeContainer: LightPluginContainer? = null

    /**
     * 当服务端不存在轻插件目录或目录为空时，仅暂存宿主上下文而不提前加载 [LightPluginContainer] 及其依赖类；
     * 一旦调用 [container] 或 [LightPluginContainer.activeContainers] 时自动惰性物化。
     */
    @Volatile
    private var pendingHostContext: PluginContext? = null

    /**
     * 获取当前全服原生的 [LightPluginContainer]。
     *
     * @return 活跃的原生容器，尚未激活或已关闭时返回 `null`
     */
    @JvmStatic
    fun container(): LightPluginContainer? {
        val current = nativeContainer
        if (current != null && !current.isClosed) {
            return current
        }
        return materializePendingContainer()
    }

    internal fun ensureMaterialized() {
        if (nativeContainer == null && pendingHostContext != null) {
            materializePendingContainer()
        }
    }

    private fun materializePendingContainer(): LightPluginContainer? {
        val host = pendingHostContext ?: return null
        return synchronized(lock) {
            val existing = nativeContainer
            if (existing != null && !existing.isClosed) {
                return existing
            }
            val pending = pendingHostContext ?: return null
            if (pending.isClosed || pending.isStopped) {
                pendingHostContext = null
                return null
            }
            pendingHostContext = null
            createContainerLocked(pending)
        }
    }

    private fun createContainerLocked(hostContext: PluginContext): LightPluginContainer {
        val dir = directory()
        val dataRoot = dataRoot(hostContext)
        return LightPluginContainer(
            initialHostContext = hostContext,
            directory = dir,
            dataRoot = dataRoot,
            stagingDir = File(dir, ".runtime"),
            containerId = CONTAINER_ID,
            isKernelManaged = true,
            createDirIfMissing = false,
        ).also { nativeContainer = it }
    }

    private fun hasAnyLightPluginJar(dir: File): Boolean {
        if (!dir.isDirectory) return false
        val files = dir.listFiles { f -> f.isFile && !f.name.startsWith(".") && f.name.endsWith(".jar", ignoreCase = true) }
        return files != null && files.isNotEmpty()
    }

    /**
     * 解析当前生效的原生轻插件目录（默认 `./light-plugins`，支持系统属性与 `env.properties` 覆盖）。
     *
     * @return 原生轻插件根目录
     */
    @JvmStatic
    fun directory(): File {
        return File(Environment.fileLightPlugins())
    }

    /**
     * 解析原生轻插件的数据目录根：
     * - 未配置时默认与宿主普通插件同级位于 `plugins/`（取宿主 `dataFolder` 的父目录，缺失或无父目录时回退 `./plugins`）；
     * - 可通过 `-Dtaboolib.light-plugins-data` 或 `env.properties` 中的 `file-light-plugins-data` 覆盖：
     *   - `self`：与当前原生轻插件目录一致（即 [directory]，数据落于 `light-plugins/<id>/`）；
     *   - `plugins`：强制回退默认 `plugins/` 目录；
     *   - 其余路径（如 `light-plugins`、`plugins/Frontier` 或绝对路径）：按对应目录解析，数据落于 `<路径>/<id>/`。
     *
     * @param hostContext 承载宿主插件上下文
     * @return 原生轻插件数据根目录
     */
    @JvmStatic
    fun dataRoot(hostContext: PluginContext): File {
        val configured = Environment.fileLightPluginsData()
        if (configured != null) {
            return when {
                configured.equals("self", ignoreCase = true) -> directory()
                configured.equals("plugins", ignoreCase = true) -> defaultPluginsDataRoot(hostContext)
                else -> File(configured)
            }
        }
        return defaultPluginsDataRoot(hostContext)
    }

    private fun defaultPluginsDataRoot(hostContext: PluginContext): File {
        val hostData = hostContext.dataFolder ?: runCatching { getDataFolder(hostContext) }.getOrNull()
        return hostData?.parentFile ?: File("plugins")
    }

    /**
     * 响应全服首个 TabooLib 插件启用，创建并调度原生轻插件容器初始化。
     *
     * @param hostContext 首个承载宿主插件上下文
     */
    internal fun startNative(hostContext: PluginContext) {
        val dir = directory()
        if (!hasAnyLightPluginJar(dir)) {
            synchronized(lock) {
                val existing = nativeContainer
                if (existing != null && !existing.isClosed) {
                    return
                }
                initialBootDone.set(true)
                pendingHostContext = hostContext
            }
            return
        }
        val container = synchronized(lock) {
            val existing = nativeContainer
            if (existing != null && !existing.isClosed) {
                return
            }
            pendingHostContext = null
            initialBootDone.set(false)
            createContainerLocked(hostContext)
        }
        scheduleInitialBoot(container, hostContext)
    }

    /**
     * 响应承载宿主卸载或热重载，将原生容器及已加载轻插件迁移至新的存活宿主。
     *
     * @param newHost 接管承载的新宿主插件上下文
     */
    internal fun handoffNative(newHost: PluginContext) {
        val container = synchronized(lock) {
            val cur = nativeContainer
            if (cur == null && pendingHostContext != null) {
                pendingHostContext = newHost
                return
            }
            cur
        } ?: return
        if (container.isClosed) {
            return
        }
        val results = container.rebindHost(newHost)
        if (results.isNotEmpty()) {
            logLoadSummary("Rebound", newHost.pluginId, results)
        }
        if (!initialBootDone.get()) {
            scheduleInitialBoot(container, newHost)
        }
    }

    /**
     * 响应某个原生插件停用或分离，先按拓扑逆序卸载原生容器中直接或间接依赖它的轻插件。
     *
     * @param pluginContext 即将停用或已分离的原生插件上下文
     */
    internal fun onNativePluginDetach(pluginContext: PluginContext) {
        val container = synchronized(lock) { nativeContainer } ?: return
        if (container.isClosed) {
            return
        }
        val results = container.unloadNativeDependents(pluginContext.pluginId)
        if (results.isNotEmpty()) {
            logLoadSummary("Unloaded dependents of '${pluginContext.pluginId}':", container.hostId, results)
        }
    }

    /**
     * 响应全服最后一个 TabooLib 插件卸载，关闭原生容器并释放全部轻插件资源。
     */
    internal fun stopNative() {
        val toClose = synchronized(lock) {
            pendingHostContext = null
            val current = nativeContainer
            nativeContainer = null
            initialBootDone.set(false)
            current
        }
        toClose?.close()
    }

    /**
     * 安排在宿主插件进入 [LifeCycle.ACTIVE] 阶段后执行首轮轻插件批量加载。
     *
     * @param container   原生轻插件容器
     * @param hostContext 当前承载宿主上下文
     */
    private fun scheduleInitialBoot(container: LightPluginContainer, hostContext: PluginContext) {
        val bootAction = Runnable {
            if (container.isClosed || hostContext.isClosed || container.hostContext !== hostContext) {
                return@Runnable
            }
            if (!initialBootDone.compareAndSet(false, true)) {
                return@Runnable
            }
            if (container.directory.isDirectory) {
                val results = container.loadAll()
                if (results.isNotEmpty()) {
                    logLoadSummary("Loaded", hostContext.pluginId, results)
                }
            }
        }
        if (hostContext.currentLifeCycle.ordinal >= LifeCycle.ACTIVE.ordinal) {
            bootAction.run()
        } else {
            hostContext.registerLifeCycleTask(LifeCycle.ACTIVE, 0, bootAction)
        }
    }

    /**
     * 打印批量加载或宿主迁移的结果汇总与单条失败告警。
     *
     * @param verb         动作动词（如 `Loaded`、`Rebound`）
     * @param hostPluginId 当前承载宿主插件 ID
     * @param results      批量操作结果列表
     */
    private fun logLoadSummary(verb: String, hostPluginId: String, results: List<LightPluginResult>) {
        val ok = results.count { it.success }
        val fail = results.size - ok
        val failSuffix = if (fail > 0) " ($fail failed)" else ""
        TabooLib.println("$verb $ok/${results.size} light plugin(s) via host '$hostPluginId'$failSuffix.")
        for (res in results) {
            if (!res.success) {
                TabooLib.warning("LightPlugin '${res.id}' failed: ${res.message}")
            }
        }
    }
}
