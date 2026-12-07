package taboolib.common.env

import org.tabooproject.reflex.ReflexClass

/**
 * TabooLib 运行期按需依赖与资源注入入口（Kotlin 与共享运行时初始化由 `:common:common-core` 接管）。
 *
 * @author sky
 * @since 2021/6/15 6:23 下午
 */
class RuntimeEnv {

    @Throws(Throwable::class)
    fun inject(clazz: ReflexClass): Int {
        return ENV_ASSETS.loadAssets(clazz) + ENV_DEPENDENCY.loadDependency(clazz)
    }

    companion object {

        @JvmField
        val KOTLIN_ID: String = "!kotlin".substring(1)

        @JvmField
        val KOTLIN_COROUTINES_ID: String = "!kotlinx.coroutines".substring(1)

        @JvmField
        val ENV: RuntimeEnv = RuntimeEnv()

        @JvmField
        val ENV_ASSETS: RuntimeEnvAssets = RuntimeEnvAssets()

        @JvmField
        val ENV_DEPENDENCY: RuntimeEnvDependency = RuntimeEnvDependency()

        /** 返回当前运行时真实的 Kotlin 根包名（经共享依赖重定位后自动映射为 `taboolib.deps.kotlin`）。 */
        @JvmStatic
        fun getRelocatedKotlinPackage(): String {
            val marker = "kotlin.Unit"
            return marker.substringBeforeLast('.')
        }

        /** 返回当前运行时真实的 Kotlin Coroutines 根包名（经共享依赖重定位后自动映射为 `taboolib.deps.kotlinx.coroutines`）。 */
        @JvmStatic
        fun getRelocatedKotlinCoroutinesPackage(): String {
            val marker = "kotlinx.coroutines.Job"
            return marker.substringBeforeLast('.')
        }
    }
}
