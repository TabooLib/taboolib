package taboolib.platform.lang

import org.bukkit.Bukkit
import org.bukkit.boss.BarColor
import org.bukkit.boss.BarStyle
import org.bukkit.boss.BossBar
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.platform.*
import taboolib.common.platform.function.submit
import taboolib.common.platform.function.warning
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.runtime.ContextKey
import taboolib.common.util.replaceWithOrder
import taboolib.common.util.t
import taboolib.common5.cdouble
import taboolib.common5.clong
import taboolib.module.lang.Language
import taboolib.module.lang.Type
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * TabooLib
 * taboolib.module.lang.TypeBossBar
 *
 * @author sky
 * @since 2021/6/20 10:55 下午
 */
class TypeBossBar : Type {

    var text: String? = null
    var color = BarColor.WHITE
    var style = BarStyle.SOLID
    var step = 0.01
    var period = 2L
    var method = "INCREASE"

    override fun init(source: Map<String, Any>) {
        text = source["text"]?.toString()
        color = BarColor.values().find { it.name == source["color"].toString().uppercase() } ?: BarColor.WHITE
        style = BarStyle.values().find { it.name == source["style"].toString().uppercase() } ?: BarStyle.SOLID
        step = source["step"]?.cdouble ?: 0.01
        period = source["period"]?.clong ?: 2L
        method = source["method"]?.toString()?.uppercase() ?: "INCREASE"
        // 合法性检查
        if (text == null) {
            warning(
                """
                    缺少 BossBar 文本。
                    Missing BossBar text.
                """.t()
            )
        }
        if (method != "INCREASE" && method != "DECREASE") {
            warning(
                """
                    未知的方法 $method，使用 INCREASE 或 DECREASE。
                    Unknown method $method, use INCREASE or DECREASE.
                """.t()
            )
        }
    }

    override fun send(sender: ProxyCommandSender, vararg args: Any) {
        if (text == null) {
            return
        }
        if (sender is ProxyPlayer) {
            val bossBar = Bukkit.createBossBar(text!!.translate(sender, *args).replaceWithOrder(*args), color, style)
            bossBar.progress = if (method == "INCREASE") 0.0 else 1.0
            bossBar.addPlayer(sender.cast())
            val ctx = TabooLib.activeContextOrNull()
            val activeBars = if (ctx != null && !ctx.isClosed) {
                ctx.getOrPut(ACTIVE_BARS_KEY) { ConcurrentHashMap.newKeySet() }.also { set ->
                    if (ctx.putIfAbsent(CLOSEABLE_KEY, java.lang.Boolean.TRUE) == null) {
                        ctx.registerCloseableOnce(CLOSEABLE_KEY, AutoCloseable {
                            set.forEach { bar -> runCatching { bar.removeAll() } }
                            set.clear()
                        })
                    }
                    set.add(bossBar)
                }
            } else {
                null
            }
            val runner: PlatformExecutor.PlatformTask.() -> Unit = {
                val progress = bossBar.progress + if (method == "INCREASE") step else -step
                if (progress in 0.0..1.0 && (ctx == null || !ctx.isClosed)) {
                    bossBar.progress = progress
                } else {
                    bossBar.removeAll()
                    activeBars?.remove(bossBar)
                    cancel()
                }
            }
            if (ctx != null) {
                submit(period = period, executor = runner, ctx = ctx)
            } else {
                submit(period = period, executor = runner)
            }
        } else {
            sender.sendMessage(toString())
        }
    }

    override fun toString(): String {
        return "TypeBossBar(text=$text, color=$color, style=$style, step=$step, period=$period, method='$method')"
    }

    companion object {

        private val ACTIVE_BARS_KEY = ContextKey.of<MutableSet<BossBar>>("TypeBossBar.activeBars")
        private val CLOSEABLE_KEY = ContextKey.of<Boolean>("TypeBossBar.closeable")
    }
}

@PlatformSide(Platform.BUKKIT)
internal object TypeBossBarLoader {

    private val initialized = AtomicBoolean(false)

    @Awake(LifeCycle.CONST)
    fun init() {
        if (!initialized.compareAndSet(false, true)) {
            return
        }
        try {
            Language.languageType["boss"] = TypeBossBar::class.java
            Language.languageType["bossbar"] = TypeBossBar::class.java
        } catch (_: Throwable) {
        }
    }
}