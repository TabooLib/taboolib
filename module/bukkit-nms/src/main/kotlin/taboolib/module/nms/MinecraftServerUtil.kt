@file:Suppress("UNCHECKED_CAST")

package taboolib.module.nms

import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.tabooproject.reflex.Reflex.Companion.getProperty
import taboolib.common.TabooLib
import taboolib.common.io.getRunningClassNames
import taboolib.common.io.runningClassNames
import taboolib.common.io.taboolibPath
import taboolib.common.platform.KernelScoped
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import taboolib.common.platform.event.SubscribeEvent
import taboolib.common.reflect.ClassHelper
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.kernel.KernelHooks
import taboolib.common.runtime.kernel.KernelHostHandler
import taboolib.common.util.unsafeLazy
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

private val nmsProxyClassMap = ConcurrentHashMap<String, Class<*>>()

private val nmsProxyInstanceMap = ConcurrentHashMap<String, Any>()

private val PLUGIN_NMS_CLASS_MAP_KEY = ContextKey.of<ConcurrentHashMap<String, Class<*>>>("MinecraftServerUtil.nmsProxyClassMap")

private val PLUGIN_NMS_INSTANCE_MAP_KEY = ContextKey.of<ConcurrentHashMap<String, Any>>("MinecraftServerUtil.nmsProxyInstanceMap")

private fun isCorePoolLoader(loader: ClassLoader?): Boolean {
    return loader == null || loader === TabooLib::class.java.classLoader || loader === AsmClassTranslation::class.java.classLoader
}

private fun resolveProxyOwnerContext(clazz: Class<*>, bindClass: String): PluginContext? {
    if (!isCorePoolLoader(clazz.classLoader)) {
        val byClass = TabooLib.contextOfOrNull(clazz)
        if (byClass != null && !byClass.isClosed) {
            return byClass
        }
    }
    if (!bindClass.startsWith(taboolibPath)) {
        val active = TabooLib.activeContextOrNull()
        val activeCl = active?.pluginClassLoader
        if (active != null && !active.isClosed && activeCl != null && !isCorePoolLoader(activeCl)) {
            if (activeCl.getResource(bindClass.replace('.', '/') + ".class") != null) {
                return active
            }
        }
    }
    return null
}

private val packetPool = ConcurrentHashMap<UUID, ExecutorService>()

private fun newPacketExecutor(playerName: String): ExecutorService {
    return Executors.newSingleThreadExecutor { task ->
        Thread(task, "taboolib-packet-$playerName").apply { isDaemon = true }
    }
}

/**
 * 服务器是否在运行
 */
val isBukkitServerRunning: Boolean
    get() {
        return try {
            !Bukkit.getServer().getProperty<Boolean>("console/stopped")!!
        } catch (ex: NoSuchFieldException) {
            !Bukkit.getServer().getProperty<Boolean>("console/hasStopped")!!
        }
    }

/**
 * 获取 MinecraftServer 实例
 */
val minecraftServerObject: Any by unsafeLazy {
    Bukkit.getServer().getProperty("console")!!
}

/**
 * 获取 OBC 类
 */
fun obcClass(name: String): Class<*> {
    return if (MinecraftVersion.isUniversalCraftBukkit) {
        ClassHelper.getClass("org.bukkit.craftbukkit.$name")
    } else {
        ClassHelper.getClass("org.bukkit.craftbukkit.${MinecraftVersion.minecraftVersion}.$name")
    }
}

/**
 * 获取 NMS 类
 */
fun nmsClass(name: String): Class<*> {
    return if (MinecraftVersion.isUnobfuscated) {
        ClassHelper.getClass("net.minecraft.$name")
    } else {
        val className = name.split('.').last()
        if (MinecraftVersion.isUniversal) {
            ClassHelper.getClass(MinecraftVersion.paperMapping.classMapMojangS2F[className]?.replace('/', '.') ?: MinecraftVersion.spigotMapping.classMapSpigotS2F[className]?.replace('/', '.') ?: throw ClassNotFoundException(className))
        } else {
            ClassHelper.getClass("net.minecraft.server.${MinecraftVersion.minecraftVersion}.$className")
        }
    }
}

