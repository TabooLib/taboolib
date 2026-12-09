package taboolib.module.chat

import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer
import net.md_5.bungee.chat.ComponentSerializer
import taboolib.common.TabooLib
import taboolib.common.env.RuntimeDependencies
import taboolib.common.env.RuntimeDependency
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.module.chat.impl.AdventureComponent
import taboolib.module.chat.impl.DefaultComponent
import taboolib.module.chat.impl.DefaultSimpleComponent
import taboolib.module.chat.impl.ErrorSimpleComponent

/**
 * TabooLib
 * taboolib.module.chat.Components
 *
 * @author 坏黑
 * @since 2023/2/9 20:16
 */
@RuntimeDependencies(
    RuntimeDependency(
        value = "!net.md-5:bungeecord-chat:1.21-R0.4",
        test = "!net.md_5.bungee.api.chat.TextComponent",
        // relocate = ["!net.md_5.bungee", "!net.md_5.bungee117"],
        // repository = "https://repo2s.ptms.ink/repository/releases"
    )
)
object Components {

    private val USE_ADVENTURE_KEY = ContextKey.of<Boolean>("Components.useAdventure")

    /** 使用adventure作为底层（按 PluginContext 隔离，脱栈读默认 false） */
    inline var useAdventure: Boolean
        get() = isUseAdventure(TabooLib.callerContextOrNull())
        set(value) {
            setUseAdventure(value, TabooLib.callerContext())
        }

    fun isUseAdventure(ctx: PluginContext?): Boolean {
        return ctx?.get(USE_ADVENTURE_KEY) ?: false
    }

    fun setUseAdventure(value: Boolean, ctx: PluginContext) {
        ctx.put(USE_ADVENTURE_KEY, value)
    }

    /** 创建空白块 */
    @Suppress("NOTHING_TO_INLINE")
    inline fun empty(): ComponentText = empty(TabooLib.callerContextOrNull())

    fun empty(ctx: PluginContext?): ComponentText {
        return if (isUseAdventure(ctx)) {
            AdventureComponent()
        } else {
            DefaultComponent()
        }
    }

    /** 创建文本块 */
    @Suppress("NOTHING_TO_INLINE")
    inline fun text(text: String, color: Boolean = true): ComponentText = empty(TabooLib.callerContextOrNull()).append(text, color)

    /** 创建分数文本块 */
    @Suppress("NOTHING_TO_INLINE")
    inline fun score(name: String, objective: String): ComponentText = empty(TabooLib.callerContextOrNull()).appendScore(name, objective)

    /** 创建按键文本块 */
    @Suppress("NOTHING_TO_INLINE")
    inline fun keybind(key: String): ComponentText = empty(TabooLib.callerContextOrNull()).appendKeybind(key)

    /** 创建选择器文本块 */
    @Suppress("NOTHING_TO_INLINE")
    inline fun selector(selector: String): ComponentText = empty(TabooLib.callerContextOrNull()).appendSelector(selector)

    /** 创建翻译文本块 */
    @Suppress("NOTHING_TO_INLINE")
    inline fun translation(text: String, vararg obj: Any): ComponentText = empty(TabooLib.callerContextOrNull()).appendTranslation(text, *obj)

    /** 创建翻译文本块 */
    @Suppress("NOTHING_TO_INLINE")
    inline fun translation(text: String, obj: List<Any>): ComponentText = empty(TabooLib.callerContextOrNull()).appendTranslation(text, obj)

    /** 从原始信息中读取 */
    @Suppress("NOTHING_TO_INLINE")
    inline fun parseRaw(text: String): ComponentText = parseRaw(text, TabooLib.callerContextOrNull())

    fun parseRaw(text: String, ctx: PluginContext?): ComponentText {
        return if (isUseAdventure(ctx)) {
            AdventureComponent(GsonComponentSerializer.gson().deserialize(text))
        } else {
            DefaultComponent(ComponentSerializer.parse(text).toList())
        }
    }

    /**
     * 解析一种文本格式：
     * 文本1[特殊文本2](属性=属性值)文本3
     * 例如：
     * 这是一条[红色的[\[可点击\]](command=sb;hover=我是脑瘫)的]测试信息。
     */
    fun parseSimple(text: String): SimpleComponent {
        return try {
            DefaultSimpleComponent(text)
        } catch (ex: Throwable) {
            ErrorSimpleComponent(ex)
        }
    }

    /** 解析 TabooLib SimpleComponent 并转换为 Raw */
    fun parseSimpleToRaw(text: String, transfer: TextTransfer.() -> Unit = {}) = parseSimple(text).buildToRaw(transfer)

    /** 解析 TabooLib SimpleComponent 并转换为 Raw */
    fun parseSimpleToRaw(text: List<String>, transfer: TextTransfer.() -> Unit = {}) = text.map { parseSimple(it).buildToRaw(transfer) }

    /** 解析 TabooLib SimpleComponent 并转换为 RawMessage */
    fun parseSimpleToLegacyRaw(text: String, transfer: TextTransfer.() -> Unit = {}) = parseSimple(text).buildColored(transfer).toLegacyRawMessage()

    /** 解析 TabooLib SimpleComponent 并转换为 RawMessage */
    fun parseSimpleToLegacyRaw(text: List<String>, transfer: TextTransfer.() -> Unit = {}) = text.map { parseSimple(it).buildColored(transfer).toLegacyRawMessage() }
}