package taboolib.module.incision.runtime

import taboolib.module.incision.annotation.Share
import taboolib.module.incision.api.Incision
import taboolib.module.incision.api.ShareRef
import java.lang.reflect.Method
import java.lang.reflect.Parameter

/** 按 Java 参数签名验证注入槽位，不依赖 Kotlin 反射。 */
internal object ShareSupport {
    fun validate(method: Method) {
        require(method.parameterCount > 1 && !method.parameters.first().isAnnotationPresent(Share::class.java)) {
            "@Share must follow the context parameter: $method"
        }
        method.parameters.drop(1).forEach { validate(it) }
    }

    fun validate(parameter: Parameter) {
        val share = requireNotNull(parameter.getAnnotation(Share::class.java)) { "Missing @Share: $parameter" }
        require(parameter.type == ShareRef::class.java) { "@Share requires ShareRef<T>: $parameter" }
        ShareRuntime.validate(share.value, share.namespace)
    }

    fun resolve(parameter: Parameter): ShareRef<Any?> {
        val share = requireNotNull(parameter.getAnnotation(Share::class.java))
        return Incision.share(share.value, share.namespace)
    }

    fun args(method: Method): Array<Any?> {
        val parameters = method.parameters
        return Array(parameters.size - 1) { resolve(parameters[it + 1]) }
    }
}