@Synchronized
fun <T> nmsProxy(clazz: Class<T>, bind: String = "{name}Impl", vararg parameter: Any): T {
    return nmsProxy(clazz, bind, emptyList(), *parameter)
}

@Synchronized
fun <T> nmsProxy(clazz: Class<T>, bind: String = "{name}Impl", parent: List<String> = emptyList(), vararg parameter: Any): T {
    val bindClass = bind.replace("{name}", clazz.name)
    val ownerCtx = resolveProxyOwnerContext(clazz, bindClass)
    val instanceMap = ownerCtx?.getOrPut(PLUGIN_NMS_INSTANCE_MAP_KEY) { ConcurrentHashMap() } ?: nmsProxyInstanceMap
    val key = "${clazz.name}:$bind:${parameter.joinToString(",") { it.javaClass.name.toString() }}"
    // 从缓存中获取
    if (instanceMap.containsKey(key)) {
        return instanceMap[key] as T
    }
    // 获取合适的构造函数并创建实例
    fun <T> createInstance(clazz: Class<T>, parameters: Array<out Any>): T {
        // 遍历所有构造函数
        val constructors = clazz.declaredConstructors
        for (constructor in constructors) {
            val parameterTypes = constructor.parameterTypes
            if (parameterTypes.size != parameters.size) continue
            var isMatch = true
            for (i in parameterTypes.indices) {
                if (!parameterTypes[i].isAssignableFrom(parameters[i].javaClass)) {
                    isMatch = false
                    break
                }
            }
            if (isMatch) {
                constructor.isAccessible = true
                return constructor.newInstance(*parameters) as T
            }
        }
        throw NoSuchMethodException("没有找到匹配的构造函数: ${clazz.name}")
    }
    // 获取代理类并实例化
    val newInstance = createInstance(nmsProxyClass(clazz, bind, parent), parameter)
    // 缓存实例
    instanceMap[key] = newInstance!!
    return newInstance
}

inline fun <reified T> nmsProxy(bind: String = "{name}Impl", vararg parameter: Any): T {
    return nmsProxy(T::class.java, bind, emptyList(), *parameter)
}

inline fun <reified T> nmsProxy(bind: String = "{name}Impl", parent: List<String> = emptyList(), vararg parameter: Any): T {
    return nmsProxy(T::class.java, bind, parent, *parameter)
}

@Synchronized
fun <T> nmsProxyClass(clazz: Class<T>, bind: String = "{name}Impl", parent: List<String> = emptyList()): Class<T> {
    parent.forEach { nmsProxyClass(clazz, it) }
    return nmsProxyClass(clazz, bind)
}

