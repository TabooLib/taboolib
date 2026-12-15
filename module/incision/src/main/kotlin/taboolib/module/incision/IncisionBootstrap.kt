package taboolib.module.incision

import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.platform.Awake
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.kernel.KernelHooks
import taboolib.common.runtime.kernel.KernelHostHandler
import taboolib.module.incision.diagnostic.Checkup
import taboolib.module.incision.diagnostic.ConflictAnalyzer
import taboolib.module.incision.diagnostic.Forensics
import taboolib.module.incision.dsl.Scalpel
import taboolib.module.incision.gate.IncisionGateLocator
import taboolib.module.incision.gate.GateBootstrapper
import taboolib.module.incision.lifecycle.AutoHealHandler
import taboolib.module.incision.loader.InstrumentationBackend
import taboolib.module.incision.loader.JvmtiBackend
import taboolib.module.incision.loader.PipelineBackend
import taboolib.module.incision.reflex.IncisionReflex
import taboolib.module.incision.remap.RemapRouter
import taboolib.module.incision.remap.TabooLibNmsResolver
import taboolib.module.incision.runtime.CanonicalBridge
import taboolib.module.incision.runtime.SurgeryRegistry
import taboolib.module.incision.runtime.TheatreDispatcher
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Incision 模块入口。
 *
 * - CONST：模块对象实例化时先准备织入基础设施（resolver / bridge / pipeline / reflex adapter），
 *   随后由 [taboolib.module.incision.loader.SurgeonScanner] 在同一生命周期内完成扫描与物理织入。
 * - INIT / LOAD：不再承担核心织入动作，留给宿主插件自身生命周期逻辑。
 * - ENABLE：接入 IncisionGate（系统级网关），输出 checkup / 冲突分析 / 后端状态。
 *
 * 该入口仅做"调度与汇总"，具体逻辑分散到 SurgeryRegistry / Checkup / Scalpel 等组件。
 */
@Awake
object IncisionBootstrap {

    /** 当前 incision API 版本，用于网关版本协商 */
    const val API_VERSION = 2

    /** 系统属性名必须运行时拼接，避免插件 Shadow 把协议键误当作 taboolib 包名重定位。 */
    private val backendProperty =
        String(charArrayOf('t', 'a', 'b', 'o', 'o', 'l', 'i', 'b')) + ".incision.backend"

    private val constPrepared = AtomicBoolean(false)
    private val kernelRegistered = AtomicBoolean(false)

    private val kernelHandler = object : KernelHostHandler {
        override fun id(): String = "taboolib.module.incision.IncisionBootstrap"

        override fun onKernelStart(hostContext: PluginContext) = Unit

        override fun onHostHandoff(oldHost: PluginContext, newHost: PluginContext) = Unit

        override fun onKernelStop(lastHost: PluginContext) {
            shutdownGlobal()
        }
    }

    init {
        prepareConst()
    }

    private fun prepareConst() {
        if (!constPrepared.compareAndSet(false, true)) return
        // 0. asm-tree 运行时可用性自检（PrimitiveLoader bootstrap 新增）
        probeAsmTree()
        // 1. 尝试接入 TabooLib 的 NMS resolver（若 :module:bukkit-nms 在 classpath）
        TabooLibNmsResolver.installIfAvailable()
        // 2. 安装反射穿透适配器，让 TabooLib reflex 在 invoke 时自动 withoutIncision
        IncisionReflex.installReflexAdapter()
        // 3. 注入 IncisionBridge 到 bootstrap ClassLoader，使跨 CL 目标（NMS、Bukkit API）能解析桥类
        //    必须在任何 installWeaver/retransform 之前完成
        injectBridgeIntoSystemClassLoader()
        Forensics.info("Incision CONST: api=$API_VERSION resolver=${RemapRouter.name()}")
        // 5. 接入 TabooLib NMSProxy 管线末端（PipelineBackend）
        PipelineBackend.installIntoTabooLib()
    }

