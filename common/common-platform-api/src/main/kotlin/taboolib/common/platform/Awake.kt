package taboolib.common.platform

import taboolib.common.LifeCycle

/**
 * 自唤醒注解，默认在 [LifeCycle.CONST] 阶段运行（为兼容历史用法保留，
 * 自 6.5.0 起已随构造期与 [LifeCycle.INIT] 连续执行，不再早于插件实例化）。
 */
@Retention(AnnotationRetention.RUNTIME)
annotation class Awake(@Suppress("DEPRECATION") val value: LifeCycle = LifeCycle.CONST)