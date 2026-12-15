# Incision：按需诊断

`IncisionCommandHandler` 是与平台无关的处理器，**不会注册服务器命令或打开网络端口**。由宿主决定谁可以访问。默认关闭采集。`inspect(target)`、`leases()` 和 `conflicts()` 读取当前共享核的已知声明；执行时实际命中的节点可通过一次追踪确认。

```kotlin
import taboolib.module.incision.api.MethodCoordinate
import taboolib.module.incision.command.IncisionCommandHandler as diagnostics

val target = MethodCoordinate("demo/Combat", "score", "(I)I")
diagnostics.traceNext(target)   // 先开启，再触发目标调用
// ... 触发 demo.Combat.score(int) ...
println(diagnostics.trace())
println(diagnostics.exportJson())
diagnostics.clearProfile()
```

每个运行时只保留**一轮**采集。`traceNext` 用精确签名抢占下一个匹配的 Dispatcher 调用；多个线程同时进入时只记录一个，不阻止其他线程运行。一个宿主方法可能分别触发 LEAD、SPLICE、TRAIL 或 Site，单次记录不是整个宿主方法跨阶段的聚合。内部嵌套分发不混入外层记录。输出按进入和退出顺序列出节点、显式 `proceed` / `skip`、实际触发的 `original` 和异常类型。每轮最多 256 条事件，溢出标记 `truncated`。没有匹配时可调用 `stopProfile()` 取消。

```kotlin
diagnostics.startProfile(target) // 不传参数时采集所有目标
try {
    // 执行需要观察的操作；也可在此期间卸载某个插件。
} finally {
    diagnostics.stopProfile()
}
println(diagnostics.profile())
println(diagnostics.loaders())
println(diagnostics.exportJson())
diagnostics.clearProfile()
```

- 统计按 `target + advice` 汇总，`advice=null` 是一次分发整体。节点计时包含它同步等待的下游，**不能直接相加**。统计异常穿过节点的次数；一个异常可能跨多层。P95、P99 使用最近 512 个耗时样本的最近秩，单位 ns；调用数、异常数、总耗时为整轮。最多保存 1024 个键，超限的样本计入 JSON `dropped`。在采集期间会额外分配对象和同步，勿长期启用。
- `stopProfile()` 停止新采集，不强制打断进行中的调用。下一次 `startProfile` / `traceNext` 会重置结果。`clearProfile()` 释放已保存数据。不保存参数、返回值、实例、异常对象或错误消息；类名、方法名和声明 ID 属于诊断数据，不宜公开暴露。
- 卸载时只保存最近 128 个加载器的弱引用及身份标签。`still-live` 只说明观察时尚未回收，**不是泄漏判定**；待相关调用结束和 JVM 自然 GC 后复查。`collected` 表示弱引用已清空。诊断不触发 GC，不调用插件对象的 `toString()`。
- `diff(before, after)` 接收同一 owner 的两份可信 class 字节，按 JVM 方法名和描述符比较 ASM 文本，输出发生变化的方法体（`-` / `+`）。不加载目标类、不读取磁盘、不缓存字节；忽略行号和局部变量调试信息，不比较类字段等非方法元数据。结果可能含原字节码常量，只交给有权限的管理员。

模块测试：`./gradlew :module:incision:test --tests '*IncisionDiagnosticsTest'`。
