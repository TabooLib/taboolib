package taboolib.module.kether

import kotlin.reflect.KClass

@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class KetherProperty(
    val bind: KClass<*>,
    @get:Deprecated("6.5 共享核下所有 Kether 属性默认全服共享，无需再声明 shared 参数")
    val shared: Boolean = false,
)
