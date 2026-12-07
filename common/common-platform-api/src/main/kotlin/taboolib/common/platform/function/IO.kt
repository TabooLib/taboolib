package taboolib.common.platform.function

import taboolib.common.TabooLib
import taboolib.common.io.isDebugMode
import taboolib.common.io.newFile
import taboolib.common.io.runningResources
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.service.PlatformIO
import taboolib.common.runtime.PluginContext
import java.io.File
import java.lang.invoke.MethodHandles
import java.util.jar.JarFile

/**
 * 动态读取当前 PluginContext 的 PlatformIO
 */
inline val ioService: PlatformIO
    get() = getIoService(TabooLib.contextOf(MethodHandles.lookup().lookupClass()))

fun getIoService(ctx: PluginContext): PlatformIO {
    return PlatformFactory.services(ctx)?.io ?: PlatformFactory.getService(ctx)
}

inline val ioServiceOrNull: PlatformIO?
    get() = getIoServiceOrNull(TabooLib.contextOf(MethodHandles.lookup().lookupClass()))

fun getIoServiceOrNull(ctx: PluginContext): PlatformIO? {
    return PlatformFactory.services(ctx)?.io
}

/**
 * 获取控制台对象
 */
@Suppress("NOTHING_TO_INLINE")
inline fun <T> server(): T {
    return ioService.server()
}

/**
 * 打印调试信息
 */
fun debug(vararg message: Any?) {
    if (isDebugMode) message.filterNotNull().forEach { TabooLib.debug(it) }
}

/**
 * 打印日志
 */
@Suppress("NOTHING_TO_INLINE")
inline fun info(vararg message: Any?) {
    info(*message, ctx = TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
}

fun info(vararg message: Any?, ctx: PluginContext) {
    val service = getIoServiceOrNull(ctx)
    if (service != null) {
        service.info(*message)
    } else {
        message.forEach { TabooLib.println(it) }
    }
}

/**
 * 打印错误日志
 */
@Suppress("NOTHING_TO_INLINE")
inline fun severe(vararg message: Any?) {
    severe(*message, ctx = TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
}

fun severe(vararg message: Any?, ctx: PluginContext) {
    val service = getIoServiceOrNull(ctx)
    if (service != null) {
        service.severe(*message)
    } else {
        message.forEach { TabooLib.warning(it) }
    }
}

/**
 * 打印警告日志
 */
@Suppress("NOTHING_TO_INLINE")
inline fun warning(vararg message: Any?) {
    warning(*message, ctx = TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
}

fun warning(vararg message: Any?, ctx: PluginContext) {
    val service = getIoServiceOrNull(ctx)
    if (service != null) {
        service.warning(*message)
    } else {
        message.forEach { TabooLib.warning(it) }
    }
}

/**
 * 释放当前插件内的特定资源文件
 */
@Suppress("NOTHING_TO_INLINE")
inline fun releaseResourceFile(source: String, replace: Boolean = false, target: String = source): File {
    return releaseResourceFile(source, replace, target, TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
}

fun releaseResourceFile(source: String, replace: Boolean = false, target: String = source, ctx: PluginContext): File {
    return getIoService(ctx).releaseResourceFile(source, target, replace)
}

/**
 * 释放当前插件内特定目录下的所有资源文件
 */
@Suppress("NOTHING_TO_INLINE")
inline fun releaseResourceFolder(prefix: String, replace: Boolean = false) {
    releaseResourceFolder(prefix, replace, TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
}

fun releaseResourceFolder(prefix: String, replace: Boolean = false, ctx: PluginContext) {
    val folder = getDataFolder(ctx)
    val pluginJar = ctx.jarFile ?: runCatching { getJarFile(ctx) }.getOrNull()
    if (pluginJar != null && pluginJar.exists()) {
        if (pluginJar.isFile) {
            JarFile(pluginJar).use { jar ->
                val entries = jar.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val path = entry.name
                    if (!entry.isDirectory && !path.endsWith(".class") && path.startsWith(prefix)) {
                        val file = File(folder, path)
                        if (file.exists() && !replace) {
                            continue
                        }
                        jar.getInputStream(entry).use { input ->
                            newFile(file).writeBytes(input.readBytes())
                        }
                    }
                }
            }
        } else if (pluginJar.isDirectory) {
            pluginJar.walk().forEach { src ->
                if (!src.isDirectory && !src.name.endsWith(".class")) {
                    val path = src.relativeTo(pluginJar).path.replace('\\', '/')
                    if (path.startsWith(prefix)) {
                        val file = File(folder, path)
                        if (file.exists() && !replace) {
                            return@forEach
                        }
                        newFile(file).writeBytes(src.readBytes())
                    }
                }
            }
        }
        return
    }
    runningResources.entries.forEach { resource ->
        val path = resource.key
        if (path.startsWith(prefix)) {
            val file = File(folder, path)
            if (file.exists() && !replace) {
                return@forEach
            }
            newFile(file).writeBytes(resource.value)
        }
    }
}

/**
 * 获取当前插件的 Jar 文件对象
 */
@Suppress("NOTHING_TO_INLINE")
inline fun getJarFile(): File {
    return getJarFile(TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
}

fun getJarFile(ctx: PluginContext): File {
    return getIoService(ctx).getJarFile()
}

/**
 * 获取当前插件的配置文件目录
 */
@Suppress("NOTHING_TO_INLINE")
inline fun getDataFolder(): File {
    return getDataFolder(TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
}

fun getDataFolder(ctx: PluginContext): File {
    return getIoService(ctx).getDataFolder()
}

/**
 * 获取当前平台的信息
 */
@Suppress("NOTHING_TO_INLINE")
inline fun getPlatformData(): Map<String, Any> {
    return ioService.getPlatformData()
}
