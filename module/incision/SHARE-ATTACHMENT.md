# 调用共享与对象附加字段

两种状态的生命周期不同。`@Share` 保存某一次方法调用的中间值；`Incision.attachment` 保存与一个对象实例关联、跨多次调用的字段。两者都不改变目标类的字段布局。未声明共享的旧处理器不需要改代码。

## 在同一次调用中共享值

```kotlin
import taboolib.module.incision.annotation.*
import taboolib.module.incision.api.*

@Surgeon
object Monitor {
    @Lead(scope = "demo.Service#run(int)int")
    fun before(ctx: Theatre, @Share("input") input: ShareRef<Int>) {
        input.value = ctx.arg<Int>(0)
    }

    @Trail(scope = "demo.Service#run(int)int")
    fun after(ctx: Theatre, @Share("input") input: ShareRef<Int>) {
        println("input=${input.value}, error=${ctx.throwable}")
    }
}
```

`ShareRef<T>` 为当前加载器的视图，未赋值时 `value` 为 null；写入 null 删除值。相同目标、相同调用帧和相同键的处理器读取同一个槽。默认按注册方 ClassLoader 身份隔离，两个不同插件加载器使用相同键不会冲突。需要跨插件交换数据时，双方都显式使用 `@Share("input", namespace = "example.metrics.v1")`。共享值由双方约定类型，建议只使用 JDK 可见类型；不会复制或转换插件私有对象。

DSL 在声明中显式调用 `shareInvocation()`，在回调内调用 `Incision.share<T>(name, namespace)`：

```kotlin
Scalpel.scoped {
    shareInvocation()
    lead(target) { ctx -> Incision.share<Int>("input").value = ctx.arg<Int>(0) }
    trail(target) { println(Incision.share<Int>("input").value) }
}.run { service.run(3) }
```

帧绑定在当前线程，递归调用会入新帧；退出或异常传播时恢复外层。处理器只应在当前同步调用内使用引用，不能跨线程或存入长生命周期字段。正常返回和异常退出均清理，清理本身不会改变原有 `@Trail` 的触发范围。跨阶段共享要求 `share-v1` Bridge；仅直接调用 Dispatcher 的场合，帧范围为该次分发。跨运行时协调使用标准 JDK Map，不交换 `ShareRef` 类实例。

## 给已有对象附加状态

```kotlin
val count = Incision.attachment<Player, Int> { 0 }
count[player] = count[player] + 1
count.remove(player) // 下一次读取会重新初始化
count.close()        // 释放整个字段，之后禁止读写
```

每个句柄代表一个独立字段，按弱身份键比较，不调用对象的 `equals` / `hashCode`。接收者被 GC 后，下次访问字段或 `size` 时排空引用队列。值和工厂**不能反向强引用接收者**；如果需要反向索引，请保存弱引用或稳定 ID。单次读、写、删除及初始化受同步保护，但 `get + set` 并非原子复合操作；并发累加请将 `AtomicInteger` 作为值。

当前插件上下文关闭或注册方加载器卸载时自动清理。独立 JVM 可传 `Incision.attachment<Receiver, Value>(ownerLoader) { ... }` 指定归属，并主动 `close()`。不要从工厂内阻塞等待其他线程或递归初始化同一字段。

## 验证

JDK 21：`./gradlew :module:incision:test --tests '*ShareAndAttachmentTest'`。用独立加载器验证真实 ASM 递归/异常退栈、跨加载器命名空间、并发隔离、对象身份、加载器释放和弱键回收，不启动 Paper。实机用例 `shared-operation-chain` 另外验证同一调用的 Lead/Trail 和跨调用对象状态。
