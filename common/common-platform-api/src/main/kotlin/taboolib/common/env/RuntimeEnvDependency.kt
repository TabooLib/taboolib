package taboolib.common.env

import org.tabooproject.reflex.ReflexClass
import taboolib.boot.ClassLoaderBridge
import taboolib.boot.ClassLoaderRegistry
import taboolib.boot.Environment
import taboolib.boot.MavenRepository
import taboolib.boot.MavenRepository.Artifact
import taboolib.common.TabooLib
import taboolib.common.runtime.MissingPluginContextException
import taboolib.common.runtime.ScopedContext
import taboolib.loader.RuntimeLayers
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.Properties
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * 运行期第三方依赖解析与挂载器。
 *
 * 下载与传递 POM 解析委托 [MavenRepository]，包前缀重定位复用 `:common:common-core` 内置的 ASM 9 引擎
 * （共享核模式下优先挂载到当前 [taboolib.common.runtime.PluginContext.getPluginClassLoader]，避免跨插件污染）。
 */
class RuntimeEnvDependency {

    fun getDependency(clazz: ReflexClass): List<ParsedDependency> {
        return buildList {
            clazz.getAnnotationIfPresent(RuntimeDependency::class.java)?.let {
                add(ParsedDependency(it.properties()))
            }
            clazz.getAnnotationIfPresent(RuntimeDependencies::class.java)?.let { multi ->
                multi.mapList("value").forEach { add(ParsedDependency(it)) }
            }
        }
    }

    @Throws(Throwable::class)
    fun loadDependency(clazz: ReflexClass): Int {
        val baseDir = defaultLibraryDir()
        val sharedOwner = isSharedCoreOwner(clazz)
        val deps = getDependency(clazz)
        var firstFailure: Throwable? = null
        for (dep in deps) {
            if (isAllTestsPresent(splitTests(dep.test()), sharedOwner)) {
                continue
            }
            try {
                loadDependencyInternal(
                    url = dep.value(),
                    baseDir = baseDir,
                    relocation = parseRelocations(dep.relocate()),
                    repository = dep.repository(),
                    ignoreOptional = dep.ignoreOptional(),
                    ignoreException = dep.ignoreException(),
                    transitive = dep.transitive(),
                    scope = dep.scopes(),
                    external = dep.external(),
                    excludes = dep.excludes(),
                    attachToSharedCore = sharedOwner,
                )
            } catch (ex: Throwable) {
                if (firstFailure == null) {
                    firstFailure = ex
                } else {
                    firstFailure.addSuppressed(ex)
                }
            }
        }
        if (firstFailure != null) {
            throw firstFailure
        }
        return deps.size
    }

    @Throws(Throwable::class)
    fun loadDependency(url: String) {
        loadDependency(url, defaultLibraryDir())
    }

    @Throws(Throwable::class)
    fun loadDependency(url: String, repository: String?) {
        loadDependency(url, defaultLibraryDir(), repository)
    }

    @Throws(Throwable::class)
    fun loadDependency(url: String, relocation: List<JarRelocation>) {
        loadDependency(url, defaultLibraryDir(), relocation, null, true, false, true, DEFAULT_SCOPES)
    }

    @Throws(Throwable::class)
    @JvmOverloads
    fun loadDependency(url: String, transitive: Boolean, relocation: List<JarRelocation>, attachToSharedCore: Boolean = false) {
        loadDependencyInternal(url, defaultLibraryDir(), relocation, null, true, false, transitive, DEFAULT_SCOPES, true, emptyList(), attachToSharedCore)
    }

    @Throws(Throwable::class)
    @JvmOverloads
    fun loadDependency(url: String, baseDir: File, repository: String? = null) {
        loadDependency(url, baseDir, emptyList(), repository, true, false, true, DEFAULT_SCOPES)
    }

    @Throws(Throwable::class)
    @JvmOverloads
    fun loadDependency(
        url: String,
        baseDir: File,
        relocation: List<JarRelocation>,
        repository: String?,
        ignoreOptional: Boolean,
        ignoreException: Boolean,
        transitive: Boolean,
        scope: List<DependencyScope>,
        external: Boolean = true,
        excludes: List<String> = emptyList(),
    ) {
        loadDependencyInternal(url, baseDir, relocation, repository, ignoreOptional, ignoreException, transitive, scope, external, excludes, false)
    }

