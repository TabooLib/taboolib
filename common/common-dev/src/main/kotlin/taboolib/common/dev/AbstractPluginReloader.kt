package taboolib.common.dev

import taboolib.boot.ClassLoaderRegistry
import taboolib.common.platform.BasicPlatformSession
import taboolib.common.runtime.kernel.KernelHooks
import java.io.File

/**
 * 跨平台开发期常规插件热重载公共骨架。
 *
 * 统一收口插件查找、磁盘源 JAR 校验、硬/软下游依赖护栏、共享类加载器保活（[ClassLoaderRegistry.pinAll]）、
 * 分阶段计时与异常根因解包；各平台子类仅需实现与自身服务端 API 绑定的最小钩子。
 *
 * @param T 平台原生插件类型
 */
abstract class AbstractPluginReloader<T : Any> : DevPluginReloader {

    /**
     * 下游活跃依赖关系快照。
     */
    protected data class Dependents(
        /** 硬依赖目标插件的活跃插件名列表（未传 `--force` 时拒绝重载）。 */
        val hard: List<String> = emptyList(),
        /** 软依赖目标插件的活跃插件名列表（放行但输出陈旧引用告警）。 */
        val soft: List<String> = emptyList(),
    )

    /**
     * 为当前平台共享池保活使用的租约持有者标识。
     */
    protected open val pinHolder: String
        get() = "taboolib:${platformId()}-hot-reload"

    /**
     * 按统一流程执行单插件热重载。
     *
     * @param pluginName 目标插件名称
     * @param force      是否忽略硬依赖护栏强制重载
     * @return 包含阶段耗时与告警的 [DevReloadOutcome]
     */
    override fun reload(pluginName: String, force: Boolean): DevReloadOutcome {
        checkPrecondition()?.let { reason ->
            return DevReloadOutcome(false, pluginName, reason)
        }
        val target = findPlugin(pluginName) ?: return DevReloadOutcome(false, pluginName, "Plugin '$pluginName' is not loaded.")

        val resolvedName = pluginNameOf(target) ?: pluginName
        checkTargetAllowed(target, resolvedName)?.let { reason ->
            return DevReloadOutcome(false, resolvedName, reason)
        }

        val sourceJar = resolveSourceJar(target) ?: return DevReloadOutcome(false, resolvedName, "Cannot locate source JAR on disk for plugin '$resolvedName'.")
        if (!sourceJar.isFile) {
            return DevReloadOutcome(false, resolvedName, "Source JAR does not exist on disk: ${sourceJar.absolutePath}")
        }
        checkJarAllowed(sourceJar, resolvedName)?.let { reason ->
            return DevReloadOutcome(false, resolvedName, reason)
        }

        val warnings = ArrayList<String>()
        val dependents = findDependents(target, resolvedName)
        if (dependents.hard.isNotEmpty()) {
            val joined = dependents.hard.joinToString(", ")
            if (!force) {
                return DevReloadOutcome(
                    false, resolvedName, "Refusing to reload '$resolvedName' because active plugins depend on it: $joined. Re-run with --force to override."
                )
            }
            warnings += "Force-reloaded with active dependents (stale class references may remain): $joined"
        }
        if (dependents.soft.isNotEmpty()) {
            warnings += "Active soft dependents may hold stale references: ${dependents.soft.joinToString(", ")}"
        }

        val totalStart = System.nanoTime()
        return ClassLoaderRegistry.pinAll("taboolib:", pinHolder).use {
            try {
                val unloadStart = System.nanoTime()
                unloadPlugin(target)
                val unloadMs = elapsedMs(unloadStart)

                val loadStart = System.nanoTime()
                val reloaded = loadPlugin(sourceJar) ?: return@use DevReloadOutcome(
                    success = false,
                    pluginName = resolvedName,
                    message = "Failed to load plugin JAR '${sourceJar.name}' (loader returned null).",
                    jarFile = sourceJar,
                    unloadMs = unloadMs,
                    totalMs = elapsedMs(totalStart),
                    warnings = warnings,
                )
                val loadMs = elapsedMs(loadStart)

                val enableStart = System.nanoTime()
                val enabled = enablePlugin(reloaded)
                val enableMs = elapsedMs(enableStart)
                val totalMs = elapsedMs(totalStart)

                val newName = pluginNameOf(reloaded) ?: resolvedName
                val newVer = pluginVersionOf(reloaded) ?: "unknown"
                if (!enabled) {
                    return@use DevReloadOutcome(
                        success = false,
                        pluginName = newName,
                        message = "Plugin '$newName' was loaded from ${sourceJar.name} but failed to enable (see console log).",
                        jarFile = sourceJar,
                        unloadMs = unloadMs,
                        loadMs = loadMs,
                        enableMs = enableMs,
                        totalMs = totalMs,
                        warnings = warnings,
                    )
                }
                val context = KernelHooks.getActivePlugins().firstOrNull { !it.isClosed && it.pluginId.equals(newName, ignoreCase = true) }
                if (context != null) {
                    BasicPlatformSession.notifyReload(context)
                }
                DevReloadOutcome(
                    success = true,
                    pluginName = newName,
                    message = "Reloaded '$newName' v$newVer in ${totalMs}ms (unload=${unloadMs}ms, load=${loadMs}ms, enable=${enableMs}ms).",
                    jarFile = sourceJar,
                    unloadMs = unloadMs,
                    loadMs = loadMs,
                    enableMs = enableMs,
                    totalMs = totalMs,
                    warnings = warnings,
                )
            } catch (ex: Throwable) {
                val root = unwrapCause(ex)
                DevReloadOutcome(
                    success = false,
                    pluginName = resolvedName,
                    message = "Failed to reload '$resolvedName' (${root.javaClass.simpleName}: ${root.message ?: "unknown"}).",
                    jarFile = sourceJar,
                    totalMs = elapsedMs(totalStart),
                    warnings = warnings,
                )
            }
        }
    }

