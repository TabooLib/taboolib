package taboolib.common.io

import org.tabooproject.reflex.AnalyseMode
import org.tabooproject.reflex.ClassAnalyser
import org.tabooproject.reflex.LazyClass
import org.tabooproject.reflex.ReflexClass
import org.tabooproject.reflex.ReflexClassMap
import taboolib.common.BinaryCache
import taboolib.common.TabooLib
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.loader.ModuleLoader
import java.io.File
import java.io.InputStream
import java.lang.ref.SoftReference
import java.net.JarURLConnection
import java.net.URISyntaxException
import java.net.URL
import java.net.URLClassLoader
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.jar.JarEntry
import java.util.jar.JarFile

/**
 * 插件本体与共享核 JAR 的类扫描、资源视图及上下文缓存管理。
 */
object PluginScanner {

    val CLASS_MAP_KEY = ContextKey.of<SoftReference<Map<String, ReflexClass>>>("ProjectScanner.runningClassMapInJar")
    val CLASS_NAMES_KEY = ContextKey.of<Set<String>>("ProjectScanner.runningClassNames")
    val RESOURCES_KEY = ContextKey.of<Map<String, ByteArray>>("ProjectScanner.runningResourcesInJar")

    val KNOWN_LIBRARY_PACKAGES = arrayOf(
        "taboolib.",
        "kotlin.",
        "kotlinx.",
        "org.jetbrains.",
        "org.intellij.",
        "org.tabooproject.",
        "org.objectweb.asm.",
        "org.apache.",
        "com.google.",
        "io.netty.",
        "org.slf4j.",
        "com.zaxxer.",
        "com.mysql.",
        "org.h2.",
        "org.sqlite.",
        "redis.clients.",
        "io.lettuce.",
        "com.fasterxml.",
        "javax.",
        "jakarta.",
    )

    fun requireJarFile(ctx: PluginContext): File {
        val jarFile = ctx.jarFile
        check(jarFile != null && jarFile.exists()) {
            "PluginContext '${ctx.pluginId}' is missing a valid jarFile; refusing to scan wrong JAR."
        }
        return jarFile
    }

    /** 获取指定插件上下文本体 JAR 的类映射（按 PluginContext 隔离并软引用缓存）。 */
    fun classMap(ctx: PluginContext): Map<String, ReflexClass> {
        val jarFile = requireJarFile(ctx)
        ctx.get(CLASS_MAP_KEY)?.get()?.let { return it }
        synchronized(ctx) {
            ctx.get(CLASS_MAP_KEY)?.get()?.let { return it }
            val loader = ctx.pluginClassLoader ?: TabooLib::class.java.classLoader
            val built = scanClasses(jarFile.toURI().toURL(), loader, saving = false)
            ctx.put(CLASS_MAP_KEY, SoftReference(built))
            return built
        }
    }

    /** 获取指定插件上下文本体 JAR 的轻量不可变类名集（零 `.class` 解压、零 ASM、零 BinaryCache 落盘）。 */
    fun classNames(ctx: PluginContext): Set<String> {
        val jarFile = requireJarFile(ctx)
        return ctx.getOrCreateOnce(CLASS_NAMES_KEY) {
            ctx.get(CLASS_MAP_KEY)?.get()?.let {
                return@getOrCreateOnce Collections.unmodifiableSet(LinkedHashSet(it.keys))
            }
            val names = LinkedHashSet<String>()
            if (jarFile.isFile) {
                JarFile(jarFile).use { jar ->
                    jar.entries().asSequence()
                        .filter { !it.isDirectory && it.name.endsWith(".class") && !it.name.endsWith("module-info.class") && !it.name.startsWith("META-INF/") }
                        .mapTo(names) { it.name.removeSuffix(".class").replace('/', '.') }
                }
            } else {
                jarFile.walk()
                    .filter { it.isFile && it.extension == "class" && it.name != "module-info.class" }
                    .map { it.relativeTo(jarFile).invariantSeparatorsPath }
                    .filter { !it.startsWith("META-INF/") }
                    .mapTo(names) { it.removeSuffix(".class").replace('/', '.') }
            }
            Collections.unmodifiableSet(names)
        }
    }

    /** 获取指定插件上下文的类映射（排除第三方库）。 */
    fun classMapWithoutLibrary(ctx: PluginContext): Map<String, ReflexClass> {
        val pkg = ctx.pluginPackage?.trim()?.trimEnd('.')
        return classMap(ctx).filterKeys { name ->
            if (name.contains(".library.") || name.contains(".libs.")) {
                return@filterKeys false
            }
            if (!pkg.isNullOrEmpty()) {
                name == pkg || name.startsWith("$pkg.")
            } else {
                !isKnownLibraryPackage(name)
            }
        }
    }

