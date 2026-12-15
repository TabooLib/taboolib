package taboolib.module.incision.annotation

/** 在两条指令之间（不含边界）选择 Site，目标 ordinal 在区间内重新计数。 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class Slice(val from: Site, val to: Site)