    @Awake(LifeCycle.ENABLE)
    fun onEnable() {
        prepareConst()
        if (kernelRegistered.compareAndSet(false, true)) {
            KernelHooks.registerKernelHandler(kernelHandler)
        }
        val context = TabooLib.activeContextOrNull()
        AutoHealHandler.bindPluginContext(context)
        context?.pluginClassLoader?.let { CanonicalBridge.setPluginLease(it, true) }
        Forensics.info("Incision ENABLE: gate / 诊断收尾开始")
        // 1. 接入 / 创建 IncisionGate（幂等）
        try {
            val gate = IncisionGateLocator.locateOrCreate(API_VERSION)
            CanonicalBridge.bindSystemHost(gate)
            Forensics.info("Incision Gate online: api=${gate.apiVersion()}")
        } catch (t: Throwable) {
            Forensics.warn("Incision Gate 接入失败（将使用本地 dispatcher 兜底）：${t.javaClass.name}: ${t.message}")
            if (Forensics.DEBUG) t.printStackTrace()
        }
        // 2. 输出已注册切术的 startup checkup（此时 CONST 阶段的 @Surgeon 已完成注册）
        Checkup.runStartupCheckup()
        // 3. 跑全量冲突分析
        for (r in ConflictAnalyzer.analyzeAll()) {
            ConflictAnalyzer.emit(r)
        }
        // 4. 输出 retransform 后端状态：优先 Instrumentation，回退到 JVMTI native
        if (InstrumentationBackend.available()) {
            Forensics.info("Instrumentation 后端就绪")
        } else if (JvmtiBackend.available()) {
            Forensics.info("JVMTI native 后端就绪（Instrumentation 不可用）")
        } else {
            Forensics.warn("Instrumentation / JVMTI 均不可用 — 仅 NMSProxy 生成期 Pipeline 路径可用")
        }
    }

    @Awake(LifeCycle.DISABLE)
    fun onDisable() {
        val ctx = TabooLib.activeContextOrNull()
        if (ctx != null) {
            val pluginCl = ctx.pluginClassLoader
            if (pluginCl != null) {
                Forensics.info("Incision DISABLE: 卸载插件 ${ctx.pluginId} 的全部 advice")
                try {
                    AutoHealHandler.healByClassLoader(pluginCl)
                } finally {
                    CanonicalBridge.setPluginLease(pluginCl, false)
                    GateBootstrapper.current()?.let { runCatching { it.healByClassLoader(pluginCl) } }
                    taboolib.module.incision.weaver.BridgeClassLoader.INSTANCE.unregisterDelegate(pluginCl)
                }
            }
            return
        }
        shutdownGlobal()
    }

    private fun shutdownGlobal() {
        Forensics.info("Incision SHUTDOWN: 卸载全局全部 advice 并释放底层后端")
        AutoHealHandler.healByClassLoader(IncisionBootstrap::class.java.classLoader)
        SurgeryRegistry.list().toList().forEach { it.heal() }
        Scalpel.shutdown()
        TheatreDispatcher.clear()
        taboolib.module.incision.weaver.BridgeClassLoader.INSTANCE.clear()
        SurgeryRegistry.clear()
        PipelineBackend.clear()
        InstrumentationBackend.clearTransformers()
        // 解绑共享核在桥上的本地 dispatcher 缓存
        CanonicalBridge.unregisterDispatcher(IncisionBootstrap::class.java.classLoader)
        GateBootstrapper.release(IncisionBootstrap::class.java.classLoader)
        JvmtiBackend.dispose()
        constPrepared.set(false)
        kernelRegistered.set(false)
    }

    private fun probeAsmTree() {
        val cl = IncisionBootstrap::class.java.classLoader
        val probes = listOf(
            "org.objectweb.asm.tree.ClassNode",
            "org.objectweb.asm.tree.MethodNode",
            "org.objectweb.asm.tree.InsnList"
        )
        val failed = mutableListOf<String>()
        for (name in probes) {
            try {
                Class.forName(name, false, cl)
            } catch (t: Throwable) {
                failed += "$name(${t.javaClass.simpleName})"
            }
        }
        if (failed.isNotEmpty()) {
            Forensics.warn("asm-tree 不可用 — 缺失: ${failed.joinToString(", ")}")
            return
        }
        if (!Forensics.DEBUG) return
        val asmCoreLoc = runCatching {
            Class.forName("org.objectweb.asm.ClassWriter", false, cl)
                .protectionDomain?.codeSource?.location?.toString()
        }.getOrNull() ?: "?"
        val asmTreeLoc = runCatching {
            Class.forName("org.objectweb.asm.tree.ClassNode", false, cl)
                .protectionDomain?.codeSource?.location?.toString()
        }.getOrNull() ?: "?"
        Forensics.debug("asm-tree probe: loader=${cl.javaClass.name} core=$asmCoreLoc tree=$asmTreeLoc")
        try {
            // 资源路径从实际类对象推导，避免 const/字面量被 relocation 改写成点斜混合的非法路径
            val resourcePath = IncisionBootstrap::class.java.name.replace('.', '/') + ".class"
            val bytes = cl.getResourceAsStream(resourcePath)?.use { it.readBytes() }
            if (bytes != null) {
                val node = org.objectweb.asm.tree.ClassNode()
                org.objectweb.asm.ClassReader(bytes).accept(node, 0)
                Forensics.debug("asm-tree probe OK: name=${node.name} methods=${node.methods.size}")
            }
        } catch (t: Throwable) {
            Forensics.debug("asm-tree probe: tree 读写测试失败 ${t.javaClass.name}: ${t.message}")
        }
    }