@Synchronized
fun <T> nmsProxyClass(clazz: Class<T>, bind: String = "{name}Impl"): Class<T> {
    val bindClass = bind.replace("{name}", clazz.name)
    val ownerCtx = resolveProxyOwnerContext(clazz, bindClass)
    val classMap = ownerCtx?.getOrPut(PLUGIN_NMS_CLASS_MAP_KEY) { ConcurrentHashMap() } ?: nmsProxyClassMap
    val key = "${clazz.name}:$bind"
    // 从缓存中获取
    if (classMap.containsKey(key)) {
        return classMap[key] as Class<T>
    }
    // 生成代理类（插件/轻插件类在各自 PluginContext 的隔离 ScopedAsmClassLoader 中定义，卸载零泄漏）
    val targetLoader = ownerCtx?.pluginClassLoader ?: clazz.classLoader.takeIf { !isCorePoolLoader(it) }
    val defineLoader = ownerCtx?.let { AsmClassLoader.forContext(it) }
    val isOriginal = ownerCtx?.isChild == true
    val newClass = AsmClassTranslation(bindClass, targetLoader, isOriginal).createNewClass(defineLoader, ownerCtx)
    // 从 bindClass 实际所在的 JAR/目录（涵盖共享 CorePool 模块 JAR、常规插件 JAR 与轻插件 JAR）发现全部 $ 内部类与 Lambda，
    // 登记为子优先延迟转译加载，避免开服阶段同步读盘/校验/定义数十个未执行的内部 Lambda 类。
    val innerNames = LinkedHashSet<String>()
    if (!discoverInnerClasses(bindClass, targetLoader ?: clazz.classLoader ?: AsmClassTranslation::class.java.classLoader, innerNames)) {
        val scannedNames = if (ownerCtx != null) getRunningClassNames(ownerCtx) else runCatching { runningClassNames }.getOrDefault(emptySet())
        scannedNames.filterTo(innerNames) { it.startsWith("$bindClass\$") }
    }
    innerNames.forEach { name ->
        val supplier = {
            val loaded = AsmClassTranslation(name, targetLoader, isOriginal).createNewClass(defineLoader, ownerCtx)
            classMap["$name:$bind"] = loaded
            loaded
        }
        if (defineLoader != null) {
            defineLoader.registerLazy(name, supplier)
        } else {
            AsmClassLoader.registerLazy(name, supplier)
        }
    }
    // 缓存代理类
    classMap[key] = newClass
    return newClass as Class<T>
}

private val jarInnerClassesCache = ConcurrentHashMap<String, List<String>>()

private fun discoverInnerClasses(bindClass: String, preferredLoader: ClassLoader?, out: MutableSet<String>): Boolean {
    val internalName = bindClass.replace('.', '/')
    val resourcePath = "$internalName.class"
    val innerPrefix = "$internalName\$"
    val loaders = listOfNotNull(
        preferredLoader,
        AsmClassTranslation::class.java.classLoader,
        TabooLib::class.java.classLoader,
    ).distinct()
    val url = loaders.firstNotNullOfOrNull { it.getResource(resourcePath) } ?: return false
    return when (url.protocol) {
        "jar" -> {
            runCatching {
                val conn = url.openConnection() as java.net.JarURLConnection
                val jarPath = java.io.File(conn.jarFileURL.toURI())
                val cacheKey = "${jarPath.absolutePath}|${jarPath.length()}|${jarPath.lastModified()}"
                val allInners = jarInnerClassesCache.computeIfAbsent(cacheKey) {
                    val found = ArrayList<String>()
                    java.util.jar.JarFile(jarPath).use { jar ->
                        val entries = jar.entries()
                        while (entries.hasMoreElements()) {
                            val entry = entries.nextElement()
                            val entryName = entry.name
                            if (!entry.isDirectory && entryName.indexOf('$') >= 0 && entryName.endsWith(".class")) {
                                found.add(entryName)
                            }
                        }
                    }
                    found
                }
                for (entryName in allInners) {
                    if (entryName.startsWith(innerPrefix)) {
                        out += entryName.removeSuffix(".class").replace('/', '.')
                    }
                }
                true
            }.getOrDefault(false)
        }
        "file" -> {
            runCatching {
                val classFile = java.io.File(url.toURI())
                val parentDir = classFile.parentFile ?: return@runCatching false
                val simplePrefix = internalName.substringAfterLast('/') + "$"
                val pkgPrefix = bindClass.substringBeforeLast('.', "")
                parentDir.listFiles { f -> f.isFile && f.name.startsWith(simplePrefix) && f.name.endsWith(".class") }?.forEach { f ->
                    val simpleName = f.name.removeSuffix(".class")
                    out += if (pkgPrefix.isEmpty()) simpleName else "$pkgPrefix.$simpleName"
                }
                true
            }.getOrDefault(false)
        }
        else -> false
    }
}

