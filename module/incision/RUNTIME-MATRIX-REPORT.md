# Incision 6.5 共享执行、扩展语法及性能验收

2026-12-15，`feat/incision-shared-runtime` 工作区，基于 `ec445348`，本地测试标识 `6.5.2-ec44534-local-dev`（不是正式发行版）。旧报告 `SHARED-RUNTIME-REPORT.md` 是上个阶段的快照，以下为本轮复核。

## 交付与范围

| 范围 | 实现和验证 |
| --- | --- |
| 共享计划与撤销 | canonical Bridge 上的 JDK 数据表按 owner 聚合 Site；三个独立运行时用真实 ASM 生成一个 INVOKE 物理变换，依次退出第一、第三发布者后仍得到预期结果。控制流只进入一条协调链。真实三插件测试另验共享核内的 lease 与禁用。 |
| 语法 | [Operation 注解与 DSL](OPERATION-DSL.md)、[Slice、LocalRef、变量、常量与组](SLICE-LOCAL.md)、[Share 和 Attachment](SHARE-ATTACHMENT.md)。原注解不废弃。构造包装限可证明安全的直线模式，局部变量名需要调试信息。 |
| 兼容与生命周期 | 旧 Gate 不增加抽象方法。能力检查和按加载器选模式见[设计说明](SHARED-RUNTIME-DESIGN.md)。新 native owner 隔离加载，最后租约退出后可重新加载。旧 Bridge 不会被强行升级。 |
| 性能 | 方法和 Site 的数字入口保留旧字符串路径，常用分发采用 MethodHandle、不可变路由、预分类快照、单节点路径、签名缓存和零参数空数组复用。多核方法链在首次使用时合并，路由变更失效。跨 loader 参数、必要装箱和回调上下文仍有分配。 |
| 诊断 | [一次调用追踪、分位耗时、失败、弱引用与字节码差异](DIAGNOSTICS.md)。`inspect` 显示物理计划发布者、版本与织入计数。弱引用未释放不是泄漏定论。 |
| 测试 | [单文件 Runner](standalone/README.md)、[历史客户端验证](compatibility/README.md)。真实服部署与重现步骤见 Incision-Test 工程的 `RUNTIME-MATRIX.md`。 |

## 验证结果

- JDK 21：27 个模块测试套件，111 项全部通过，无跳过。旧 JVM ABI：81 类、619 成员；冻结 Java/Kotlin 客户端仅加载新核通过；原样源码开启 `-Werror` 复编并执行通过。
- `incision-standalone.jar` SHA-256 `e814bbd569018305d7758619d0b26ba327677593630d328cc4558248b36820f9`。macOS arm64、Linux arm64 和 Linux amd64（OrbStack Temurin 21 容器）各跑 JVMTI / Instrumentation，四组 `weave,loaders,compat,perf` 全通过。Windows 11 amd64（OpenJDK 21）核验同一 SHA-256 后，两个后端各跑四组，均报告 installed + restored，退出码均为 0。macOS 另载入修改前的 Gate，Linux 和 Windows 独立 Runner 未挂载旧版类。
- Windows amd64 另用 Paper 1.21.11-132 和 JDK 21 跑实际插件矩阵。每个后端：基线与历史 Peer 各 392/392，两种三插件启用顺序各 393/393，玩家全量 392/392，JMH 6 项完成。按节点累计 3924 次功能用例执行，0 失败、0 跳过。玩家首次进服过早超时，延迟 5 秒后通过；JVMTI 全量测试曾触发 Paper 10 秒看门狗告警，自行恢复，未崩溃。
- macOS arm64，Paper 1.21.11-132，官方 Adyeshach 2.1.35，历史 Peer 为原模板留存的 `6.5.0-960ed04-local-dev`，未重新编译，SHA-256 `0f1e1e9139769ce715cd75b402462af4b5255cf79edabc9ddb76e4814191f336`。JVMTI 和 Instrumentation 各自运行 Peer 先启、Third 先启两组；每组 393/393。另单独启动两个玩家节点，Mineflayer 触发 `/itest all`，每组 392/392。逐名比较无重复，集合差仅为三插件专有 `bridge-third-disable`。所有节点均无 FAIL 或 NA。
- 两版 JMH 使用 Incision-Test `8cfa6c08` 的同一份夹具及 GCProfiler，不预跑功能回归。四个混合节点、两个玩家节点及两个新版性能节点的模块 SHA-256 均为 `3022f2c43d6b3563d708d699b5e560ac9c3ba63df73550de05d6cbb0935cda9c`，与本地 Maven 一致。完整版本名和摘要须同时使用；不能把工作区结果归于原提交。

## JMH 对照

旧 `6.5.0-960ed04-local-dev` → 本轮候选。单线程，每后端、版本独立 Paper JVM，forks=0，预热 3×500ms，测量 7×500ms。时延单位 ns/op，分配 B/op。误差为 JMH 原报告误差。仅是本机对照，不表示 TPS 变化，旧 Instrumentation 的 Splice 异常慢，不据此推算通用加速倍数。

| 场景 | JVMTI 旧 → 新 | B/op | Instrumentation 旧 → 新 | B/op |
| --- | ---: | ---: | ---: | ---: |
| baseline | 0.554 ± 0.079 → 0.560 ± 0.081 | 0 → 0 | 0.570 ± 0.103 → 0.550 ± 0.033 | 0 → 0 |
| lead | 157.859 ± 5.862 → 101.549 ± 30.248 | 544 → 208 | 159.966 ± 2.194 → 87.421 ± 5.189 | 568 → 208 |
| leadTrail | 337.373 ± 21.061 → 194.264 ± 22.712 | 1136 → 416 | 391.672 ± 22.382 → 190.147 ± 11.155 | 1184 → 416 |
| predicateTrue | 165.715 ± 17.629 → 108.940 ± 5.527 | 648 → 288 | 199.195 ± 36.761 → 108.032 ± 4.112 | 616 → 288 |
| spliceProceed | 210.393 ± 11.918 → 148.130 ± 47.474 | 832 → 312 | 1902.098 ± 62.770 → 134.280 ± 5.855 | 905 → 288 |
| siteInvoke | 286.230 ± 14.000 → 143.047 ± 15.074 | 1096 → 200 | 296.459 ± 33.068 → 141.746 ± 8.792 | 1120 → 200 |
