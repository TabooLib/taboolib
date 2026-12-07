package taboolib.module.nms

import java.security.ProtectionDomain
import java.util.concurrent.ConcurrentHashMap

abstract class AbstractAsmClassLoader(parent: ClassLoader) : ClassLoader(parent) {

    private val lazySuppliers = ConcurrentHashMap<String, () -> Class<*>>()

    protected fun defineBinaryClass(binaryName: String, arr: ByteArray, domain: ProtectionDomain): Class<*> {
        synchronized(getClassLoadingLock(binaryName)) {
            findLoadedClass(binaryName)?.let { return it }
            return defineClass(binaryName, arr, 0, arr.size, domain)
        }
    }

    internal fun findLoaded(name: String): Class<*>? = findLoadedClass(name)

    /** 登记延迟转译/加载的 NMS 内部类，首次被引用时以子优先语义定义，避免启动阶段同步定义数十个未用到的 Lambda 内部类。 */
    internal fun registerLazy(name: String, supplier: () -> Class<*>) {
        lazySuppliers.putIfAbsent(name.replace('/', '.'), supplier)
    }

    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        val supplier = lazySuppliers[name]
        if (supplier != null) {
            synchronized(getClassLoadingLock(name)) {
                var c = findLoadedClass(name)
                if (c == null) {
                    c = supplier()
                    lazySuppliers.remove(name, supplier)
                }
                if (resolve) resolveClass(c)
                return c
            }
        }
        return super.loadClass(name, resolve)
    }

    companion object {
        init {
            registerAsParallelCapable()
        }
    }
}
