package taboolib.common.dev

import taboolib.common.TabooLib
import taboolib.common.light.LightPluginContainer
import taboolib.common.light.LightPluginResult
import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.command.component.CommandBase
import taboolib.common.platform.command.suggestUncheck
import taboolib.common.runtime.CloseReport
import taboolib.common.runtime.RuntimeDiagnostics
import taboolib.common.runtime.kernel.KernelHooks
import java.io.File

/**
 * TabooLib 跨平台内核运维与开发指令路由（`/taboo dev ...` 与 `/taboo light ...`）。
 */
object DevCommandDispatcher {

    /** 根命令名称。 */
    const val ROOT_COMMAND = "taboo"

    /** 执行与补全本指令所需的权限节点。 */
    const val PERMISSION = "taboolib.dev"

    /** 统一输出消息前缀。 */
    private const val PREFIX = "[TabooLib] "

    /**
     * 构建 `/taboo` 指令的 [CommandBase] 命令树定义。
     */
    @JvmStatic
    @JvmOverloads
    fun commandBuilder(
        reloader: DevPluginReloader? = null,
        platformName: String = "this platform",
    ): CommandBase.() -> Unit {
        return commandBuilderLazy({ reloader }, platformName)
    }

    /**
     * 惰性解析 [DevPluginReloader] 的 `/taboo` 指令构建器：仅在真正执行或补全指令时触发 `ServiceLoader`，
     * 避免插件启动期无条件扫描全服 JAR。
     */
    internal fun commandBuilderLazy(
        reloaderProvider: () -> DevPluginReloader?,
        platformName: String = "this platform",
    ): CommandBase.() -> Unit {
        return {
            val reloader = reloaderProvider()
            incorrectCommand { sender, _, _, _ -> sendUsage(sender, reloader != null) }
            incorrectSender { sender, _ -> sendUsage(sender, reloader != null) }
            exec { sendUsage(sender, reloader != null) }

            literal("dev") {
                literal("list") {
                    exec { listActivePlugins(sender) }
                }
                literal("reload", hidden = reloader == null) {
                    if (reloader == null) {
                        exec {
                            sender.sendMessage(
                                "§e${PREFIX}Runtime plugin hot-reload is not supported on $platformName (use '/taboo light reload <id>' for hot-swappable light plugins)."
                            )
                        }
                    } else {
                        val plugin = arg("plugin") { suggestUncheck { reloader.listPluginNames().sorted() } }
                        val flags = optionalArg("flags") { suggestUncheck { listOf("--force") } }
                        exec {
                            val force = ctx[flags].orEmpty().split(' ').any { it.equals("--force", ignoreCase = true) || it.equals("-f", ignoreCase = true) }
                            reloadPlatformPlugin(sender, reloader, ctx[plugin], force)
                        }
                    }
                }
            }

            literal("light") {
                literal("list") {
                    val container = optionalArg("container") { suggestUncheck { activeContainerIds() } }
                    exec { withContainers(sender) { listLightPlugins(it, ctx[container], sender) } }
                }
                literal("load") {
                    val jar = arg("jar") { suggestUncheck { activeJarNames() } }
                    val container = optionalArg("container") { suggestUncheck { activeContainerIds() } }
                    exec { withContainers(sender) { loadLightPlugin(it, ctx[jar], ctx[container], sender) } }
                }
                literal("reload") {
                    val target = arg("target") { suggestUncheck { listOf("--all") + loadedLightPluginIds() } }
                    val container = optionalArg("container") { suggestUncheck { activeContainerIds() } }
                    exec { withContainers(sender) { reloadLightPlugin(it, ctx[target], ctx[container], sender) } }
                }
                literal("unload") {
                    val id = arg("id") { suggestUncheck { loadedLightPluginIds() } }
                    val container = optionalArg("container") { suggestUncheck { activeContainerIds() } }
                    exec { withContainers(sender) { unloadLightPlugin(it, ctx[id], ctx[container], sender) } }
                }
            }
            literal("runtime") {
                exec { runtime(sender, "status") }
                for (view in listOf("status", "contexts", "resources", "tasks", "listeners", "leaks", "unload-report")) {
                    literal(view) { exec { runtime(sender, view) } }
                }
            }
        }
    }