    /** 获取指定插件上下文的顶层类映射（排除匿名类与内部类）。 */
    fun exactClassMap(ctx: PluginContext): Map<String, ReflexClass> {
        return classMap(ctx).filterKeys { !it.contains('$') }
    }

    /** 获取指定插件上下文本体 JAR 的按需资源映射。 */
    fun resources(ctx: PluginContext): Map<String, ByteArray> {
        val jarFile = requireJarFile(ctx)
        return ctx.getOrCreateOnce(RESOURCES_KEY) {
            resourceView(jarFile)
        }
    }

    /** 收集全服共享 CorePool 中全部挂载的 JAR 文件。 */
    fun listMountedCoreModuleJars(): List<File> {
        val cl = TabooLib::class.java.classLoader as? URLClassLoader ?: return emptyList()
        return cl.urLs.mapNotNull { url ->
            if (!"file".equals(url.protocol, ignoreCase = true)) return@mapNotNull null
            runCatching { File(url.toURI()) }.getOrNull()?.takeIf { it.isFile && it.name.endsWith(".jar", ignoreCase = true) }
        }
    }

    /** 计算当前共享 CorePool 挂载 JAR 的轻量版本摘要，供 BinaryCache 联合失效校验。 */
    fun sharedCoreJarsDigest(): String {
        val jars = listMountedCoreModuleJars()
        if (jars.isEmpty()) return ""
        return jars.joinToString(",") { f -> "${f.name}=${f.length()}:${f.lastModified()}" }.digest().take(12)
    }

    fun isKnownLibraryPackage(name: String): Boolean {
        return KNOWN_LIBRARY_PACKAGES.any { name.startsWith(it) }
    }

    fun toLocalFile(url: URL): File {
        return try {
            File(url.toURI())
        } catch (_: IllegalArgumentException) {
            File((url.openConnection() as JarURLConnection).jarFileURL.toURI())
        } catch (_: URISyntaxException) {
            File(url.path)
        }
    }

    /** 扫描 URL 对应的 JAR 或目录中的全部类（支持 Multi-Release JAR 与打包的 NMSProxy 资源）。 */
    fun scanClasses(url: URL, classLoader: ClassLoader, saving: Boolean): Map<String, ReflexClass> {
        val classes = ConcurrentHashMap<String, ReflexClass>()
        val srcFile = toLocalFile(url)
        if (srcFile.isFile) {
            val isPrimary = srcFile.absoluteFile == BinaryCache.primarySrcFile.absoluteFile
            val baseDigest = if (isPrimary) BinaryCache.primarySrcDigest else BinaryCache.cachedFileDigest(srcFile)
            val srcVersion = "$baseDigest:${BinaryCache.scanRuntimeTag()}"
            val cacheName = if (isPrimary) {
                srcFile.nameWithoutExtension
            } else {
                "${srcFile.nameWithoutExtension}-${srcFile.absolutePath.digest().take(8)}"
            }
            BinaryCache.read(cacheName, srcVersion) {
                ReflexClassMap.deserializeFromBytes(it) { name -> Class.forName(name, false, classLoader) }
            }?.let { return it }
            val classFinder = ClassAnalyser.ClassFinder { name -> Class.forName(name, false, classLoader) }
            JarFile(srcFile).use { jar ->
                selectJarClassEntries(jar).forEach { (className, entry) ->
                    val lc = LazyClass.of(className) { Class.forName(className, false, classLoader) }
                    PluginClassIndex.openClassEntry(jar, entry).use { input ->
                        classes[className] = analyseReflexClass(lc, input, classFinder, saving)
                    }
                }
                scanNmsProxyClasses(jar, classLoader, classFinder, saving, classes)
            }
            BinaryCache.save(cacheName, srcVersion) { ReflexClassMap.serializeToBytes(classes) }
        } else {
            val classFinder = ClassAnalyser.ClassFinder { name -> Class.forName(name, false, classLoader) }
            srcFile.walk().filter { it.extension == "class" }.forEach { file ->
                val className = file.relativeTo(srcFile).invariantSeparatorsPath.removeSuffix(".class").replace('/', '.')
                val lc = LazyClass.of(className) { Class.forName(className, false, classLoader) }
                file.inputStream().use { input ->
                    classes[className] = analyseReflexClass(lc, input, classFinder, saving)
                }
            }
        }
        return classes
    }

