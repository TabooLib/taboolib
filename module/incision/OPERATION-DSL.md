# Operation DSL：按方法或调用点修改

这是可选的 Kotlin 扩展和 `@Surgeon` 注解。已有注解和 `splice`、`bypass` 原样保留，不需要迁移。以下示例假设宿主 `demo.Combat#score(long,long)long` 中有一次 `java.lang.Math.max(long,long)`。

```kotlin
import taboolib.module.incision.annotation.SurgeryDesk
import taboolib.module.incision.dsl.Scalpel
import taboolib.module.incision.operation.*

@SurgeryDesk
object DamagePatch {
    private const val host = "demo.Combat#score(long,long)long"
    val patch by Scalpel {
        modifyArg<Long>(host, 0) { it + 1L }
        modifyArgs(host) { args -> args[1] = 4L }
        modifyReturnValue<Long>(host) { it * 2L }
    }
}
```

`modifyArg`、`modifyArgs`、`wrapOperation` 不指定 `at` 时操作宿主方法，指定 `at` 时只操作该次调用。`modifyReturnValue` 是方法级结果变换；`modifyExpressionValue` 是调用点结果变换。以下三种写法可以单独使用或在同一轮计划中组合：

```kotlin
val at = InvokeSite("java.lang.Math#max(long,long)long", ordinal = 0)

modifyExpressionValue<Long>(host, at) { value -> value * 2L }
modifyArg<Long>(host, 1, at) { it + 10L }
wrapOperation<Long>(host, at) { operation ->
    operation.args[0] = 4L
    operation.call() + 10L
}
```

## 注解入口

每个方法使用一种操作注解。`target` 是与 DSL 相同的宿主方法描述符，`at` 是可选的精确位置，默认 `anchor = Anchor.INVOKE`，`ordinal = 0`。没有 `at` 就作用于宿主方法；`@ModifyExpressionValue` 必须填写 `at`。下面是 DSL 之外的另一种写法，勿重复安装两份相同逻辑。

```kotlin
import taboolib.module.incision.annotation.*
import taboolib.module.incision.api.Anchor
import taboolib.module.incision.operation.Operation as Next

@Surgeon
object ScorePatch {
    private const val target = "demo.Combat#score(long,long)long"

    @ModifyArg(target, index = 0)
    fun bonus(value: Long) = value + 1L

    @ModifyArgs(target)
    fun edit(args: Array<Any?>) { args[1] = 4L }

    @AdviceOrder("scale", after = ["Attributes:base"])
    @ModifyReturnValue(target)
    fun scale(result: Long) = result * 2L

    @WrapOperation(target, at = "java.lang.Math#max(long,long)long")
    fun around(next: Next<Long>) = next.call() + 10L

    @ModifyExpressionValue("demo.Combat#read()long", "demo.Combat#score:long", Anchor.FIELD_GET)
    fun read(value: Long) = value + 5L

    @WrapWithCondition("demo.Combat#assign(long)void", "demo.Combat#score:long", Anchor.FIELD_PUT)
    fun allow(args: Array<Any?>) = (args[0] as Long) >= 0L
}
```

`@AdviceOrder` 可同样加在原有单目标 advice 方法上，`id` 在插件内唯一，依赖项写 `pluginId:id`。一个声明生成多个物理别名时请拆分方法并指定不同 ID。默认优先级仍由 `@Surgeon` 和已有 `annotation.Operation` 决定；后者是元数据注解，不要和 `operation.Operation<R>` 续调用类型混淆。转换函数首参数与返回类型一致；`@ModifyArgs` 原地修改数组且返回 Unit。各注解可以在首参数后声明 `@Share` 参数。

### 字段、条件、构造

```kotlin
wrapWithCondition("demo.Combat#assign(long)void", InvokeSite.fieldPut("demo.Combat#score:long")) {
    (it.args[0] as Long) >= 0L
}
modifyExpressionValue<Long>("demo.Combat#read()long", InvokeSite.fieldGet("demo.Combat#score:long")) { it + 5L }
modifyArg<Int>("demo.Combat#allocate(int)java.lang.StringBuilder", 0,
    InvokeSite.constructor("java.lang.StringBuilder#<init>(int)void")) { it + 2 }
```

- 读字段无显式输入，写字段唯一的输入是待写值。实例成员的 `receiver` 是对象，静态成员为 null。只使用可访问、合法可写的字段，不支持写 final 字段。
- 条件仅支持 void 方法、void 调用或写字段；false 跳过执行，true 继续。注解的条件接收参数数组，DSL 接收 `OperationInputs`，可同时检查 `receiver` 和 `args`，不暴露续调用。条件不阻止调用点之前的参数求值。
- 构造选择器必须显式使用 `InvokeSite.constructor` 或 `anchor = Anchor.NEW`，`at` 是完整 `#<init>(...)void`。匹配的是构造调用而非所有 NEW。只支持同一基本块内 `NEW → DUP → 每参数一次常量或本地加载 → 对应 <init>`；不支持复杂求值、分支、嵌套构造、`this/super`、构造器宿主。构造包装将对象分配推迟至 `call()`，不向回调泄漏未初始化引用；无命中时重新执行等价构造。不要依赖提前类初始化或分配失败时序的代码使用该功能。

## 执行与兼容边界

- 方法级走已有 SPLICE，相同链上的高优先级先进入、后返回。`order = OperationOrder("bonus", after = setOf("Attributes:base"))` 声明局部 ID 和依赖，运行时以插件 ID（无上下文时为 holder 类名）限定命名空间。每个声明使用唯一名称。仅同一计划中的节点可以排序；不要据此推断旧版独立 dispatcher 已实现全局排序。
- `Operation.call()` 在当前线程、当前回调内最多一次；不调用即替代下游。`callWith(arrayOf(...))` 参数个数须完整，参数从 0 开始，不含 receiver。请按 JVM 真实参数及返回类型提供值，基本类型使用相应装箱类型，void 用 `Any?` 接收 null。类型不符会在调用或解箱时失败。旧 `resume.proceed()` 的调用规则不变。
- `InvokeSite` 按完整坐标和零基 ordinal 匹配，不支持通配、负 ordinal、非构造 `INVOKESPECIAL`、`INVOKEDYNAMIC` 和常量。按已有描述符语法，多个参数使用逗号分隔。只针对支持 `CONSTANT_MethodHandle` 的现代类文件和常规可访问调用，暂不支持签名多态或 caller-sensitive 方法。
- 调用点使用真实 INVOKE 操作数和由宿主解析的 MethodHandle，非反射查找同名重载。静态调用 `receiver == null`。原始调用已执行后抛出的异常按原对象重抛，不应当成未命中再执行一次。注销或未命中则继续原始指令。调用点 `where` 的 `Theatre.args` 是内部传输数组，不是宿主参数；需要检查实际调用参数时使用 `operation.args`。
- 同一轮计划中，命中同一个物理调用点的多个 operation 共享一个入口，逐层传递参数和结果，跳过不生效的节点。首个 DSL 调用点示例按所列顺序进入时，输入 `(1, 2)` 最终得到 `(max(4, 12) + 10) * 2 = 44`。不允许和旧 BYPASS 共同接管同一位置；独立运行时需共用实现 `site-plan-v1` 的 Bridge 并选择同一后端才能聚合。旧注解扫描器不识别这些新扩展。

快速验证：JDK 21 下执行 `./gradlew :module:incision:test --tests '*OperationTest'`。测试使用本地 Dispatcher 和实际 ASM 织入后经独立加载器定义的 JVM 类，无需 MC 或 Bukkit 服务器。