    /**
     * 平台前置环境检查（例如主线程校验）；允许继续时返回 `null`，否则返回拒绝原因。
     *
     * @return 拒绝原因或 `null`
     */
    protected open fun checkPrecondition(): String? {
        return null
    }

    /**
     * 目标插件实例级护栏检查（例如拒绝原生 `paper-plugin.yml` 插件）；允许时返回 `null`。
     *
     * @param plugin       已查找到的插件实例
     * @param resolvedName 插件正式名称
     * @return 拒绝原因或 `null`
     */
    protected open fun checkTargetAllowed(plugin: T, resolvedName: String): String? {
        return null
    }

    /**
     * 磁盘源 JAR 级护栏检查；允许时返回 `null`。
     *
     * @param jarFile      磁盘源 JAR 文件
     * @param resolvedName 插件正式名称
     * @return 拒绝原因或 `null`
     */
    protected open fun checkJarAllowed(jarFile: File, resolvedName: String): String? {
        return null
    }

    /**
     * 按名称（支持大小写不敏感回退）查找当前已加载的插件实例。
     *
     * @param name 插件名
     * @return 插件实例，未加载时返回 `null`
     */
    protected abstract fun findPlugin(name: String): T?

    /**
     * 提取插件实例的正式名称。
     *
     * @param plugin 插件实例
     * @return 插件名称或 `null`
     */
    protected abstract fun pluginNameOf(plugin: T): String?

    /**
     * 提取插件实例的版本号。
     *
     * @param plugin 插件实例
     * @return 版本号或 `null`
     */
    protected abstract fun pluginVersionOf(plugin: T): String?

    /**
     * 定位插件对应的磁盘源 JAR 文件。
     *
     * @param plugin 插件实例
     * @return 磁盘源 JAR 或 `null`
     */
    protected abstract fun resolveSourceJar(plugin: T): File?

    /**
     * 收集当前依赖指定插件的其他活跃插件（硬依赖与软依赖）。
     *
     * @param target       目标插件实例
     * @param resolvedName 目标插件正式名称
     * @return 下游依赖快照
     */
    protected abstract fun findDependents(target: T, resolvedName: String): Dependents

    /**
     * 停用并彻底从服务端管理器及类加载器注册表中摘除旧插件实例。
     *
     * @param plugin 待卸载插件实例
     */
    protected abstract fun unloadPlugin(plugin: T)

    /**
     * 从磁盘 JAR 重新加载插件并完成 `onLoad` 阶段。
     *
     * @param jarFile 磁盘源 JAR 文件
     * @return 新加载的插件实例，失败时返回 `null`
     */
    protected abstract fun loadPlugin(jarFile: File): T?

    /**
     * 启用新加载的插件实例并返回是否成功启用。
     *
     * @param plugin 新加载的插件实例
     * @return 成功启用返回 `true`
     */
    protected abstract fun enablePlugin(plugin: T): Boolean

    companion object {

        /**
         * 从对象类的 `CodeSource` 推导对应的本地磁盘文件（支持 `file:` 与 `jar:` 协议）。
         *
         * @param target 目标对象
         * @return 存在的本地文件或 `null`
         */
        @JvmStatic
        fun resolveCodeSourceFile(target: Any): File? {
            return BasicPlatformSession.resolveCodeSource(target)?.takeIf { it.isFile }
        }

        /**
         * 计算从指定纳秒起点至今的毫秒耗时。
         *
         * @param startNanos `System.nanoTime()` 起点
         * @return 耗时毫秒数
         */
        private fun elapsedMs(startNanos: Long): Long {
            return (System.nanoTime() - startNanos) / 1_000_000L
        }

        /**
         * 展开嵌套异常链，返回最底层根因异常。
         *
         * @param throwable 原始异常
         * @return 根因异常
         */
        private fun unwrapCause(throwable: Throwable): Throwable {
            var current = throwable
            while (current.cause != null && current.cause !== current) {
                current = current.cause!!
            }
            return current
        }
    }
}
