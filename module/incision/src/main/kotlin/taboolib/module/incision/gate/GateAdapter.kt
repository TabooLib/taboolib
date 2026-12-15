package taboolib.module.incision.gate

import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/** 仅桥接 Gate 协议接口。不能按运行时类型代理 self、args 或业务返回值。 */
internal object GateAdapter {

    fun wrap(delegate: Any): IncisionGateApi {
        if (delegate is IncisionGateApi) return delegate
        return adapt(delegate, delegate.javaClass, IncisionGateApi::class.java) as IncisionGateApi
    }

    private fun adapt(value: Any, source: Class<*>, expected: Class<*>): Any {
        if (expected.isInstance(value)) return value
        // 注销时归还原始 Token，不能把本地视图再次包装成另一个代理。
        if (Proxy.isProxyClass(value.javaClass)) {
            val handler = Proxy.getInvocationHandler(value) as? Forwarder
            if (handler != null && expected.isInstance(handler.delegate)) return handler.delegate
        }
        return Proxy.newProxyInstance(expected.classLoader, arrayOf(expected), Forwarder(value, source, expected))
    }

    private class Forwarder(val delegate: Any, source: Class<*>, view: Class<*>) : InvocationHandler {
        // 从协议声明取得方法，允许回调及 Token 的具体实现类为 private。
        private val routes = view.methods.associateWith { method ->
            val candidates = source.methods.filter {
                !it.isBridge && it.name == method.name && it.parameterCount == method.parameterCount
            }
            candidates.singleOrNull { it.parameterTypes.contentEquals(method.parameterTypes) }
                ?: candidates.singleOrNull() // 重定位后的接口名称不同
                ?: error("Gate 协议方法不存在或有歧义: $method on ${source.name}")
        }

        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            if (method.declaringClass == Any::class.java) return when (method.name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                else -> "GateAdapter(${delegate.javaClass.name})"
            }
            val target = routes.getValue(method)
            val actual = args ?: emptyArray()
            val result = try {
                when (method.name) {
                    "register", "ensureImplanted" -> target.invoke(delegate, actual[0],
                        adapt(actual[1]!!, method.parameterTypes[1], target.parameterTypes[1]))
                    "unregister" -> target.invoke(delegate,
                        adapt(actual[0]!!, method.parameterTypes[0], target.parameterTypes[0]))
                    else -> target.invoke(delegate, *actual)
                }
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
            return if (method.name == "register") adapt(result, target.returnType, method.returnType) else result
        }
    }
}