    private fun runtime(sender: ProxyCommandSender, view: String) {
        if (view == "unload-report" || view == "leaks") {
            val reports = CloseReport.recent()
            if (view == "leaks") {
                val reachable = reports.filter { it.isLoaderReachable }
                sender.sendMessage("${PREFIX}Reachable loaders: ${reachable.size}/${reports.size} (weak references, GC pending is possible)")
                reachable.forEach { sender.sendMessage(it.toString()) }
            } else {
                sender.sendMessage("${PREFIX}Recent unloads: ${reports.size}")
                reports.forEach { sender.sendMessage(it.toString()) }
            }
            return
        }
        val contexts = TabooLib.activeContexts().sortedBy { it.pluginId }
        sender.sendMessage("${PREFIX}Active contexts: ${contexts.size}")
        for (context in contexts) {
            val metrics = RuntimeDiagnostics.of(context)
            val row = buildString {
                append(context.pluginId)
                if (view == "contexts") append(" v${context.pluginVersion} ${context.currentLifeCycle} parent=${context.parent?.pluginId ?: "-"}")
                if (view == "status" || view == "resources") append(" resources=${metrics.resourceCount}")
                if (view == "status" || view == "tasks") append(" tasks=${metrics.taskCount ?: "n/a"}")
                if (view == "status" || view == "listeners") {
                    append(" platformListeners=${metrics.listenerCount ?: "n/a"}")
                    append(" internalListeners=${metrics.internalListenerCount ?: "n/a"}")
                }
            }
            sender.sendMessage(row)

            // 仅在 resources 详情页扫描回调链表，普通状态查询只读计数。
            if (view == "resources") {
                for ((source, count) in context.topCloseableSources(5)) {
                    sender.sendMessage("  $count × $source")
                }
            }
        }
    }

    /**
     * 解析并执行 `/taboo` 指令。
     */
    @JvmStatic
    @JvmOverloads
    fun execute(
        args: List<String>,
        sender: ProxyCommandSender,
        reloader: DevPluginReloader? = null,
        platformName: String = "this platform",
    ) {
        CommandBase().also(commandBuilder(reloader, platformName)).dispatch(sender, args.toTypedArray(), ROOT_COMMAND)
    }

    /**
     * 计算 `/taboo` 指令在当前输入位置上的 Tab 补全候选项。
     */
    @JvmStatic
    @JvmOverloads
    fun complete(
        args: List<String>,
        reloader: DevPluginReloader? = null,
    ): List<String> {
        return CommandBase().also(commandBuilder(reloader)).complete(args.toTypedArray(), name = ROOT_COMMAND)
    }

    private inline fun withContainers(sender: ProxyCommandSender, action: (List<LightPluginContainer>) -> Unit) {
        val containers = LightPluginContainer.activeContainers()
        if (containers.isEmpty()) {
            sender.sendMessage("§e${PREFIX}No active LightPluginContainer registered.")
            return
        }
        action(containers)
    }

    private fun listActivePlugins(sender: ProxyCommandSender) {
        val active = KernelHooks.getActivePlugins()
        val host = KernelHooks.getCurrentHost()
        sender.sendMessage("§b${PREFIX}Active shared-runtime plugins (${active.size}):")
        for (ctx in active) {
            val hostTag = if (ctx === host) " [HOST]" else ""
            sender.sendMessage("§7 - ${ctx.pluginId} v${ctx.pluginVersion}$hostTag")
        }
    }

    private fun reloadPlatformPlugin(
        sender: ProxyCommandSender,
        reloader: DevPluginReloader,
        targetName: String,
        force: Boolean,
    ) {
        val outcome = reloader.reload(targetName, force)
        for (warning in outcome.warnings) {
            sender.sendMessage("§e${PREFIX}Warning: $warning")
        }
        val color = if (outcome.success) "§a" else "§c"
        sender.sendMessage("$color$PREFIX${outcome.message}")
    }

    private fun listLightPlugins(
        containers: List<LightPluginContainer>,
        containerArg: String?,
        sender: ProxyCommandSender,
    ) {
        val targets = if (containerArg != null) {
            listOf(resolveContainer(sender, containers, containerArg) ?: return)
        } else {
            containers
        }
        for (container in targets) {
            val plugins = container.list()
            val hostSuffix = if (container.isKernelManaged) " (host=${container.hostId})" else ""
            sender.sendMessage("§b${PREFIX}LightPlugins in ${container.containerId}$hostSuffix (${plugins.size}):")
            for (plugin in plugins) {
                sender.sendMessage("§7 - ${plugin.id} v${plugin.version}")
            }
        }
    }

