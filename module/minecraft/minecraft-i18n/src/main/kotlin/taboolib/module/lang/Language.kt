package taboolib.module.lang

import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.io.getRunningResourcesInJar
import taboolib.common.platform.Awake
import taboolib.common.platform.ProxyPlayer
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.module.configuration.Configuration
import taboolib.module.lang.event.PlayerSelectLocaleEvent
import taboolib.module.lang.event.SystemSelectLocaleEvent
import taboolib.module.lang.gameside.TypeActionBar
import taboolib.module.lang.gameside.TypeCommand
import taboolib.module.lang.gameside.TypeSound
import taboolib.module.lang.gameside.TypeTitle
import java.util.*
import java.util.concurrent.ConcurrentHashMap

/**
 * TabooLib
 * taboolib.module.lang.Language
 *
 * 共享运行时按 {@link PluginContext} 隔离每个插件的语言配置、文件缓存与文本转换器。
 *
 * @author sky
 * @since 2021/6/18 10:43 下午
 */
@Awake
object Language {

    class State {
        internal val reloadLock = Any()
        @Volatile
        var isFirstLoaded = false
        var path = "lang"
        var releasePath = "plugins/{0}/lang/{1}"
        var default = "zh_CN"
        val textTransfer = ArrayList<TextTransfer>()
        val languageFile = ConcurrentHashMap<String, LanguageFile>()
        val languageCode = HashSet<String>()
        val languageCodeTransfer = hashMapOf(
            "zh_hans_cn" to "zh_CN",
            "zh_hant_cn" to "zh_TW",
            "en_ca" to "en_US",
            "en_au" to "en_US",
            "en_gb" to "en_US",
            "en_nz" to "en_US"
        )
        @Suppress("SpellCheckingInspection")
        val languageType = hashMapOf<String, Class<out Type>>(
            "text" to TypeText::class.java,
            "raw" to TypeJson::class.java,
            "json" to TypeJson::class.java,
            "title" to TypeTitle::class.java,
            "sound" to TypeSound::class.java,
            "command" to TypeCommand::class.java,
            "actionbar" to TypeActionBar::class.java,
            "action_bar" to TypeActionBar::class.java,
            "simpletext" to TypeSimpleText::class.java,
            "simple_text" to TypeSimpleText::class.java,
        )
        var enableSimpleComponent = false
        var enableFileWatcher = false
    }

    private val STATE_KEY = ContextKey.of<State>("Language.state")

    @JvmStatic
    fun stateFor(ctx: PluginContext): State {
        return ctx.getOrPut(STATE_KEY) { State() }
    }

    /** 语言文件路径 */
    inline var path: String
        get() = stateFor(TabooLib.callerContext()).path
        set(value) { stateFor(TabooLib.callerContext()).path = value }

    /**
     * 语言文件释放路径
     */
    inline var releasePath: String
        get() = stateFor(TabooLib.callerContext()).releasePath
        set(value) { stateFor(TabooLib.callerContext()).releasePath = value }

    /** 默认语言文件 */
    inline var default: String
        get() = stateFor(TabooLib.callerContext()).default
        set(value) { stateFor(TabooLib.callerContext()).default = value }

    /** 文本转换 */
    inline val textTransfer: ArrayList<TextTransfer>
        get() = stateFor(TabooLib.callerContext()).textTransfer

    /** 语言文件缓存 */
    inline val languageFile: ConcurrentHashMap<String, LanguageFile>
        get() = stateFor(TabooLib.callerContext()).languageFile

    /** 语言文件代码 */
    inline val languageCode: HashSet<String>
        get() = stateFor(TabooLib.callerContext()).languageCode

    /** 语言文件代码转换 */
    inline val languageCodeTransfer: HashMap<String, String>
        get() = stateFor(TabooLib.callerContext()).languageCodeTransfer

    /** 语言文件类型 */
    @Suppress("SpellCheckingInspection")
    inline val languageType: HashMap<String, Class<out Type>>
        get() = stateFor(TabooLib.callerContext()).languageType

