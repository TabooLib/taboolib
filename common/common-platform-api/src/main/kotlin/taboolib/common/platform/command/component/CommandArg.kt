package taboolib.common.platform.command.component

/**
 * 强类型命令参数句柄（由 [CommandComponent.arg] / [CommandComponent.optionalArg] 返回）。
 *
 * 配合 `ctx[arg]` 按节点引用精准取值，在编译期区分必填（非空）与可选（可空）参数，
 * 避免依赖字符串键名导致的拼写错误。
 */
sealed class CommandArg<T>(val component: CommandComponentDynamic) {

    /** 参数名称（等同于节点的 [CommandComponentDynamic.comment]）。 */
    val name: String
        get() = component.comment

    /** 必填参数句柄，`ctx[arg]` 返回非空值。 */
    class Required<T : Any>(
        component: CommandComponentDynamic,
        internal val parser: (String) -> T,
    ) : CommandArg<T>(component)

    /** 可选参数句柄，`ctx[arg]` 在未传参时返回 `null`。 */
    class Optional<T : Any>(
        component: CommandComponentDynamic,
        internal val parser: (String) -> T?,
    ) : CommandArg<T?>(component)
}
