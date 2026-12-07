package taboolib.module.lang

import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.io.getRunningResourcesInJar
import taboolib.common.platform.Awake
import taboolib.common.platform.ProxyPlayer
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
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

    private fun currentState(): State = stateFor(TabooLib.activeContext())

    /** 语言文件路径 */
    var path: String
        get() = currentState().path
        set(value) { currentState().path = value }

    /**
     * 语言文件释放路径
     */
    var releasePath: String
        get() = currentState().releasePath
        set(value) { currentState().releasePath = value }

    /** 默认语言文件 */
    var default: String
        get() = currentState().default
        set(value) { currentState().default = value }

    /** 文本转换 */
    val textTransfer: ArrayList<TextTransfer>
        get() = currentState().textTransfer

    /** 语言文件缓存 */
    val languageFile: ConcurrentHashMap<String, LanguageFile>
        get() = currentState().languageFile

    /** 语言文件代码 */
    val languageCode: HashSet<String>
        get() = currentState().languageCode

    /** 语言文件代码转换 */
    val languageCodeTransfer: HashMap<String, String>
        get() = currentState().languageCodeTransfer

    /** 语言文件类型 */
    @Suppress("SpellCheckingInspection")
    val languageType: HashMap<String, Class<out Type>>
        get() = currentState().languageType

    /** 是否在语言文件中启用 SimpleComponent 格式化 */
    var enableSimpleComponent: Boolean
        get() = currentState().enableSimpleComponent
        set(value) { currentState().enableSimpleComponent = value }

    /**
     * 是否启用文件监听
     * 于 2024/11/20 起，不再默认启用
     */
    var enableFileWatcher: Boolean
        get() = currentState().enableFileWatcher
        set(value) { currentState().enableFileWatcher = value }

    /**
     * 重设根目录
     * 传入 "i18n" 会将语言文件写入 "i18n/{0}/{1}" 目录
     */
    fun setRoot(path: String) {
        releasePath = "$path/{0}/{1}"
    }

    /** 添加新的语言文件 */
    fun addLanguage(vararg code: String) {
        val ctx = TabooLib.activeContext()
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
    fun getLocale(player: ProxyPlayer): String {
        val transfer = currentState().languageCodeTransfer
        return PlayerSelectLocaleEvent(player, transfer[player.locale.lowercase()] ?: player.locale).run {
            call()
            locale
        }
    }

    /** 获取控制台语言 */
    fun getLocale(): String {
        val transfer = currentState().languageCodeTransfer
        val code = Locale.getDefault().toLanguageTag().replace("-", "_").lowercase()
        return SystemSelectLocaleEvent(transfer[code] ?: code).run {
            call()
            locale
        }
    }

    @Awake(LifeCycle.INIT)
    fun reload() {
        reload(TabooLib.activeContext())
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
