package taboolib.module.kether.action.transform

import taboolib.module.kether.*
import java.util.regex.Matcher
import java.util.regex.Pattern

/**
 * TabooLib
 * taboolib.module.kether.action.transform.ActionMatcher
 *
 * @author 坏黑
 * @since 2022/9/3 17:22
 */
internal object ActionMatcher {

    @KetherParser(["match"])
    fun actionMatch() = lazyCombinationParser {
        it.group(text(), command("by", "with", "using", then = text())).apply(it) { text, pattern ->
            now { Pattern.compile(pattern, Pattern.CASE_INSENSITIVE).matcher(text).also { m -> m.find() } }
        }
    }

    @KetherProperty(bind = Matcher::class)
    fun propertyMatcher() = object : ScriptProperty<Matcher>("matcher.operator") {

        override fun read(instance: Matcher, key: String): Any? {
            return try {
                if (key.isInt()) {
                    instance.group(key.toInt())
                } else {
                    instance.group(key)
                }
            } catch (ex: Exception) {
                UNSUPPORTED
            }
        }

        override fun write(instance: Matcher, key: String, value: Any?): Boolean {
            return false
        }
    }
}