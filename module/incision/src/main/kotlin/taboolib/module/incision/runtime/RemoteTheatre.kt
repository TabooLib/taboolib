package taboolib.module.incision.runtime

import taboolib.module.incision.api.MethodCoordinate
import taboolib.module.incision.api.Resume
import taboolib.module.incision.api.Theatre
import java.util.function.Function

/** 重建插件自己的 API 视图；续调用始终进入协调者的同一游标。 */
internal class RemoteTheatre(
    override val target: MethodCoordinate,
    override val self: Any?,
    arguments: Array<Any?>,
    private val control: Function<Array<Any?>, Any?>,
    override val throwable: Throwable?,
) : Theatre, Resume {
    override val args = if (throwable == null) arguments else emptyArray()
    override val resume: Resume get() = this
    override val proceeded get() = control.apply(arrayOf("proceeded")) as Boolean
    override fun proceed(): Any? = control.apply(arrayOf("next"))
    override fun proceed(vararg args: Any?): Any? = control.apply(arrayOf("args", args))
    override fun proceedResult(returnValue: Any?): Any? = control.apply(arrayOf("supply", returnValue))
    override fun skip(returnValue: Any?): Any? = control.apply(arrayOf("skip", returnValue))
}
