# Incision：不启动服务器的真实后端测试

使用完整 JDK 21，在仓库根执行。只需把构建出的单个 JAR 复制到目标机，运行时不需要 Gradle、Bukkit 或 MC。

```sh
./gradlew :module:incision:standaloneJar
runner=module/incision/build/standalone/incision-standalone.jar
java -jar "$runner" --suite all --backend jvmti
java -jar "$runner" --suite all --backend instrumentation
java -jar "$runner" --suite weave,loaders --backend instrumentation
```

默认 `--suite all --backend jvmti`。参数错误、指定后端不可用、安装未生效、撤销未恢复或断言失败均返回非零退出码，不自动降级。`jvmti` 使用 JAR 内当前平台的原生库。`instrumentation` 启动子 JVM，使用同一份 JAR 的 `-javaagent`（Byte Buddy Installer）入口提供 Instrumentation，不依赖 self-attach；父进程返回子进程退出码。不要把此测试 JAR 当成服务器插件。

每个子集都先加载自己的 `StandaloneSubject`，通过实际 `Backend.install` 重转换 `calculate(int)`。织入采用模块的 Scalpel 与 `@LEAD` 分发入口。移除 transformer 后再次重转换，在 Advice **仍注册** 时检查命中数不再增加，最后释放路由。不是通过清空 Dispatcher 伪造撤销。

| 子集 | 验证内容 |
| --- | --- |
| `weave` | 实例与参数、准确一次命中、原方法副作用和返回值、String 重载不受影响、原类恢复 |
| `loaders` | 三个独立加载器分别定义 Dispatcher 和同名 Advice，共享 Java Bridge；顺序 `1,0,2`，卸载第一个加载器后 `1,2`，最后检查 lease 数恢复 |
| `compat` | 复用 `GateSmoke` 的隔离注册、旧句柄和回调测试，再跑真实目标重转换。可通过 `INCISION_BASELINE_CLASSES` 指向旧版主类目录；未设置时只测当前协议，不代表历史插件通过 |
| `perf` | 织入与恢复各预热 5,000 次并采样 50,000 次，共用正确性断言。输出包括断言及计数成本，只是冒烟样本，不作性能门槛或 JMH 结论 |

仅修改 Gate 可继续用 `:module:incision:gateSmokeJar`。旧消费者源码和二进制验证见[兼容工具](../compatibility/README.md)。此 runner 不模拟 Paper 实际插件生命周期、NMS remap、所有 Site 锚点或完整的多插件 `proceed()` 路径。
