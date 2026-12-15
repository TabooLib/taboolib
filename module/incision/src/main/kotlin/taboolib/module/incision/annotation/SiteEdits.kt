package taboolib.module.incision.annotation

/** 同一方法中同组的 Site 命中总数；不替代成员各自的 minMatches/maxMatches。 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class MatchGroup(val value: String, val min: Int = 1, val max: Int = 1)

/** 在具体 Site 的指令前/后读出局部变量，调用 (T) -> T，再写回。 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class ModifyVariable(val scope: String, val site: Site, val local: Local)

/** 匹配 JVM 的整型、浮点或字符串字面量；具体类型由 (T) -> T 声明。 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class ModifyConstant(
    val scope: String, val value: String, val ordinal: Int = 0,
    val minMatches: Int = 1, val maxMatches: Int = 1,
)