    /** 读取 URL 对应的 JAR 或目录中的全部非 class 资源内容。 */
    fun scanResources(url: URL): MutableMap<String, ByteArray> {
        val resources = ConcurrentHashMap<String, ByteArray>()
        val srcFile = toLocalFile(url)
        if (srcFile.isFile) {
            JarFile(srcFile).use { jar ->
                jar.stream().filter { !it.name.endsWith(".class") && !it.isDirectory }.forEach { entry ->
                    jar.getInputStream(entry).use { input ->
                        resources[entry.name] = input.readBytes()
                    }
                }
            }
        } else {
            srcFile.walk().filter { !it.isDirectory }.forEach { file ->
                resources[file.relativeTo(srcFile).invariantSeparatorsPath] = file.readBytes()
            }
        }
        return resources
    }

    /** 构建 JAR 或目录的按需读取资源视图（首次访问条目时才读盘）。 */
    fun resourceView(srcFile: File): Map<String, ByteArray> {
        return ResourceMap.of {
            val providers = LinkedHashMap<String, () -> ByteArray>()
            if (srcFile.isFile) {
                JarFile(srcFile).use { jar ->
                    jar.stream().filter { !it.name.endsWith(".class") && !it.isDirectory }.forEach { entry ->
                        val name = entry.name
                        providers[name] = {
                            JarFile(srcFile).use { currentJar ->
                                currentJar.getInputStream(currentJar.getJarEntry(name)).use { it.readBytes() }
                            }
                        }
                    }
                }
            } else {
                srcFile.walk().filter { !it.isDirectory }.forEach { file ->
                    providers[file.relativeTo(srcFile).invariantSeparatorsPath] = { file.readBytes() }
                }
            }
            providers
        }
    }

    fun selectJarClassEntries(jar: JarFile): Map<String, JarEntry> {
        val isMultiRelease = jar.manifest?.mainAttributes?.getValue("Multi-Release")?.equals("true", ignoreCase = true) == true
        val runtimeMajor = BinaryCache.currentJvmMajorVersion()
        val selected = HashMap<String, Pair<Int, JarEntry>>()
        val entries = jar.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            val name = entry.name
            if (entry.isDirectory || !name.endsWith(".class")) continue
            val mrPrefix = ModuleLoader.extractMultiReleasePrefix(name)
            val entryVersion: Int
            val internalName: String
            if (mrPrefix.isNotEmpty()) {
                if (!isMultiRelease) continue
                entryVersion = mrPrefix.substring("META-INF/versions/".length, mrPrefix.length - 1).toIntOrNull() ?: continue
                if (entryVersion > runtimeMajor) continue
                internalName = name.substring(mrPrefix.length, name.length - 6)
            } else {
                if (name.startsWith("META-INF/")) continue
                entryVersion = 0
                internalName = name.substring(0, name.length - 6)
            }
            if (internalName == "module-info") continue
            val className = internalName.replace('/', '.')
            val prev = selected[className]
            if (prev == null || entryVersion > prev.first) {
                selected[className] = entryVersion to entry
            }
        }
        return selected.mapValues { it.value.second }
    }

    fun scanNmsProxyClasses(
        jar: JarFile,
        classLoader: ClassLoader,
        classFinder: ClassAnalyser.ClassFinder,
        saving: Boolean,
        out: MutableMap<String, ReflexClass>,
    ) {
        val proxyIndex = jar.getJarEntry("META-INF/taboolib/nms-proxy/index") ?: return
        val names = jar.getInputStream(proxyIndex).bufferedReader(Charsets.UTF_8).use { it.readLines() }
        names.filter { it.isNotBlank() }.forEach { rawName ->
            val className = rawName.trim().replace('/', '.')
            check(!out.containsKey(className)) { "Duplicate NMSProxy class: $className" }
            val entry = jar.getJarEntry("META-INF/taboolib/nms-proxy/${className.replace('.', '/')}.bin")
                ?: error("Missing packaged NMSProxy class: $className")
            val lc = LazyClass.of(className) { Class.forName(className, false, classLoader) }
            PluginClassIndex.openClassEntry(jar, entry).use { input ->
                out[className] = analyseReflexClass(lc, input, classFinder, saving)
            }
        }
    }

    fun analyseReflexClass(
        lc: LazyClass,
        input: InputStream,
        classFinder: ClassAnalyser.ClassFinder,
        saving: Boolean,
    ): ReflexClass {
        return if (!saving) {
            // 共享模式下 Reflex 位于 L1，必须使用插件 ClassLoader 作为 ClassFinder，
            // 避免 ASM 解析字段/父类/接口类型时退回 L1 的 Class.forName(name) 导致插件与隔离模块类 CNFE。
            ReflexClass(ClassAnalyser.analyseByASM(lc, input, classFinder), AnalyseMode.ASM_ONLY)
        } else {
            ReflexClass.of(lc, input, true)
        }
    }
}
