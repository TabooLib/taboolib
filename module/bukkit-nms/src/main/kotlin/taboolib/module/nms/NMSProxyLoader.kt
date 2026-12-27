package taboolib.module.nms

import taboolib.boot.ClassLoaderBridge
import taboolib.common.BinaryCache
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

/**
 * 在业务类加载前按插件上下文转译 `META-INF/taboolib/nms-proxy/` 下的 `.bin` 代理资源，并挂入对应插件原加载器。
 */
object NMSProxyLoader {

    private val TB = "!taboolib".substring(1)
    private val PREFIX = "META-INF/$TB/nms-proxy/"
    private val INITIALIZED_KEY = ContextKey.of<Boolean>("NMSProxyLoader.initialized")

    /**
     * 按插件上下文幂等执行 `.bin` 代理类转译：
     * - 严格从 `ctx.jarFile` 读取该插件自身的 `META-INF/taboolib/nms-proxy/index`；
     * - 转译产物仅挂入该插件自身的 `PluginClassLoader`（不污染共享核），并在 `ctx.close()` 时删除临时文件。
     */
    @JvmStatic
    @JvmOverloads
    @Throws(Throwable::class)
    fun initForContext(ctx: PluginContext, pluginPackage: String? = null) {
        if (ctx.isClosed) {
            return
        }
        if (ctx.putIfAbsent(INITIALIZED_KEY, true) != null) {
            return
        }
        val source = ctx.jarFile
        val pluginCl = ctx.pluginClassLoader
        if (source == null || !source.isFile || pluginCl == null) {
            return
        }
        try {
            translateAndAttach(source, pluginCl, pluginPackage, ctx)
        } catch (ex: Throwable) {
            ctx.remove(INITIALIZED_KEY)
            throw ex
        }
    }

    private fun translateAndAttach(source: File, targetLoader: ClassLoader, pluginPkg: String?, ctx: PluginContext) {
        // 插件 JAR 已在 URLClassLoader 中打开时，先 O(1) 检查索引条目避免无索引插件重复 new JarFile
        if (targetLoader is URLClassLoader && matchesOwnUrl(source, targetLoader) && targetLoader.findResource("${PREFIX}index") == null) {
            return
        }
        JarFile(source).use { jar ->
            val index = jar.getJarEntry("${PREFIX}index") ?: return
            val transformer = resolveTransformer(targetLoader, pluginPkg)
            val directory = Files.createDirectories(BinaryCache.getCacheFile().toPath().resolve("nms-proxy"))
            val translated = Files.createTempFile(directory, "proxy-", ".jar").toFile()
            var attached = false
            try {
                val manifest = jar.manifest
                val outputStream = Files.newOutputStream(translated.toPath())
                (if (manifest == null) JarOutputStream(outputStream) else JarOutputStream(outputStream, manifest)).use { output ->
                    BufferedReader(InputStreamReader(jar.getInputStream(index), StandardCharsets.UTF_8)).use { names ->
                        while (true) {
                            val trimmed = names.readLine()?.trim() ?: break
                            if (trimmed.isEmpty()) {
                                continue
                            }
                            val path = trimmed.replace('.', '/')
                            val entry = jar.getJarEntry("$PREFIX$path.bin") ?: throw IllegalStateException("Missing packaged NMSProxy class: $trimmed")
                            val rawBytes = jar.getInputStream(entry).use { it.readBytes() }
                            val bytes = ScopedContext.callWith(ctx) { transformer(trimmed, rawBytes) }
                            output.putNextEntry(JarEntry("$path.class"))
                            output.write(bytes)
                            output.closeEntry()
                        }
                    }
                }
                if (targetLoader !is URLClassLoader) {
                    throw IllegalStateException("Cannot attach translated NMSProxy JAR to non-URLClassLoader: ${targetLoader.javaClass.name}")
                }
                ClassLoaderBridge.addUrl(targetLoader, translated.toURI().toURL())
                ctx.registerCloseable {
                    runCatching { Files.deleteIfExists(translated.toPath()) }
                }
                attached = true
                translated.deleteOnExit()
            } finally {
                if (!attached) {
                    Files.deleteIfExists(translated.toPath())
                }
            }
        }
    }

    private fun resolveTransformer(loader: ClassLoader, pluginPkg: String?): (String, ByteArray) -> ByteArray {
        val normalized = pluginPkg?.trim()?.removeSuffix(".")
        if (!normalized.isNullOrEmpty()) {
            val isolatedName = "$normalized.$TB.module.nms.NMSProxyRuntime"
            val isolated = try {
                Class.forName(isolatedName, true, loader)
            } catch (_: ClassNotFoundException) {
                null
            }
            if (isolated != null) {
                val transform = isolated.getMethod("transform", String::class.java, ByteArray::class.java)
                return { name, bytes ->
                    try {
                        transform.invoke(null, name, bytes) as ByteArray
                    } catch (ex: InvocationTargetException) {
                        throw IllegalStateException("NMSProxy translation failed: $name", ex.cause)
                    } catch (ex: IllegalAccessException) {
                        throw IllegalStateException("NMSProxy translation failed: $name", ex)
                    }
                }
            }
        }
        return NMSProxyRuntime::transform
    }

    private fun matchesOwnUrl(source: File, loader: URLClassLoader): Boolean {
        val targetPath = source.toPath().toAbsolutePath().normalize()
        for (url in loader.urLs) {
            if ("file".equals(url.protocol, ignoreCase = true)) {
                try {
                    if (File(url.toURI()).toPath().toAbsolutePath().normalize() == targetPath) {
                        return true
                    }
                } catch (_: Throwable) {
                }
            }
        }
        return false
    }
}
