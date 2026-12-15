package taboolib.module.incision.runtime

import taboolib.module.incision.diagnostic.Forensics
import taboolib.module.incision.weaver.BodiesClassGenerator

/**
 * 当前插件对 JVM 唯一 IncisionBridge 的反射句柄。
 *
 * 同名 Bridge 可能同时存在于插件与 bootstrap ClassLoader；业务代码若直接调用静态方法，
 * JVM 会在链接时永久绑定到其中一个版本。这里强制所有 lease 与目标路由操作都落到启动期
 * 选定的 canonical 类，避免出现日志显示两个 lease、实际却写入另一份静态表的分裂状态。
 */
internal object CanonicalBridge {

    /** 仅在 Bridge 注入彻底失败时使用；该场景本来就不支持跨 ClassLoader 织入。 */
    private val fallbackBypassMiss = Any()

    @Volatile
    private var bridgeClass: Class<*>? = null

    @Volatile
    private var cachedBypassMiss: Any? = null
    @Volatile private var invalidate: java.lang.reflect.Method? = null
    @Volatile private var routeLookup: java.lang.reflect.Method? = null
    @Volatile private var epoch: java.lang.reflect.Method? = null
    @Volatile private var lookup: java.lang.reflect.Method? = null
    @Volatile private var remember: java.lang.reflect.Method? = null

    /** 只能在 Bridge 注入完成后绑定；重复绑定同一个类是幂等的。 */
    fun bind(type: Class<*>) {
        RuntimeProtocol.bind(type)
        bridgeClass = type
        invalidate = type.methods.firstOrNull { it.name == "invalidatePlans" }
        routeLookup = type.methods.firstOrNull { it.name == "routeId" }
        epoch = type.methods.firstOrNull { it.name == "routeEpoch" }
        lookup = type.methods.firstOrNull { it.name == "combinedPlan" }
        remember = type.methods.firstOrNull { it.name == "rememberPlan" }
        cachedBypassMiss = try {
            type.getMethod("bypassMiss").invoke(null)
        } catch (_: Throwable) {
            null
        }
    }

    fun registerDispatcher(dispatcherClass: Class<*>) {
        invoke("registerLocalDispatcher", arrayOf<Class<*>>(Class::class.java), dispatcherClass)
    }

    fun supportsOutcome(): Boolean = bridgeClass?.methods?.any { it.name == "dispatchOutcome" } ?: true

    fun shareBridge(): Class<*>? = bridgeClass

    fun invalidatePlans() { invalidate?.invoke(null) }
    fun epoch() = epoch?.invoke(null) as? Long
    fun lookupPlan(signature: String) = lookup?.invoke(null, signature)
    fun rememberPlan(signature: String, version: Long, plan: Any) { remember?.invoke(null, signature, version, plan) }
    fun routeId(signature: String): Int? = (routeLookup?.invoke(null, signature) as? Int)?.takeIf { it > 0 }
    fun routeSignature(id: Int): String? = bridgeClass?.getMethod("routeSignature", Int::class.javaPrimitiveType)?.invoke(null, id) as? String

    fun pluginLeaseCount(): Int? {
        val bridge = bridgeClass ?: return null
        return bridge.methods.firstOrNull { it.name == "pluginLeaseCount" && it.parameterCount == 0 }?.invoke(null) as? Int
    }

    fun registerNativeBackend(backendClass: Class<*>, ownsNative: Boolean): Boolean =
        invokeResult(
            "registerNativeBackend",
            arrayOf<Class<*>>(Class::class.java, Boolean::class.javaPrimitiveType!!),
            backendClass,
            ownsNative,
        ) as? Boolean ?: false

    fun transformNative(loader: ClassLoader?, name: String, bytes: ByteArray): ByteArray? =
        invokeResult(
            "transformNative",
            arrayOf<Class<*>>(ClassLoader::class.java, String::class.java, ByteArray::class.java),
            loader,
            name,
            bytes,
        ) as? ByteArray

