package taboolib.module.incision.annotation

/** @Graft handler 的 Theatre 后置参数。slot 是 JVM 物理槽，类型默认从该参数推断。 */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class Local(
    val slot: Int = -1, val descriptor: String = "", val ordinal: Int = -1,
    val name: String = "", val writable: Boolean = false,
)
