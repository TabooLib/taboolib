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
            joinedGate = winner
            val gate = wrapAsApi(winner, apiVersion)
            bound = gate
            return gate
        }
    }

    /** 把跨 ClassLoader 的对象包成 IncisionGateApi（通过 java.lang.reflect.Proxy） */
    private fun wrapAsApi(instance: Any, apiVersion: Int): IncisionGateApi {
        if (instance is IncisionGateApi) return instance
        val proxy = java.lang.reflect.Proxy.newProxyInstance(
            IncisionGateApi::class.java.classLoader,
            arrayOf(IncisionGateApi::class.java),
        ) { _, method, args ->
            val target = instance.javaClass.methods.firstOrNull { it.name == method.name && it.parameterTypes.map(Class<*>::getName) == method.parameterTypes.map(Class<*>::getName) }
                ?: instance.javaClass.methods.firstOrNull { !it.isBridge && it.name == method.name && it.parameterCount == (args?.size ?: 0) }
                ?: throw RuntimeException("跨 ClassLoader gate 无方法 ${method.name}")
            try {
                target.invoke(instance, *(args ?: emptyArray()))
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw e.cause ?: e
            }
        }
        return proxy as IncisionGateApi
    }

}
