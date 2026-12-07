package taboolib.module.kether

@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class KetherParser(
    val value: Array<String>,
    val release: Array<String> = [],
    val namespace: String = "kether",
    @get:Deprecated("6.5 共享核下所有 Kether 动作默认全服共享，无需再声明 shared 参数")
    val shared: Boolean = false,
)
