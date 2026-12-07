package taboolib.module.nms

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.commons.ClassRemapper
import taboolib.common.BinaryCache
import taboolib.common.BinaryCache.getCacheFile
import taboolib.common.TabooLib
import taboolib.common.runtime.PluginContext
import taboolib.common.io.digest
import taboolib.common.io.newFile
import taboolib.common.io.taboolibPath
import taboolib.common.platform.function.debug
import taboolib.common.util.execution
import taboolib.common.util.t
import taboolib.module.nms.remap.RemapTranslation
import taboolib.module.nms.remap.RemapTranslationLegacy
import taboolib.module.nms.remap.RemapTranslationTabooLib
import taboolib.module.nms.remap.RemapTranslationUnobfuscated

/**
 * TabooLib 所使用的 "org.objectweb.asm" 是经过重定向后的，通常表现为 "org.objectweb.asm9"。
 *
 * 简单来说：
 * 1. 插件本体会被 Paper 自动转译
 * 2. TabooLib 作为外置依赖，无法通过 Paper 的自动转译
 *
 * 因此需要使用 Paper 的内部工具 ReflectionRemapper 来转译 TabooLib 本体（NMSProxy Impl）
 * 但是这是逻辑冲突的，TabooLib 需要对 ASM 重定向以保证兼容性，而 ReflectionRemapper 只能接受原生的 ASM 类
 *
 * 可能最终只能使用一种丑陋的解决办法：
 * 在 "common" 模块中对 ASM 进行检测和版本判定，若存在 "Opcodes.ASM9" 则不再加载和重定向 ASM 库。
 *
 * NOTICE 2024/7/21 04:05
 * 经测试，ReflectionRemapper 无效，原因不详。
 *
 * @author sky
 * @since 2021/6/18 1:49 上午
 */