    private fun loadLightPlugin(
        containers: List<LightPluginContainer>,
        jarArg: String,
        containerArg: String?,
        sender: ProxyCommandSender,
    ) {
        val container = resolveContainer(sender, containers, containerArg) ?: return
        reportLightResult(sender, container.load(File(jarArg)))
    }

    private fun unloadLightPlugin(
        containers: List<LightPluginContainer>,
        idArg: String,
        containerArg: String?,
        sender: ProxyCommandSender,
    ) {
        val container = resolveContainerForPlugin(sender, containers, idArg, containerArg) ?: return
        reportLightResult(sender, container.unload(idArg))
    }

    private fun reloadLightPlugin(
        containers: List<LightPluginContainer>,
        targetArg: String,
        containerArg: String?,
        sender: ProxyCommandSender,
    ) {
        if (targetArg.equals("--all", ignoreCase = true) || targetArg.equals("all", ignoreCase = true)) {
            val container = resolveContainer(sender, containers, containerArg) ?: return
            val results = container.reloadAll()
            val ok = results.count { it.success }
            sender.sendMessage("§a${PREFIX}Reloaded $ok/${results.size} light plugin(s) in ${container.containerId} (${results.size - ok} failed).")
            results.filterNot { it.success }.forEach { reportLightResult(sender, it) }
            return
        }
        val container = resolveContainerForPlugin(sender, containers, targetArg, containerArg) ?: return
        reportLightResult(sender, container.reload(targetArg))
    }

    private fun activeContainerIds(): List<String> {
        return LightPluginContainer.activeContainers().map { it.containerId }
    }

    private fun activeJarNames(): List<String> {
        return LightPluginContainer.activeContainers().flatMap { it.discoverJars().map(File::getName) }.distinct().sorted()
    }

    private fun loadedLightPluginIds(): List<String> {
        return LightPluginContainer.activeContainers().flatMap { it.list().map { plugin -> plugin.id } }.distinct().sorted()
    }

    private fun resolveContainer(
        sender: ProxyCommandSender,
        containers: List<LightPluginContainer>,
        containerArg: String?,
    ): LightPluginContainer? {
        if (containerArg != null) {
            return LightPluginContainer.find(containerArg) ?: null.also { sender.sendMessage("§c${PREFIX}LightPlugin container '$containerArg' not found.") }
        }
        if (containers.size == 1) {
            return containers[0]
        }
        val names = containers.joinToString(", ") { it.containerId }
        sender.sendMessage("§c${PREFIX}Multiple light plugin containers active ($names); specify [container].")
        return null
    }

    private fun resolveContainerForPlugin(
        sender: ProxyCommandSender,
        containers: List<LightPluginContainer>,
        pluginId: String,
        containerArg: String?,
    ): LightPluginContainer? {
        if (containerArg != null) {
            return resolveContainer(sender, containers, containerArg)
        }
        val matches = containers.filter { it.get(pluginId) != null }
        return when (matches.size) {
            1 -> matches[0]
            0 -> resolveContainer(sender, containers, null)
            else -> {
                val names = matches.joinToString(", ") { it.containerId }
                sender.sendMessage("§c${PREFIX}LightPlugin '$pluginId' exists in multiple containers ($names); specify [container].")
                null
            }
        }
    }

    private fun reportLightResult(sender: ProxyCommandSender, result: LightPluginResult) {
        val color = if (result.success) "§a" else "§c"
        sender.sendMessage("$color$PREFIX${result.message}")
    }

    private fun sendUsage(sender: ProxyCommandSender, hasPluginReloader: Boolean) {
        sender.sendMessage("§b${PREFIX}Usage:")
        sender.sendMessage("§7  /taboo runtime [status|contexts|resources|tasks|listeners|leaks|unload-report]")
        sender.sendMessage("§7  /taboo dev list - List active TabooLib plugins")
        if (hasPluginReloader) {
            sender.sendMessage("§7  /taboo dev reload <plugin> [--force] - Hot-reload a platform plugin")
        }
        sender.sendMessage("§7  /taboo light list [container] - List loaded light plugins")
        sender.sendMessage("§7  /taboo light load <jar> [container] - Load a light plugin JAR")
        sender.sendMessage("§7  /taboo light reload <id|--all> [container] - Hot-reload light plugin(s)")
        sender.sendMessage("§7  /taboo light unload <id> [container] - Unload a light plugin")
    }
}
