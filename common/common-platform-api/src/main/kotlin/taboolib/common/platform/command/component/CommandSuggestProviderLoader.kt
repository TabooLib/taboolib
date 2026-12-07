package taboolib.common.platform.command.component

import taboolib.common.TabooLib
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.MissingPluginContextException
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import java.util.ServiceLoader

/**
 * 命令建议提供者加载器
 *
 * 按 [PluginContext] 隔离自定义建议提供者，使用插件自身的 `pluginClassLoader` 加载 SPI 实现；
 * 无上下文调用时仅返回共享核只读默认兜底实例，禁止覆盖全局状态。
 */
object CommandSuggestProviderLoader {

    private val PROVIDER_KEY = ContextKey.of<CommandSuggestProvider>("CommandSuggestProviderLoader.provider")
    private val fallbackProvider: CommandSuggestProvider by lazy {
        loadProvider(CommandSuggestProvider::class.java.classLoader)
    }

    /**
     * 获取当前生效上下文的建议提供者（无上下文时返回只读默认兜底实现）
     */
    fun getProvider(): CommandSuggestProvider {
        return getProvider(currentContextOrNull())
    }

    /**
     * 获取指定插件上下文的建议提供者
     */
    fun getProvider(ctx: PluginContext?): CommandSuggestProvider {
        if (ctx == null) {
            return fallbackProvider
        }
        ctx.get(PROVIDER_KEY)?.let { return it }
        val loaded = loadProvider(ctx.pluginClassLoader)
        return ctx.putIfAbsent(PROVIDER_KEY, loaded) ?: loaded
    }

    /**
     * 为当前生效上下文手动设置建议提供者
     */
    fun setProvider(provider: CommandSuggestProvider) {
        val ctx = currentContextOrNull() ?: throw MissingPluginContextException("CommandSuggestProviderLoader.setProvider")
        setProvider(provider, ctx)
    }

    /**
     * 为指定插件上下文手动设置建议提供者
     */
    fun setProvider(provider: CommandSuggestProvider, ctx: PluginContext) {
        ctx.put(PROVIDER_KEY, provider)
    }

    /**
     * 重新加载当前上下文的建议提供者
     */
    fun reload() {
        currentContextOrNull()?.let { reload(it) }
    }

    /**
     * 重新加载指定上下文的建议提供者
     */
    fun reload(ctx: PluginContext) {
        ctx.put(PROVIDER_KEY, loadProvider(ctx.pluginClassLoader))
    }

    private fun currentContextOrNull(): PluginContext? {
        return ScopedContext.currentOrNull() ?: TabooLib.activeContextOrNull()
    }

    private fun loadProvider(classLoader: ClassLoader?): CommandSuggestProvider {
        val targetLoader = classLoader ?: CommandSuggestProvider::class.java.classLoader
        return try {
            val loader = ServiceLoader.load(CommandSuggestProvider::class.java, targetLoader)
            // 获取第一个自定义实现，如果没有则使用默认实现
            loader.firstOrNull() ?: createDefaultProvider()
        } catch (_: Throwable) {
            // 如果加载失败，使用默认实现
            createDefaultProvider()
        }
    }

    private fun createDefaultProvider(): CommandSuggestProvider {
        return DefaultCommandSuggestProvider()
    }
}