class AsmClassTranslation @JvmOverloads constructor(
    val source: String,
    private val targetClassLoader: ClassLoader? = null,
    private val original: Boolean = false,
) {

    @JvmOverloads
    fun createNewClass(defineLoader: ClassLoader? = null): Class<*> = createNewClass(defineLoader, TabooLib.activeContextOrNull())

    @Synchronized
    internal fun createNewClass(defineLoader: ClassLoader?, activeCtx: PluginContext?): Class<*> {
        val resourcePath = source.replace('.', '/') + ".class"
        val activeLoader = activeCtx?.pluginClassLoader
        var loadedFromPlugin = false
        var inputStream = targetClassLoader?.getResourceAsStream(resourcePath)?.also { loadedFromPlugin = true }
        if (inputStream == null && activeLoader != null && activeLoader !== targetClassLoader) {
            inputStream = activeLoader.getResourceAsStream(resourcePath)?.also { loadedFromPlugin = true }
        }
        if (inputStream == null) {
            inputStream = AsmClassTranslation::class.java.classLoader.getResourceAsStream(resourcePath)
        }
        if (inputStream == null) {
            inputStream = TabooLib::class.java.classLoader.getResourceAsStream(resourcePath)
        }
        if (inputStream == null) {
            error(
                """
                    没有找到将被转译的类 $source
                    No class found to be translated $source
                """.t()
            )
        }
        val bytes = inputStream.use { it.readBytes() }
        val srcVersion = bytes.digest()
        // 轻插件 JAR 不经过 Paper 插件重映射器，必须按原始字节码走完整转译
        val useOriginal = original || source.startsWith(taboolibPath) || (activeCtx?.isChild == true && loadedFromPlugin)
        val effectiveDefineLoader: ClassLoader? = when {
            defineLoader != null -> defineLoader
            loadedFromPlugin && activeCtx != null && !source.startsWith(taboolibPath) -> AsmClassLoader.forContext(activeCtx)
            else -> null
        }
        fun define(bytecode: ByteArray): Class<*> {
            return if (effectiveDefineLoader is AsmClassLoader.Scoped) {
                effectiveDefineLoader.createNewClass(source, bytecode)
            } else {
                AsmClassLoader.createNewClass(source, bytecode)
            }
        }
        // 将源代码版本与环境信息组合，生成复合缓存键
        val targetEnvironmentInfo = getTargetEnvironmentInfo(useOriginal)
        val combinedVersion = (srcVersion + targetEnvironmentInfo).digest()
        // 若存在缓存则直接读取
        val (cacheClass, cost) = execution { BinaryCache.read("remap/$source", combinedVersion) { define(it) } }
        if (cacheClass != null) {
            debug("[AsmClassTranslation] 从缓存中加载 $source，用时 $cost 毫秒。")
            return cacheClass
        }
        // 转译
        val (newClass, cost2) = execution {
            val newBytes = translate(bytes, useOriginal)
            // 缓存
            BinaryCache.save("remap/$source", combinedVersion) { newBytes }
            // 保存字节码用于调试
            newFile(getCacheFile().resolve("binary/remap/${source}.class")).writeBytes(newBytes)
            define(newBytes)
        }
        debug("[AsmClassTranslation] 转译 $source，用时 $cost2 毫秒。")
        return newClass
    }

    /** 转译字节码；original 表示字节码尚未经过 Paper 的插件重映射。 */
    fun translate(bytes: ByteArray, original: Boolean = false): ByteArray {
        val classReader = ClassReader(bytes)
        val classWriter = ClassWriter(ClassWriter.COMPUTE_MAXS)
        // 若当前运行环境为非混淆服务端，则不应该进行除 dynamic、requires 外的任何转译操作
        val remapper = if (MinecraftVersion.isUnobfuscated) {
            RemapTranslationUnobfuscated()
        } else if (MinecraftVersion.isUniversalCraftBukkit) {
            // 若当前运行环境为 Paper 时使用新版转换器
            // 若转译对象为 TabooLib 类，需要特殊处理
            if (original || source.startsWith(taboolibPath)) RemapTranslationTabooLib() else RemapTranslation()
        }
        // 使用旧版本转译器
        else {
            RemapTranslationLegacy(
                sourceName = classReader.className.replace('/', '.'),
                sourceParents = listOf(classReader.superName, *classReader.interfaces),
            )
        }
        classReader.accept(ClassRemapper(classWriter, remapper), 0)
        var newBytes = classWriter.toByteArray()
        // 应用 require 转换（检测并替换 require 调用）
        newBytes = remapper.applyRequireTransform(newBytes)
        // 应用 dynamic 转换（检测并替换 dynamic() 调用为直接 JVM 指令）
        newBytes = remapper.applyDynamicTransform(newBytes)
        // 应用额外 transformer（incision 等模块在此织入）
        newBytes = remapper.applyExtraTransforms(source, newBytes)
        return newBytes
    }

    /**
     * 获取目标运行环境信息，用于区分不同的服务端环境
     * 当环境发生变化时（如从 Spigot 切换到 Arclight），将强制重新转译
     */
    private fun getTargetEnvironmentInfo(useOriginal: Boolean = false): String {
        val cached = if (useOriginal) cachedEnvInfoOrig else cachedEnvInfoNorm
        if (cached != null) return cached
        val mcRunningVersion = MinecraftVersion.runningVersion
        val mcNmsVersion = MinecraftVersion.minecraftVersion
        val isUniversal = MinecraftVersion.isUniversal
        val isUniversalCB = MinecraftVersion.isUniversalCraftBukkit
        val isMojangMapping = MinecraftVersion.isMojangMapping
        val isUnobfuscated = MinecraftVersion.isUnobfuscated
        // remap 转换策略变化时递增缓存 ID，避免复用旧策略生成的字节码。
        val remapTranslationCacheId = REMAP_TRANSLATION_CACHE_ID
        val computed = "mcRunning:$mcRunningVersion-nms:$mcNmsVersion-universal:$isUniversal-universalCB:$isUniversalCB-mojangMapping:$isMojangMapping-unobfuscated:$isUnobfuscated-orig:$useOriginal-remapTranslation:$remapTranslationCacheId"
        if (useOriginal) cachedEnvInfoOrig = computed else cachedEnvInfoNorm = computed
        return computed
    }

    companion object {

        @Volatile
        private var cachedEnvInfoOrig: String? = null

        @Volatile
        private var cachedEnvInfoNorm: String? = null

        /**
         * NMS remap 转换策略缓存 ID。
         */
        const val REMAP_TRANSLATION_CACHE_ID = "20260922-unobfuscated-runtime-verify"
    }
}