    private fun injectBridgeIntoSystemClassLoader() {
        val bridgeClassName = "io.izzel.incision.bridge.IncisionBridge"
        val bridgeInternalName = bridgeClassName.replace('.', '/')
        val sysCL = ClassLoader.getSystemClassLoader()
        // 已存在于 bootstrap 或 system CL — 只需注册 dispatcher
        val existing = try {
            Class.forName(bridgeClassName, true, sysCL)
        } catch (_: Throwable) {
            null
        }
        if (existing != null && (existing.classLoader == null || existing.classLoader === sysCL)) {
            Forensics.info("IncisionBridge 已存在于 ${existing.classLoader ?: "bootstrap"} ClassLoader")
            registerDispatcherOn(existing)
            return
        }
        val resourcePath = "$bridgeInternalName.class"
        val bytes = IncisionBootstrap::class.java.classLoader.getResourceAsStream(resourcePath)?.use { it.readBytes() }
        if (bytes == null) {
            Forensics.warn("IncisionBridge.class 资源未找到: $resourcePath")
            return
        }
        // 显式选择 Instrumentation 时不得探测 native；System.load 的进程级副作用无法在插件 CL 间回滚。
        val forcedBackend = System.getProperty(backendProperty, "auto").lowercase()
        // 路径 1: JVMTI native — defineClass 直接注入 bootstrap CL
        if (forcedBackend != "instrumentation" && JvmtiBackend.available()) {
            val cls = JvmtiBackend.defineClassInClassLoader(null, bridgeClassName, bytes)
            if (cls != null) {
                Forensics.info("IncisionBridge 已注入 bootstrap ClassLoader (JVMTI)")
                registerDispatcherOn(cls)
                return
            }
        }
        // 路径 2: Instrumentation — 打包临时 jar 并 appendToBootstrapClassLoaderSearch
        val inst = InstrumentationBackend.ensure()
        if (inst != null) {
            try {
                val jar = java.io.File.createTempFile("incision-bridge-", ".jar").apply { deleteOnExit() }
                val manifest = java.util.jar.Manifest().apply {
                    mainAttributes[java.util.jar.Attributes.Name.MANIFEST_VERSION] = "1.0"
                }
                java.util.jar.JarOutputStream(java.io.FileOutputStream(jar), manifest).use { out ->
                    out.putNextEntry(java.util.jar.JarEntry("$bridgeInternalName.class"))
                    out.write(bytes)
                    out.closeEntry()
                }
                inst.appendToBootstrapClassLoaderSearch(java.util.jar.JarFile(jar))
                val cls = Class.forName(bridgeClassName, true, sysCL)
                Forensics.info("IncisionBridge 已注入 bootstrap ClassLoader (Instrumentation)")
                registerDispatcherOn(cls)
                return
            } catch (t: Throwable) {
                Forensics.warn("IncisionBridge Instrumentation 注入失败: ${t.javaClass.name}: ${t.message}")
            }
        }
        // 路径 3: fallback — 仅在插件 CL 中，跨 CL 目标无法使用
        runCatching {
            Class.forName(bridgeClassName, true, IncisionBootstrap::class.java.classLoader)
        }.getOrNull()?.let(::registerDispatcherOn)
        Forensics.warn("IncisionBridge 未能注入 bootstrap/system CL — 跨 ClassLoader 目标（NMS、Bukkit API）将不可用")
    }

    private fun registerDispatcherOn(bridgeClass: Class<*>) {
        try {
            // 后续 target 注册、host 绑定与卸载必须复用同一个类句柄，不能再直接链接插件内同名 Bridge。
            CanonicalBridge.bind(bridgeClass)
            JvmtiBackend.bindCanonicalBridge(bridgeClass)
            CanonicalBridge.registerDispatcher(TheatreDispatcher::class.java)
            Forensics.info("IncisionBridge dispatcher 已注册 (CL=${bridgeClass.classLoader ?: "bootstrap"})")
        } catch (t: Throwable) {
            Forensics.warn("IncisionBridge registerLocalDispatcher 失败: ${t.message}")
        }
    }
}
