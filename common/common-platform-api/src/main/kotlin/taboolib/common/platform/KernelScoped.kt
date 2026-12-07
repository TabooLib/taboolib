package taboolib.common.platform

/**
 * 声明目标类或方法上的 `@SubscribeEvent` / `@Schedule` 属于共享核（KERNEL）作用域：
 *
 * - 多插件同服共存时全服仅在当前活跃宿主插件上挂载 1 份（按方法签名自动去重）；
 * - 宿主插件卸载或热重载时自动无缝交接（Host Handoff）至下一存活插件；
 * - 最后一个存活插件卸载时自动注销监听器并取消定时任务。
 *
 * 标注在类或 `object` 上时，对其内部全部 `@SubscribeEvent` / `@Schedule` 方法生效。
 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class KernelScoped
