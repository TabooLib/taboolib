# 在原有 Site 上限定范围、访问局部变量与变换常量

这是两个可选的声明，不替代旧注解，也不改变未使用它们的 handler 参数。`@Slice` 标在方法上，`@Local` 标在 `@Graft` 的附加值参数上。只需要数据时可以不写 `@Slice`，只想缩小匹配范围时仍写单个 `Theatre` 参数。

```kotlin
import taboolib.module.incision.annotation.*
import taboolib.module.incision.api.Anchor
import taboolib.module.incision.api.Theatre

@Surgeon
object Observer {
    @Graft(
        scope = "sample.Selected#run(int)long",
        site = Site(Anchor.INVOKE, Selector(name = "probe"), ordinal = 0)
    )
    @Slice(
        from = Site(Anchor.INVOKE, Selector(name = "start")),
        to = Site(Anchor.INVOKE, Selector(name = "end"))
    )
    fun observe(ctx: Theatre, @Local(1) amount: Long, @Local(3) label: String) {
        println("input=${ctx.args[0]}, amount=$amount, label=$label")
    }
}
```

假设宿主是静态方法，槽 0 为传入的 `int`，槽 1–2 为 `long`，槽 3 为字符串。按字节码顺序依次调用 `probe → start → probe → probe → end → probe` 时，仅命中 `start` 后的第一个 `probe`。范围不是控制流条件：循环中同一个锚点仍可能执行多次。

## 匹配契约

- `@Slice` 可限定 `@Graft`、具有具体 Site 的 `@Bypass` 或 `@Trim`。宿主 Site 不能为 HEAD，offset 必须为 0。两端不包含边界指令；`from = Site(Anchor.HEAD)` / `to = Site(Anchor.TAIL)` 表示方法开头 / 末尾的虚拟边界。
- 边界的 `ordinal` 在原方法内独立选择，从 0 起算；不接受通配序号、shift、offset 或非默认的命中数配置。找不到边界或边界倒置会拒绝织入。目标 Site 的 `ordinal` 则在区间内计数；之后仍执行原 `minMatches` / `maxMatches` 校验。
- `@Graft` 的首个参数为 `Theatre`，之后可以混合 `@Local` 和 `@Share` 参数。`slot` 是物理槽，不是源码变量序号；实例方法的槽 0 是 `this`，仅允许显式只读选择。局部值不占用 handler 看到的 `ctx.args` 下标。
- `slot`、`ordinal`、`name` 三选一。若均不填，必须按类型唯一匹配。按类型选择时计入参数，排除实例接收者和宽值后半槽，按物理槽升序从 0 计数；`name` 只查锚点处有效的 LocalVariableTable，缺少调试表不猜测。方法重新编译后槽位可能变化，建议先核对字节码。
- ASM Frame 分析拒绝越界、不可达、未赋值或不匹配的读指令。显式槽位只读引用允许引用类别兼容，具体子类型由 handler 调用校验。自动定位或写入时采用分析器可推断的类型；分支合流可能丢失精确引用类型。`boolean`、`byte`、`char`、`short` 和 `int` 共用 JVM 整数类别。构造器局部捕获及终止指令后的捕获不支持。

## 局部写回、常量与组约束

```kotlin
import taboolib.module.incision.api.LocalRef

// 位于 @Surgeon object 内。示例是相互独立的能力，可按需选用。
@Graft(scope = "fixture.Example#calculate(int)int", site = Site(Anchor.INVOKE))
fun adjust(ctx: Theatre, @Local(ordinal = 1) score: LocalRef<Int>) {
    score.value += ctx.argOrThrow<Int>(0)
}

@ModifyVariable("fixture.Example#calculate(int)int", Site(Anchor.INVOKE), Local(name = "score"))
fun double(value: Int): Int = value * 2

@ModifyConstant("fixture.Example#calculate(int)int", "6")
fun increase(value: Int): Int = value + 1
```

普通参数不写回。`LocalRef<T>` 在 handler 正常返回后写回，调用结束即失效；引用不是深拷贝。`@ModifyVariable` 和 `@ModifyConstant` 要求方法签名 `(T) -> T`，均可加 `@Slice`。前者在指定 Site 写槽，不会追溯修改已经压入操作数栈的值；后者只匹配真实 JVM 字面量（Int、Long、Float、Double、String），不查找已被编译器折叠掉的表达式。`ordinal = -1` 表示全部，需配合 `maxMatches`。

在同一宿主方法内，`@MatchGroup("plugin:alternatives", min = 1, max = 1)` 对同名成员的命中次数求和。配置须一致；`max = -1` 不设上限。各 Site 的自身限制仍生效，允许缺席的备选项要显式设置 `minMatches = 0`。多个插件不打算协作时使用不同的组名。

## DSL 对等入口

```kotlin
import taboolib.module.incision.dsl.*

// 在 ScalpelBuilder 块内：DSL 没有 Java 参数类型，Local 必须给出 JVM descriptor。
val host = "fixture.Example#calculate(int)int"
val group = MatchGroup("sample:constants")
modifyConstant(host, 99, minMatches = 0, group = group) { it - 1 }
modifyConstant(host, 6, minMatches = 0, group = group) { it + 2 }
modifyVariable<Int>(host, Site(Anchor.INVOKE), Local(1, "I")) { it * 3 }
graft(host, Site(Anchor.INVOKE), listOf(Local(ordinal = 1, descriptor = "I", writable = true)),
    Slice(Site(Anchor.HEAD), Site(Anchor.RETURN))) { _, values ->
    @Suppress("UNCHECKED_CAST") val score = values.single() as LocalRef<Int>
    score.value++
}
```

## 快速回归

```sh
./gradlew :module:incision:test --tests '*SliceLocalTest' --tests '*SiteEditsTest'
```

测试不启动服务器，也不安装全局 transformer。使用真实声明编译器、ASM ClassWriter、独立加载器和 Bridge 调度，覆盖有/无 LocalVariableTable、作用域失效与组冲突。真实插件的扫描生命周期另做集成验证。
