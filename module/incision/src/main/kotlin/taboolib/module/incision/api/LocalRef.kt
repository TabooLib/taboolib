package taboolib.module.incision.api

/** 仅在处理器调用期间可用；成功返回后由织入代码写回槽位。 */
class LocalRef<T> internal constructor(initial: T) {
    private var live = true
    var value: T = initial
        get() { check(live) { "LocalRef has expired" }; return field }
        set(value) { check(live) { "LocalRef has expired" }; field = value }

    internal fun expire() { live = false }
}