    /** 是否在语言文件中启用 SimpleComponent 格式化 */
    inline var enableSimpleComponent: Boolean
        get() = stateFor(TabooLib.callerContext()).enableSimpleComponent
        set(value) { stateFor(TabooLib.callerContext()).enableSimpleComponent = value }

    /**
     * 是否启用文件监听
     * 于 2024/11/20 起，不再默认启用
     */
    inline var enableFileWatcher: Boolean
        get() = stateFor(TabooLib.callerContext()).enableFileWatcher
        set(value) { stateFor(TabooLib.callerContext()).enableFileWatcher = value }

    /**
     * 重设根目录
     * 传入 "i18n" 会将语言文件写入 "i18n/{0}/{1}" 目录
     */
    @Suppress("NOTHING_TO_INLINE")
    inline fun setRoot(path: String) {
        setRoot(path, TabooLib.callerContext())
    }

    fun setRoot(path: String, ctx: PluginContext) {
        stateFor(ctx).releasePath = "$path/{0}/{1}"
    }

    /** 添加新的语言文件 */
    @Suppress("NOTHING_TO_INLINE")
    inline fun addLanguage(vararg code: String) {
        addLanguage(*code, ctx = TabooLib.callerContext())
    }

    fun addLanguage(vararg code: String, ctx: PluginContext) {
        val state = stateFor(ctx)
        val shouldReload = synchronized(state.reloadLock) {
            state.languageCode += code
            state.isFirstLoaded
        }
        // 如果已经完成了首次加载，则立刻重载语言文件
        if (shouldReload) {
            reload(ctx)
        }
    }

    /** 获取玩家语言 */
    @Suppress("NOTHING_TO_INLINE")
    inline fun getLocale(player: ProxyPlayer): String {
        return getLocale(player, TabooLib.callerContext())
    }

    fun getLocale(player: ProxyPlayer, ctx: PluginContext): String {
        val transfer = stateFor(ctx).languageCodeTransfer
        val prev = ScopedContext.push(ctx)
        return try {
            PlayerSelectLocaleEvent(player, transfer[player.locale.lowercase()] ?: player.locale).run {
                call()
                locale
            }
        } finally {
            ScopedContext.pop(prev)
        }
    }

    /** 获取控制台语言 */
    @Suppress("NOTHING_TO_INLINE")
    inline fun getLocale(): String {
        return getLocale(TabooLib.callerContext())
    }

    fun getLocale(ctx: PluginContext): String {
        val transfer = stateFor(ctx).languageCodeTransfer
        val code = Locale.getDefault().toLanguageTag().replace("-", "_").lowercase()
        val prev = ScopedContext.push(ctx)
        return try {
            SystemSelectLocaleEvent(transfer[code] ?: code).run {
                call()
                locale
            }
        } finally {
            ScopedContext.pop(prev)
        }
    }

    @Awake(LifeCycle.INIT)
    private fun onInit() {
        reload(TabooLib.activeContext())
    }

    @Suppress("NOTHING_TO_INLINE")
    inline fun reload() {
        reload(TabooLib.callerContext())
    }

    fun reload(ctx: PluginContext) {
        if (ctx.isClosed) {
            return
        }
        val state = stateFor(ctx)
        synchronized(state.reloadLock) {
            if (ctx.isClosed) {
                return
            }
            if (!state.isFirstLoaded) {
                // 加载语言文件类型
                getRunningResourcesInJar(ctx).keys
                    .filter { it.startsWith("${state.path}/") }
                    .filter { Configuration.getTypeFromExtensionOrNull(it.substringAfterLast('.')) != null }
                    .forEach {
                        state.languageCode += it.substringAfterLast('/').substringBeforeLast('.')
                    }
                // 加载颜色字符模块
                if (ColorTransfer.isSupported && !state.textTransfer.contains(ColorTransfer)) {
                    state.textTransfer += ColorTransfer
                }
            }
            // 加载语言文件
            state.isFirstLoaded = true
            val loaded = ResourceReader(Language::class.java, ctx = ctx).files
            state.languageFile.putAll(loaded)
            state.languageFile.keys.retainAll(loaded.keys)
        }
    }
}
