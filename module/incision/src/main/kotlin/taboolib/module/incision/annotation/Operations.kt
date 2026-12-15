package taboolib.module.incision.annotation

import taboolib.module.incision.api.Anchor

/** A stable plugin-local name and explicit edges between advice in the same plan. */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class AdviceOrder(val id: String, val before: Array<String> = [], val after: Array<String> = [])

/** Handler: (operation.Operation<R>) -> R. Empty at wraps the host method. */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class WrapOperation(val target: String, val at: String = "", val anchor: Anchor = Anchor.INVOKE, val ordinal: Int = 0)

/** Handler: (T) -> T. The receiver is not counted. */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class ModifyArg(val target: String, val index: Int, val at: String = "", val anchor: Anchor = Anchor.INVOKE, val ordinal: Int = 0)

/** Handler: (Array<Any?>) -> Unit. Mutate the supplied array in place. */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class ModifyArgs(val target: String, val at: String = "", val anchor: Anchor = Anchor.INVOKE, val ordinal: Int = 0)

/** Handler: (T) -> T for the selected expression. */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class ModifyExpressionValue(val target: String, val at: String, val anchor: Anchor = Anchor.INVOKE, val ordinal: Int = 0)

/** Handler: (T) -> T for the host method's normal result. */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class ModifyReturnValue(val target: String)

/** Handler: (Array<Any?>) -> Boolean. False omits a void invocation or field assignment. */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class WrapWithCondition(val target: String, val at: String = "", val anchor: Anchor = Anchor.INVOKE, val ordinal: Int = 0)
