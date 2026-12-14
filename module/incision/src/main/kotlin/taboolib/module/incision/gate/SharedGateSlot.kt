package taboolib.module.incision.gate

import taboolib.boot.ClassLoaderBridge

/**
 * Gate 的全服共享槽位。
 *
 * 6.5 共享运行时已经提供跨 ClassLoader 的共享根 [ClassLoaderBridge.sharedMap]（容器与键均为引导类加载器类型，
 * 共享核自身的注册表、锁、运行时状态都放在这里）。Gate 直接存放于其中，不再需要：
 * - 合成 `taboolib.incision.gate.IncisionGate$V<N>` holder 类字节码；
 * - 写临时 jar 并 `Instrumentation.appendToSystemClassLoaderSearch`（依赖 Instrumentation，且临时文件与系统 CL 污染不可回收）。
 *
 * 旧版本插件仍可能只认 holder 类，[legacyDelegate] 保留对它的只读发现，保证新旧版本混跑时接入同一个 Gate。
 */
internal object SharedGateSlot {

    /** 共享根下的命名空间；值为各 API 版本的 gate 实例。键用运行时拼接，避免被重定位改写。 */
    private val namespace = String(charArrayOf('i', 'n', 'c', 'i', 's', 'i', 'o', 'n')) + ".gate"

    private fun key(apiVersion: Int) = "v$apiVersion"

    private fun slots() = ClassLoaderBridge.sharedMap(namespace)

    fun get(apiVersion: Int): Any? = slots()[key(apiVersion)] ?: legacyDelegate(apiVersion)

    /** 原子发布：已有实例时返回已有实例（调用方据此接入，而不是覆盖）。 */
    fun publishIfAbsent(apiVersion: Int, gate: Any): Any = slots().putIfAbsent(key(apiVersion), gate) ?: gate

    /** 仅当槽位仍指向 [gate] 时清除，避免误清其他插件后发布的实例。 */
    fun clear(apiVersion: Int, gate: Any) {
        slots().remove(key(apiVersion), gate)
    }

    /** 兼容旧版本插件通过系统 ClassLoader holder 类发布的 gate。 */
    private fun legacyDelegate(apiVersion: Int): Any? = try {
        Class.forName("taboolib.incision.gate.IncisionGate\$V$apiVersion", false, ClassLoader.getSystemClassLoader())
            .getMethod("getDelegate").invoke(null)
    } catch (_: Throwable) {
        null
    }
}
