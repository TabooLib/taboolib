package taboolib.module.incision.gate

import taboolib.module.incision.diagnostic.Forensics
import taboolib.module.incision.runtime.CanonicalBridge

/**
 * IncisionGate 引导器 — 决定 gate 实例的承载方式。
 *
 * gate 实例发布到 6.5 共享运行时的跨 ClassLoader 共享根（见 [SharedGateSlot]），
 * 所有插件经同一槽位接入同一个 [DefaultIncisionGate]；不再依赖 Instrumentation 合成系统 ClassLoader holder 类。
 *
 * 由于跨 ClassLoader 类型不能直接传递，所有调用都通过 `IncisionGateApi` 的
 * **基础类型签名** 进行（proxy 时按方法名与参数类型匹配，不需要类型一致）。
 */
object GateBootstrapper {

    @Volatile
    private var bound: IncisionGateApi? = null

    fun current(): IncisionGateApi? = bound

    /**
     * 释放当前插件对 Gate 的 lease；必须先清 advice 再断开 delegate，避免共享槽位持有旧插件 ClassLoader。
     */
    @Synchronized
    fun release(classLoader: ClassLoader) {
        val gate = bound ?: return
        runCatching { gate.healByClassLoader(classLoader) }
        bound = null
        // 槽位是 JVM 共享对象。任一插件单独 disable 都不能清掉其他 lease 正在使用的 gate；
        // canonical Bridge 在最后一个 dispatcher 注销时同步断开 systemHost，二者必须一起归零。
        // 最后一个 lease 归零时清除本插件接入的那个实例（无论是否由本插件发布），
        // 否则后接入的插件最后卸载时，槽位会残留已卸载发布者的 gate 与其 ClassLoader。
        if (CanonicalBridge.localLeaseCount() == 0) {
            joinedGate?.let { SharedGateSlot.clear(gate.apiVersion(), it) }
        }
        joinedGate = null
    }

    /** 本插件接入的共享槽位原始实例（未经 Proxy 包装），用于按身份清除。 */
    @Volatile
    private var joinedGate: Any? = null

    /**
     * 接入或创建 Gate。通过 6.5 共享根 [SharedGateSlot] 发布，不依赖 Instrumentation；
     * 并发启动的多个插件以 putIfAbsent 仲裁，只有一个实例生效。
     */
    fun bootstrap(apiVersion: Int): IncisionGateApi {
        bound?.let { return it }
        synchronized(this) {
            bound?.let { return it }
            val created = DefaultIncisionGate(apiVersion)
            val winner = try {
                SharedGateSlot.publishIfAbsent(apiVersion, created)
            } catch (t: Throwable) {
                Forensics.warn("Gate 共享槽位不可用，退回进程内单例：${t.javaClass.name}: ${t.message}")
                created
            }
            return join(winner)
        }
    }

    /** 发现已有实例也必须记录绑定，否则 release 无法清理当前插件。 */
    @Synchronized
    internal fun join(instance: Any): IncisionGateApi {
        bound?.let { return it }
        val gate = GateAdapter.wrap(instance)
        joinedGate = instance
        bound = gate
        return gate
    }

}