    @Throws(Throwable::class)
    @Suppress("UNUSED_PARAMETER")
    private fun loadDependencyInternal(
        url: String,
        baseDir: File,
        relocation: List<JarRelocation>,
        repository: String?,
        ignoreOptional: Boolean,
        ignoreException: Boolean,
        transitive: Boolean,
        scope: List<DependencyScope>,
        external: Boolean,
        excludes: List<String>,
        attachToSharedCore: Boolean,
    ) {
        val repo = resolveRepository(repository)
        val artifact = parseCoordinate(url)
        try {
            val client = client(baseDir, repo)
            val files: Collection<File> = if (!transitive) {
                listOf(fetchWarmOrClient(client, baseDir, artifact))
            } else {
                val ex = if (excludes.isEmpty()) emptySet() else LinkedHashSet(excludes)
                resolveWarmOrClient(client, baseDir, repo, artifact, ex)
            }
            for (file in files) {
                injectInternal(file, baseDir, relocation, external, attachToSharedCore)
            }
        } catch (ex: Throwable) {
            if (ignoreException) {
                TabooLib.warning("Skipping optional dependency {0}: {1}", url, ex.message)
            } else {
                throw ex
            }
        }
    }

    private fun fetchWarmOrClient(client: MavenRepository, baseDir: File, artifact: Artifact): File {
        if (!artifact.version.endsWith("-SNAPSHOT")) {
            val local = File(baseDir, artifact.path())
            val sha = File(local.path + ".sha1")
            if (local.isFile && local.length() > 0 && sha.isFile && sha.length() in 1..256) {
                return local
            }
        }
        return client.fetch(artifact)
    }

    private fun resolveWarmOrClient(
        client: MavenRepository,
        baseDir: File,
        repo: String,
        artifact: Artifact,
        excludes: Set<String>,
    ): Collection<File> {
        if (artifact.version.endsWith("-SNAPSHOT")) {
            return client.resolve(listOf(artifact), excludes).values
        }
        val pomFile = File(baseDir, artifact.withExt("pom").path())
        val cacheFile = resolveCacheFile(pomFile, repo, excludes)
        if (pomFile.isFile && pomFile.length() > 0 && cacheFile.isFile) {
            val stamp = "${pomFile.length()}:${pomFile.lastModified()}"
            val cached = readResolveCache(baseDir, cacheFile, stamp)
            if (cached != null) {
                return cached
            }
        }
        val resolved = client.resolve(listOf(artifact), excludes).values
        if (pomFile.isFile && pomFile.length() > 0) {
            writeResolveCache(baseDir, cacheFile, "${pomFile.length()}:${pomFile.lastModified()}", resolved)
        }
        return resolved
    }

    private fun resolveCacheFile(pomFile: File, repo: String, excludes: Set<String>): File {
        val key = "$repo|${excludes.sorted().joinToString(",")}"
        val hash = Artifact.sha1(key.toByteArray(StandardCharsets.UTF_8)).substring(0, 10)
        return File(pomFile.parentFile, "${pomFile.name}.tbrel-$hash")
    }

    private fun readResolveCache(baseDir: File, cacheFile: File, expectedStamp: String): List<File>? {
        return runCatching {
            val lines = cacheFile.readLines(StandardCharsets.UTF_8)
            if (lines.isEmpty() || lines[0] != expectedStamp) return null
            val out = ArrayList<File>(lines.size - 1)
            for (i in 1 until lines.size) {
                val rel = lines[i].trim()
                if (rel.isEmpty()) continue
                val f = File(baseDir, rel)
                if (!f.isFile || f.length() <= 0) return null
                out.add(f)
            }
            out
        }.getOrNull()
    }

