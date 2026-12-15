package taboolib.module.incision.loader

import java.io.File
import java.lang.reflect.Method
import java.net.URLClassLoader
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/** Use a JDK-defined loader, not a ClassLoader subclass defined by the first plugin. */
internal class DetachedNativeOwner private constructor(val type: Class<*>) {
    private val invoke = type.getMethod("sharedNativeInvoke", String::class.java, Array<Any?>::class.java)

    fun invoke(operation: String, args: Array<out Any?>): Any? = invoke.invoke(null, operation, args)

    fun bind(bridge: Class<*>) {
        val transform = bridge.getMethod("transformNative", ClassLoader::class.java, String::class.java, ByteArray::class.java)
        type.getMethod("bind", Method::class.java).invoke(null, transform)
    }

    fun close() { invoke("dispose", emptyArray()) }

    companion object {
        private const val HOST = "io.izzel.incision.bridge.IncisionNativeHost"

        fun create(library: File): DetachedNativeOwner {
            val host = DetachedNativeOwner(loadHost())
            val callback = JvmtiBackend::class.java.getDeclaredMethod(
                "onSharedClassFileLoad", ClassLoader::class.java, String::class.java, ByteArray::class.java,
            )
            val start = host.type.getMethod("start", String::class.java, Method::class.java)
            check(start.invoke(null, library.absolutePath, callback) == true) { "JVMTI initialization failed" }
            return host
        }

        internal fun loadHost(): Class<*> {
            val resource = HOST.replace('.', '/') + ".class"
            val jar = File.createTempFile("incision-native-host-", ".jar").apply { deleteOnExit() }
            try {
                JarOutputStream(jar.outputStream()).use { out ->
                    out.putNextEntry(JarEntry(resource))
                    checkNotNull(javaClass.classLoader.getResourceAsStream(resource)) { "Missing $resource" }.use { it.copyTo(out) }
                    out.closeEntry()
                }
                // Host has no nested classes: it needs no classpath access after definition.
                return URLClassLoader(arrayOf(jar.toURI().toURL()), null).use { Class.forName(HOST, true, it) }
            } finally {
                jar.delete()
            }
        }
    }
}
