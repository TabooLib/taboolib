package taboolib.module.incision.annotation

/** 同一目标调用中的共享槽。参数类型为 `ShareRef<T>`；空 namespace 只在当前插件内可见。 */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class Share(val value: String, val namespace: String = "")