    private fun writeResolveCache(baseDir: File, cacheFile: File, stamp: String, files: Collection<File>) {
        runCatching {
            val basePath = baseDir.toPath().toAbsolutePath().normalize()
            val sb = StringBuilder(stamp).append('\n')
            for (f in files) {
                val p = f.toPath().toAbsolutePath().normalize()
                if (!p.startsWith(basePath)) return
                sb.append(basePath.relativize(p).toString().replace('\\', '/')).append('\n')
            }
            val tmp = File(cacheFile.parentFile, "${cacheFile.name}.${UUID.randomUUID()}.part")
            try {
                tmp.writeText(sb.toString(), StandardCharsets.UTF_8)
                Artifact.atomicMove(tmp, cacheFile)
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
    }

    internal fun currentEnv(): Properties {
        val ctx = ScopedContext.currentOrNull() ?: return Environment.current()
        val cl = ctx.pluginClassLoader ?: return Environment.current()
        return synchronized(ENV_CACHE) {
            ENV_CACHE.getOrPut(cl) { resolveEnv(ctx) }
        }
    }

    private fun resolveEnv(ctx: taboolib.common.runtime.PluginContext): Properties {
        // 轻插件或子上下文自身不携带 env.properties 时沿 parent 链向上继承宿主配置，避免绕过私有/离线镜像
        var cursor: taboolib.common.runtime.PluginContext? = ctx
        while (cursor != null) {
            val loader = cursor.pluginClassLoader
            if (loader != null && loader.getResource(Environment.ENV_PATH) != null) {
                return Environment.load(loader)
            }
            cursor = cursor.parent
        }
        val merged = Properties()
        merged.putAll(Environment.current())
        merged.putAll(Environment.load(ctx.pluginClassLoader))
        return merged
    }

    private fun defaultLibraryDir(): File {
        return File(Environment.fileLibs(currentEnv()))
    }

    private fun resolveRepository(repository: String?): String {
        val env = currentEnv()
        if (repository.isNullOrEmpty()) {
            return Environment.repoCentral(env)
        }
        return env.getProperty("repo-$repository", repository)
    }

    private fun isAllTestsPresent(tests: List<String>, sharedOwner: Boolean): Boolean {
        return tests.isNotEmpty() && tests.all { test(it, sharedOwner) }
    }

    @JvmName("test")
    internal fun test(path: String): Boolean {
        return test(path, false)
    }

    @JvmName("test")
    internal fun test(path: String, sharedOwner: Boolean): Boolean {
        val cls = path.removePrefix("!")
        if (cls.isEmpty()) {
            return false
        }
        val cl = if (sharedOwner) {
            TabooLib::class.java.classLoader
        } else {
            ScopedContext.currentOrNull()?.pluginClassLoader ?: TabooLib::class.java.classLoader
        }
        // 优先用 .class 资源探测，避免仅为判断依赖是否已挂载就触发 Class.forName 级联加载整棵继承树（如 Jedis 40 类）
        val res = cls.replace('.', '/') + ".class"
        if (cl.getResource(res) != null) {
            return true
        }
        // 共享核心层（URLClassLoader）全部类均来自 JAR/JRT 资源，未命中即不存在，无需再触发 Class.forName 与异常堆栈
        if (sharedOwner && cl is URLClassLoader) {
            return false
        }
        return try {
            Class.forName(cls, false, cl)
            true
        } catch (_: ClassNotFoundException) {
            false
        }
    }

    companion object {

        private val DEFAULT_SCOPES = listOf(DependencyScope.RUNTIME, DependencyScope.COMPILE)
        private const val JAR_RELOCATOR_CLASS = "taboolib.loader.relocate.JarRelocator"
        private const val LOADER_CLASS = "taboolib.loader.RuntimeLoader"
        private const val RELOC_HOLDER = "taboolib:runtime-env-relocate"

        private val CLIENTS = ConcurrentHashMap<String, MavenRepository>()
        private val INJECTED = WeakHashMap<ClassLoader, MutableSet<String>>()
        private val ENV_CACHE = Collections.synchronizedMap(WeakHashMap<ClassLoader, Properties>())
        private val CANONICAL_PATHS = ConcurrentHashMap<String, String>()
        private val BASE_CANONICAL_PATHS = ConcurrentHashMap<String, String>()

        private fun fastCanonicalPath(file: File, baseDir: File?): String {
            val abs = file.absolutePath
            CANONICAL_PATHS[abs]?.let { return it }
            if (baseDir != null) {
                val baseNorm = baseDir.toPath().toAbsolutePath().normalize().toString()
                val fileNorm = file.toPath().toAbsolutePath().normalize().toString()
                val prefix = if (baseNorm.endsWith(File.separator)) baseNorm else baseNorm + File.separator
                if (fileNorm.startsWith(prefix)) {
                    val baseCanon = BASE_CANONICAL_PATHS.computeIfAbsent(baseNorm) { baseDir.canonicalPath }
                    val canonPrefix = if (baseCanon.endsWith(File.separator)) baseCanon else baseCanon + File.separator
                    val resolved = canonPrefix + fileNorm.substring(prefix.length)
                    CANONICAL_PATHS.putIfAbsent(abs, resolved)
                    return resolved
                }
            }
            return CANONICAL_PATHS.computeIfAbsent(abs) { file.canonicalPath }
        }

        /** 解析标准 `g:a:v[:cls][@ext]` 与旧版 Aether `g:a:ext[:cls]:v` 两种坐标格式。 */
        @JvmStatic
        fun parseCoordinate(raw: String): Artifact {
            return Artifact.parseCompat(raw)
        }

        @JvmStatic
        @JvmName("client")
        internal fun client(baseDir: File, repo: String): MavenRepository {
            val key = "${baseDir.absolutePath}|$repo"
            return CLIENTS.computeIfAbsent(key) {
                MavenRepository(baseDir, listOf(repo), Environment.downloadReadTimeoutMs())
            }
        }

        @JvmStatic
        @JvmName("inject")
        @Throws(Throwable::class)
        internal fun inject(file: File, relocation: List<JarRelocation>?, external: Boolean): ClassLoader? {
            return inject(file, relocation, external, false)
        }

        @JvmStatic
        @JvmName("inject")
        @Throws(Throwable::class)
        @Suppress("UNUSED_PARAMETER")
        internal fun inject(file: File, relocation: List<JarRelocation>?, external: Boolean, attachToSharedCore: Boolean): ClassLoader? {
            return injectInternal(file, null, relocation, external, attachToSharedCore)
        }

        @Throws(Throwable::class)
        @Suppress("UNUSED_PARAMETER")
        private fun injectInternal(
            file: File,
            baseDir: File?,
            relocation: List<JarRelocation>?,
            external: Boolean,
            attachToSharedCore: Boolean,
        ): ClassLoader? {
            val targetLoader = if (attachToSharedCore && TabooLib::class.java.classLoader is URLClassLoader) {
                TabooLib::class.java.classLoader
            } else {
                val ctx = ScopedContext.currentOrNull() ?: throw MissingPluginContextException("RuntimeEnvDependency.inject")
                ctx.pluginClassLoader
                    ?: throw IllegalStateException("PluginContext '${ctx.pluginId}' has no pluginClassLoader; refusing to inject dependency into CoreLayer.")
            }
            val canonical = fastCanonicalPath(file, baseDir)
            val id = "$canonical:${relocationKey(relocation)}"
            synchronized(INJECTED) {
                if (INJECTED[targetLoader]?.contains(id) == true) {
                    return null
                }
            }
            val finalFile = if (relocation.isNullOrEmpty()) file else relocateJar(file, relocation)
            if (targetLoader !is URLClassLoader) {
                throw IllegalStateException("Cannot dynamically append JAR to non-URLClassLoader: ${targetLoader.javaClass.name}")
            }
            synchronized(INJECTED) {
                val injectedSet = INJECTED.getOrPut(targetLoader) { HashSet() }
                if (id in injectedSet) {
                    return null
                }
                ClassLoaderBridge.addUrl(targetLoader, finalFile.toURI().toURL())
                if (attachToSharedCore) {
                    if (!relocation.isNullOrEmpty()) {
                        for (rel in relocation) {
                            RuntimeLayers.registerCoreRelocatedPrefix(rel.relocatedPattern)
                        }
                    }
                    RuntimeLayers.registerCoreDependencyJar(targetLoader, finalFile)
                }
                injectedSet.add(id)
                return targetLoader
            }
        }

        @JvmStatic
        @JvmName("relocateJar")
        @Throws(IOException::class)
        internal fun relocateJar(file: File, relocation: List<JarRelocation>): File {
            val pairs = relocation.flatMap { listOf(it.pattern, it.relocatedPattern) }
            val digest = readDigestOrCompute(file)
            val hashInput = "${file.name}|$digest|dep-mr1|${pairs.joinToString("|")}"
            val hash = Artifact.sha1(hashInput.toByteArray(StandardCharsets.UTF_8)).substring(0, 12)

            val stem = file.name.substringBeforeLast('.', file.name)
            val target = File(file.parentFile, "$stem-$hash.jar")
            if (target.isFile && target.length() > 0) {
                return target
            }
            val tmp = File(file.parentFile, "${target.name}.${UUID.randomUUID()}.part")
            try {
                invokeRelocate(file, tmp, pairs)
                Artifact.atomicMove(tmp, target)
                return target
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }

        private fun readDigestOrCompute(file: File): String {
            val sidecar = File(file.path + ".sha1")
            if (sidecar.isFile && sidecar.length() in 1..256) {
                val text = runCatching { sidecar.readText(StandardCharsets.UTF_8).trim() }.getOrNull()
                if (!text.isNullOrEmpty()) {
                    return text
                }
            }
            return Artifact.sha1(file)
        }

        @JvmStatic
        @JvmName("clearCacheForTesting")
        internal fun clearCacheForTesting() {
            CLIENTS.clear()
            synchronized(INJECTED) {
                INJECTED.clear()
            }
            ENV_CACHE.clear()
            CANONICAL_PATHS.clear()
        }

        private fun isSharedCoreOwner(clazz: ReflexClass): Boolean {
            val name = clazz.name ?: return false
            return name.startsWith("taboolib.") && TabooLib::class.java.classLoader is URLClassLoader
        }

        @Throws(IOException::class)
        private fun invokeRelocate(rawJar: File, outJar: File, prefixPairs: List<String>) {
            // 1. 优先直接命中当前类路径上的 JarRelocator（共享核含 ASM 9 或测试/IDE 环境）
            val direct = tryLoadClass(
                JAR_RELOCATOR_CLASS,
                RuntimeEnvDependency::class.java.classLoader,
                Thread.currentThread().contextClassLoader,
            )
            if (direct != null) {
                try {
                    invokeStaticRelocate(direct, "relocatePrefixPairs", rawJar, outJar, prefixPairs)
                    return
                } catch (_: LinkageError) {
                }
            }
            // 2. 回退到与当前 CoreLayer 同 series 的 loader 层提供的 ASM 9 按需重定位入口（持有临时租约，防止使用中被关闭）
            val loaderId = RuntimeLayers.loaderIdOf(RuntimeEnvDependency::class.java.classLoader)
            if (loaderId != null) {
                ClassLoaderRegistry.acquireExisting(loaderId, RELOC_HOLDER)?.use { lease ->
                    val loader = tryLoadClass(LOADER_CLASS, lease.loader())
                    if (loader != null) {
                        invokeStaticRelocate(loader, "relocate", rawJar, outJar, prefixPairs)
                        return
                    }
                }
            }
            throw IOException("No ASM 9 relocation engine available ($JAR_RELOCATOR_CLASS or $LOADER_CLASS of loader $loaderId)")
        }

        @Throws(IOException::class)
        private fun invokeStaticRelocate(owner: Class<*>, methodName: String, rawJar: File, outJar: File, prefixPairs: List<String>) {
            try {
                val method = owner.getMethod(methodName, File::class.java, File::class.java, List::class.java)
                method.invoke(null, rawJar, outJar, prefixPairs)
            } catch (ex: InvocationTargetException) {
                when (val cause = ex.cause) {
                    is IOException -> throw cause
                    is RuntimeException -> throw cause
                    else -> throw IOException("Failed to relocate ${rawJar.name}", cause)
                }
            } catch (ex: ReflectiveOperationException) {
                throw IOException("Failed to invoke ${owner.name}#$methodName", ex)
            }
        }

        private fun tryLoadClass(name: String, vararg loaders: ClassLoader?): Class<*>? {
            for (cl in loaders) {
                if (cl == null) continue
                try {
                    return Class.forName(name, true, cl)
                } catch (_: Throwable) {
                }
            }
            return null
        }

        private fun relocationKey(relocation: List<JarRelocation>?): String {
            if (relocation.isNullOrEmpty()) return ""
            return relocation.joinToString(separator = ";", postfix = ";") { "${it.pattern}>${it.relocatedPattern}" }
        }

        private fun parseRelocations(pairs: List<String>): List<JarRelocation> {
            if (pairs.isEmpty()) return emptyList()
            check(pairs.size % 2 == 0) { "invalid relocate format" }
            return buildList(pairs.size / 2) {
                var i = 0
                while (i + 1 < pairs.size) {
                    add(JarRelocation(pairs[i].removePrefix("!"), pairs[i + 1].removePrefix("!")))
                    i += 2
                }
            }
        }

        private fun splitTests(raw: String?): List<String> {
            if (raw.isNullOrBlank()) return emptyList()
            return raw.split(',').mapNotNull { it.trim().takeIf(String::isNotEmpty) }
        }
    }
}
