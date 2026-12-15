package taboolib.module.incision.gate

import taboolib.module.incision.diagnostic.Forensics

/**
 * Gate 定位器 — 负责"接入现有网关 + 版本协商"。
 *
 * gate 实例存放于 6.5 共享根的 [SharedGateSlot]；旧版本插件发布在系统 ClassLoader holder 类
 * `taboolib.incision.gate.IncisionGate$V<N>` 中的 gate 仍可被发现。
 *
 * 流程（由 [IncisionBootstrap] 在 ENABLE 阶段调用）：
 * 1. 查共享槽位（及旧 holder 类）是否已有 gate
 * 2. 不存在 → 通过 [GateBootstrapper] 创建并原子发布
 * 3. 存在 → 通过 Proxy 桥接跨 CL 调用
 */
object IncisionGateLocator {

    /** 查找并接入网关；若 JVM 上不存在则自建 */
    fun locateOrCreate(apiVersion: Int): IncisionGateApi {
        val existing = findExistingGate(apiVersion)
        if (existing != null) {
            Forensics.info("Gate located: apiVersion=$apiVersion reused=${existing.javaClass.name}")
            return GateBootstrapper.join(existing)
        }
        val created = GateBootstrapper.bootstrap(apiVersion)
        Forensics.info("Gate created: apiVersion=${created.apiVersion()}")
        return created
    }

    /** 扫描系统 ClassLoader 寻找已有网关实例（任何 API 版本） */
    fun listGates(): List<IncisionGateApi> {
        val sys = ClassLoader.getSystemClassLoader()
        val out = mutableListOf<IncisionGateApi>()
        for (v in 1..MAX_SUPPORTED_VERSION) {
            val delegate = getDelegateFromHolder(sys, v) ?: continue
            out += try {
                GateAdapter.wrap(delegate)
            } catch (t: Throwable) {
                Forensics.error("wrap gate v$v 失败", t)
                continue
            }
        }
        return out
    }

    private fun findExistingGate(apiVersion: Int): Any? {
        val sys = ClassLoader.getSystemClassLoader()
        // 优先查相同 API 版本
        val delegate = getDelegateFromHolder(sys, apiVersion)
        if (delegate != null) return delegate

        // 再查更高版本（向前兼容）
        for (v in (apiVersion + 1)..MAX_SUPPORTED_VERSION) {
            val higher = getDelegateFromHolder(sys, v)
            if (higher != null) {
                Forensics.warn("Gate apiVersion=$v 已存在；本插件 api=$apiVersion 接入兼容子集")
                return higher
            }
        }
        return null
    }

    /** 从 6.5 共享槽位取 gate（兼容旧版本插件的系统 CL holder 类）。 */
    @Suppress("UNUSED_PARAMETER")
    private fun getDelegateFromHolder(sys: ClassLoader, apiVersion: Int): Any? = SharedGateSlot.get(apiVersion)

    private const val MAX_SUPPORTED_VERSION = 9
}
