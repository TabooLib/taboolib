package taboolib.common.platform

import org.tabooproject.reflex.ClassMethod
import org.tabooproject.reflex.ReflexClass
import taboolib.common.LifeCycle
import taboolib.common.inject.ClassVisitor
import taboolib.common.platform.function.runningPlatform
import taboolib.common.platform.function.submit
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext

@Awake
class ClassVisitorSchedule : ClassVisitor(1) {

    override fun targetMethodAnnotations(): Set<String> {
        return setOf(Schedule::class.java.name)
    }

    override fun visit(method: ClassMethod, owner: ReflexClass) {
        val annotation = method.getAnnotationIfPresent(Schedule::class.java) ?: return
        val async = annotation.property("async", false)
        val delay = annotation.property("delay", 0L)
        val period = annotation.property("period", 0L)
        val kernelScoped = method.isAnnotationPresent(KernelScoped::class.java) || owner.structure.isAnnotationPresent(KernelScoped::class.java)
        if (kernelScoped) {
            val params = method.parameter.joinToString(",") { it.name }
            val key = "schedule:${owner.name}#${method.name}($params)"
            val targetPlatform = runningPlatform
            val lazyInstance = LazyOwner(null, owner)
            KernelBindings.register(key) { host ->
                if (runningPlatform != targetPlatform) {
                    null
                } else {
                    val task = submit(async = async, delay = delay, period = period, executor = {
                        val instance = lazyInstance.get()
                        if (instance != null) {
                            method.invoke(instance)
                        } else {
                            method.invokeStatic()
                        }
                    }, ctx = host)
                    AutoCloseable { task.cancel() }
                }
            }
        } else {
            val activeCtx = taboolib.common.TabooLib.activeContextOrNull()
            val lazyInstance = LazyOwner(activeCtx, owner)
            submit(async = async, delay = delay, period = period) {
                val instance = lazyInstance.get()
                if (instance != null) {
                    method.invoke(instance)
                } else {
                    method.invokeStatic()
                }
            }
        }
    }

    override fun getLifeCycle(): LifeCycle {
        return LifeCycle.ACTIVE
    }

    private class LazyOwner(
        private val ctx: PluginContext?,
        private val owner: ReflexClass,
    ) {
        @Volatile
        private var cached: Any? = UNINITIALIZED

        fun get(): Any? {
            val cur = cached
            if (cur !== UNINITIALIZED) {
                return if (cur === NULL_INSTANCE) null else cur
            }
            synchronized(this) {
                val again = cached
                if (again !== UNINITIALIZED) {
                    return if (again === NULL_INSTANCE) null else again
                }
                val instance = if (ctx != null && !ctx.isClosed) {
                    ScopedContext.callWith(ctx) { findInstance(owner) }
                } else {
                    findInstance(owner)
                }
                cached = instance ?: NULL_INSTANCE
                return instance
            }
        }
    }

    companion object {
        private val UNINITIALIZED = Any()
        private val NULL_INSTANCE = Any()
    }
}