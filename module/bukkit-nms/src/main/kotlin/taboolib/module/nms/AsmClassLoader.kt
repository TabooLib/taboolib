package taboolib.module.nms

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import taboolib.common.TabooLib
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import java.net.URLClassLoader

object AsmClassLoader : AbstractAsmClassLoader(TabooLib::class.java.classLoader) {

    private val SCOPED_LOADER_KEY = ContextKey.of<Scoped>("AsmClassLoader.scoped")

    init {
        registerAsParallelCapable()
    }

    private fun normalizeInternalName(raw: String): String? {
        if (raw.isEmpty()) return null
        if (raw[0] != '[') return raw
        var idx = 0
        while (idx < raw.length && raw[idx] == '[') idx++
        return if (idx < raw.length && raw[idx] == 'L' && raw.endsWith(';')) {
            raw.substring(idx + 1, raw.length - 1)
        } else {
            null
        }
    }

    private fun collectReferencedInternalNames(arr: ByteArray): Set<String> {
        val reader = runCatching { ClassReader(arr) }.getOrNull() ?: return emptySet()
        val selfName = reader.className
        val refs = LinkedHashSet<String>()
        fun add(raw: String?) {
            val name = raw?.let(::normalizeInternalName) ?: return
            if (name != selfName && name != "java/lang/Object") {
                refs += name
            }
        }
        add(reader.superName)
        reader.interfaces.forEach(::add)
        val buf = CharArray(reader.maxStringLength)
        for (i in 1 until reader.itemCount) {
            val offset = reader.getItem(i)
            // CONSTANT_Class_info (tag = 7) 内部 offset 处为 2 字节 name_index（指向 CONSTANT_Utf8），直接用 readUTF8 读取
            if (offset > 0 && reader.readByte(offset - 1) == 7) {
                add(reader.readUTF8(offset, buf))
            }
        }
        fun addType(type: Type) {
            when (type.sort) {
                Type.OBJECT -> add(type.internalName)
                Type.ARRAY -> addType(type.elementType)
            }
        }
        reader.accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitField(access: Int, name: String, descriptor: String, signature: String?, value: Any?): Nothing? {
                addType(Type.getType(descriptor))
                return null
            }

            override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?): Nothing? {
                Type.getArgumentTypes(descriptor).forEach(::addType)
                addType(Type.getReturnType(descriptor))
                return null
            }
        }, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        return refs
    }

    private fun findOwners(internalName: String, contexts: List<PluginContext>, coreLoader: ClassLoader?): List<PluginContext> {
        val resource = "$internalName.class"
        if (coreLoader != null && coreLoader.getResource(resource) != null) {
            return emptyList()
        }
        val binaryName = internalName.replace('/', '.')
        return contexts.filter { ctx ->
            val scoped = ctx.get(SCOPED_LOADER_KEY)
            if (scoped != null && scoped.findLoaded(binaryName) != null) {
                true
            } else {
                val cl = ctx.pluginClassLoader ?: return@filter false
                if (cl is URLClassLoader) cl.findResource(resource) != null else cl.getResource(resource) != null
            }
        }
    }

    private fun canResolveAll(ctx: PluginContext, internalNames: Set<String>): Boolean {
        val cl = ctx.pluginClassLoader ?: return false
        val scoped = ctx.get(SCOPED_LOADER_KEY)
        for (name in internalNames) {
            val binaryName = name.replace('/', '.')
            if (scoped != null && scoped.findLoaded(binaryName) != null) continue
            try {
                Class.forName(binaryName, false, cl)
            } catch (_: ClassNotFoundException) {
                return false
            } catch (_: LinkageError) {
                return false
            }
        }
        return true
    }

    /**
     * 解析动态类归属的插件上下文：
     * 1. 扫描字节码常量池中所有非共享核类引用，汇总其唯一归属插件集合（以 `coreLoader.getResource` 为单一事实源，无硬编码包前缀）；
     * 2. 仅引用单一插件私有类时直接归属该插件（跨插件调用工厂或无 ScopedContext 均准确落到目标插件）；
     * 3. 同时引用多个插件私有类时（如插件 B 实现插件 A 接口并在方法体中使用 B 的类），优先归属当前活跃上下文，其次取唯一能解析全部引用的插件；
     * 4. 未命中任何插件独占类（纯 JDK/服务端/共享核类或共用的 shade 库）时回退当前线程 [ScopedContext]。
     */
    private fun resolveOwnerContext(arr: ByteArray): PluginContext? {
        val activeCtx = TabooLib.activeContextOrNull()?.takeUnless { it.isClosed }
        val contexts = TabooLib.activeContexts()
        if (contexts.isEmpty()) return activeCtx
        val owners = LinkedHashSet<PluginContext>()
        val sharedOwners = LinkedHashSet<PluginContext>()
        val pluginRefs = LinkedHashSet<String>()
        for (ref in collectReferencedInternalNames(arr)) {
            val matches = findOwners(ref, contexts, AsmClassLoader::class.java.classLoader)
            if (matches.isEmpty()) continue
            pluginRefs += ref
            if (matches.size == 1) owners += matches.first() else sharedOwners += matches
        }
        if (pluginRefs.isEmpty()) return activeCtx
        if (owners.size == 1 && sharedOwners.isEmpty()) return owners.first()
        val candidates = owners.ifEmpty { sharedOwners }
        if (activeCtx in candidates && activeCtx != null && canResolveAll(activeCtx, pluginRefs)) return activeCtx
        return candidates.singleOrNull { canResolveAll(it, pluginRefs) }
            ?: error("Cannot determine ASM class owner for $pluginRefs; use AsmClassLoader.forContext(ctx).createNewClass(...)")
    }

    @JvmStatic
    fun createNewClass(name: String, arr: ByteArray): Class<*> {
        val binaryName = name.replace('/', '.')
        // 非共享核自身的动态类（如插件生成的代理类）路由到归属插件的隔离 Scoped 加载器，
        // 既确保可见插件父类/接口，又保证插件卸载或热重载时可随上下文完整 GC。
        if (!binaryName.startsWith("taboolib.")) {
            val ownerCtx = resolveOwnerContext(arr)
            if (ownerCtx != null) {
                return forContext(ownerCtx).createNewClass(binaryName, arr)
            }
        }
        return defineBinaryClass(binaryName, arr, AsmClassLoader::class.java.protectionDomain)
    }

    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        return try {
            super.loadClass(name, resolve)
        } catch (ex: ClassNotFoundException) {
            TabooLib.activeContextOrNull()?.takeUnless { it.isClosed }?.get(SCOPED_LOADER_KEY)?.findLoaded(name)?.let { c ->
                if (resolve) resolveClass(c)
                return c
            }
            var match: Class<*>? = null
            for (ctx in TabooLib.activeContexts()) {
                val found = ctx.get(SCOPED_LOADER_KEY)?.findLoaded(name) ?: continue
                if (match != null && match !== found) {
                    throw ClassNotFoundException("Multiple plugins define $name; use AsmClassLoader.forContext(ctx).loadClass(name)")
                }
                match = found
            }
            val found = match ?: throw ex
            if (resolve) resolveClass(found)
            found
        }
    }

    /**
     * 获取绑定到指定插件 [PluginContext] 的隔离 ASM 转译类加载器：
     * - 父加载器直接指向该插件/轻插件自身的 [PluginContext.pluginClassLoader]，天然可见插件接口、依赖与共享核；
     * - 生命周期完全跟随 [PluginContext]，卸载或热重载时随上下文一起 GC，杜绝 `LinkageError` 与内存泄漏。
     */
    @JvmStatic
    fun forContext(ctx: PluginContext): Scoped {
        return ctx.getOrPut(SCOPED_LOADER_KEY) {
            val parentLoader = ctx.pluginClassLoader ?: TabooLib::class.java.classLoader
            Scoped(parentLoader)
        }
    }

    class Scoped(parent: ClassLoader) : AbstractAsmClassLoader(parent) {

        fun createNewClass(name: String, arr: ByteArray): Class<*> {
            val binaryName = name.replace('/', '.')
            val domain = parent?.javaClass?.protectionDomain ?: AsmClassLoader::class.java.protectionDomain
            return defineBinaryClass(binaryName, arr, domain)
        }

        companion object {
            init {
                registerAsParallelCapable()
            }
        }
    }
}