inline fun <reified T> nmsProxyClass(bind: String = "{name}Impl", parent: List<String> = emptyList()): Class<T> {
    return nmsProxyClass(T::class.java, bind, parent)
}

/**
 * 向玩家发送打包数据包（异步，1.19.4+）
 */
fun Player.sendBundlePacket(vararg packet: Any): CompletableFuture<Void> {
    return sendBundlePacket(packet.toList())
}

/**
 * 向玩家发送打包数据包（异步，1.19.4+）
 */
fun Player.sendBundlePacket(packet: List<Any>): CompletableFuture<Void> {
    if (MinecraftVersion.isBundlePacketSupported) {
        val bundlePacket = PacketSender.createBundlePacket(packet)
        if (bundlePacket != null) {
            return sendPacket(bundlePacket)
        }
    }
    return CompletableFuture.allOf(*packet.map { sendPacket(it) }.toTypedArray())
}

/**
 * 向玩家发送数据包（异步）
 */
fun Player.sendPacket(packet: Any): CompletableFuture<Void> {
    val future = CompletableFuture<Void>()
    if (!isOnline) {
        future.completeExceptionally(IllegalStateException("Player $name is offline"))
        return future
    }
    PoolListener.ensureRegistered()
    val pool = packetPool.computeIfAbsent(uniqueId) { newPacketExecutor(name) }
    if (!isOnline) {
        if (packetPool.remove(uniqueId, pool)) {
            pool.shutdownNow()
        }
        future.completeExceptionally(IllegalStateException("Player $name is offline"))
        return future
    }
    try {
        pool.submit {
            try {
                sendPacketBlocking(packet)
                future.complete(null)
            } catch (e: Throwable) {
                future.completeExceptionally(e)
                e.printStackTrace()
            }
        }
    } catch (e: RejectedExecutionException) {
        future.completeExceptionally(e)
    }
    return future
}

/**
 * 向玩家发送打包数据包（1.19.4+）
 */
fun Player.sendBundlePacketBlocking(vararg packet: Any) {
    sendBundlePacketBlocking(packet.toList())
}

/**
 * 向玩家发送打包数据包（1.19.4+）
 */
fun Player.sendBundlePacketBlocking(packet: List<Any>) {
    if (MinecraftVersion.isBundlePacketSupported) {
        val bundlePacket = PacketSender.createBundlePacket(packet)
        if (bundlePacket != null) {
            sendPacketBlocking(bundlePacket)
            return
        }
    }
    packet.forEach { sendPacketBlocking(it) }
}

/**
 * 向玩家发送数据包
 */
fun Player.sendPacketBlocking(packet: Any) {
    PacketSender.sendPacket(this, packet)
}

/**
 * 监听器
 */
@KernelScoped
@PlatformSide(Platform.BUKKIT)
private object PoolListener {

    private val hookRegistered = AtomicBoolean(false)

    private val kernelHostHandler = object : KernelHostHandler {

        override fun id(): String = "taboolib.module.nms.PacketPool"

        override fun onKernelStart(hostContext: PluginContext) {}

        override fun onHostHandoff(oldHost: PluginContext, newHost: PluginContext) {}

        override fun onKernelStop(lastHost: PluginContext) {
            val pools = ArrayList(packetPool.values)
            packetPool.clear()
            pools.forEach { runCatching { it.shutdownNow() } }
        }
    }

    fun ensureRegistered() {
        if (hookRegistered.compareAndSet(false, true)) {
            KernelHooks.registerKernelHandler(kernelHostHandler)
        }
    }

    @SubscribeEvent
    private fun onJoin(e: PlayerJoinEvent) {
        ensureRegistered()
        packetPool.computeIfAbsent(e.player.uniqueId) { newPacketExecutor(e.player.name) }
    }

    @SubscribeEvent
    private fun onQuit(e: PlayerQuitEvent) {
        packetPool.remove(e.player.uniqueId)?.shutdownNow()
    }
}