    fun invokeNative(operation: String, vararg args: Any?): Any? =
        invokeResult(
            "invokeNative",
            arrayOf<Class<*>>(String::class.java, Array<Any?>::class.java),
            operation,
            args,
        )

    fun unregisterNativeBackend(backendClass: Class<*>) {
        invoke("unregisterNativeBackend", arrayOf<Class<*>>(Class::class.java), backendClass)
    }

    fun unregisterDispatcher(classLoader: ClassLoader) {
        invoke("unregisterLocalDispatcher", arrayOf<Class<*>>(ClassLoader::class.java), classLoader)
    }

    fun registerTarget(dispatcherClass: Class<*>, targetSignature: String) {
        invoke(
            "registerLocalTarget",
            arrayOf<Class<*>>(Class::class.java, String::class.java),
            dispatcherClass,
            targetSignature,
        )
    }

    fun unregisterTarget(classLoader: ClassLoader, targetSignature: String) {
        invoke(
            "unregisterLocalTarget",
            arrayOf<Class<*>>(ClassLoader::class.java, String::class.java),
            classLoader,
            targetSignature,
        )
    }

    fun bindSystemHost(host: Any) {
        invoke("bindSystemHost", arrayOf<Class<*>>(Any::class.java), host)
    }

    fun setPluginLease(loader: ClassLoader, active: Boolean) {
        val bridge = bridgeClass ?: return
        if (bridge.methods.none { it.name == "setPluginLease" }) return // 旧 Bridge 没有独立计数
        invoke("setPluginLease", arrayOf(ClassLoader::class.java, Boolean::class.javaPrimitiveType!!), loader, active)
    }

    /** dispatcher 的 lease 数；6.5 中并不等于插件实例数。 */
    fun localLeaseCount(): Int =
        (invokeResult("localLeaseCount", emptyArray<Class<*>>()) as? Number)?.toInt() ?: 0

    @Volatile
    private var accessInvokeSupport: Pair<Class<*>, Boolean>? = null

    /**
     * canonical Bridge 是否提供 side-car 调用宿主 private 方法的入口。
     * 先加载的旧版本插件可能注入了不含该入口的 Bridge；此时含 private 调用的 body 必须跳过生成。
     * 尚未绑定时 side-car 会解析到当前插件随附的 Bridge 副本，视为支持。
     */
    fun supportsAccessInvoke(): Boolean {
        val type = bridgeClass ?: return true
        accessInvokeSupport?.let { (cls, ok) -> if (cls === type) return ok }
        val ok = type.methods.any { it.name == BodiesClassGenerator.ACCESS_INVOKE }
        accessInvokeSupport = type to ok
        return ok
    }

    /** Bypass sentinel 必须来自 canonical Bridge，引用身份才能跨插件 ClassLoader 保持一致。 */
    fun bypassMiss(): Any =
        cachedBypassMiss ?: invokeResult("bypassMiss", emptyArray<Class<*>>()) ?: fallbackBypassMiss

    private fun invoke(name: String, parameterTypes: Array<Class<*>>, vararg args: Any?) {
        invokeResult(name, parameterTypes, *args)
    }

    private fun invokeResult(name: String, parameterTypes: Array<Class<*>>, vararg args: Any?): Any? {
        val type = bridgeClass
        if (type == null) {
            Forensics.warn("Incision canonical Bridge 尚未绑定，忽略操作: $name")
            return null
        }
        return try {
            type.getMethod(name, *parameterTypes).invoke(null, *args)
        } catch (t: Throwable) {
            // 反射包装（InvocationTargetException / Bridge 的 IllegalStateException）的 message 往往为空，输出根因链才可诊断。
            Forensics.warn("Incision canonical Bridge 调用失败: method=$name reason=${describeCauses(t)}")
            null
        }
    }

    private fun describeCauses(t: Throwable): String {
        val parts = ArrayList<String>()
        var cur: Throwable? = t
        while (cur != null && parts.size < 6) {
            parts += "${cur.javaClass.name}: ${cur.message}"
            cur = cur.cause.takeIf { it !== cur }
        }
        return parts.joinToString(" <- ")
    }
}
