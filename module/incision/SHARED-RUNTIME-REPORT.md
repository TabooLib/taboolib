# Incision 6.5 共享运行时验证（2026-12-15）

分支 `feat/incision-shared-runtime`，基线 `ec445348` 加工作区改动。macOS arm64、JDK 21、Paper 1.21.11-132。仅本地使用 `6.5.1-ec44534-local-dev` 使测试版本在共享核仲裁中胜出，不是已发布版本。两个服务器副本中实际加载的 Incision 模块与 Maven 本地产物 SHA-256 相同：`a37db0b44641dd9872ac6b8fde21b6f728f3ef05052675a4a6744d396d3a2ea7`。

## 结果

- 模块 JUnit：21 套、85 通过，失败、错误、跳过均为零。覆盖隔离加载器续调用、同名 ID、释放、循环依赖、异常和空值副作用、跨 owner 补偿、组合 INVOKE、Slice、Local、谓词类型解析及原有并发/生命周期测试。
- Gate 独立 JAR：当前加载器隔离测试和新调用方 → 旧 Gate 通过。ABI 工具核对 81 类、619 成员；以旧模块编译后冻结的 Java/Kotlin 消费者在新运行时运行通过，相同源码 `-Werror` 复编运行通过。范围见[兼容测试说明](compatibility/README.md)。
- JVMTI、Instrumentation 各通过 392/392，逐名核对集合相同且无重复；均为 0 fail、0 not-applicable。原有 388 项加 `shared-null-once`、`shared-operation-chain`、`shared-operation-site`、`shared-operation-heal`。后四项又分别通过两个后端的 Mineflayer 玩家命令路径。
- `where-this-ref` 修复类型解析的首选加载器。两个 Peer 集成用例仍检查实际调用次数、顺序成员和禁用隔离；共享 dispatcher 数不是插件数，新增按插件加载器身份计数，测试读取该计数，旧 Bridge 才回退。两个 Adyeshach 用例使用真实[官方插件 2.1.35](https://repo.tabooproject.org/repository/releases/ink/ptms/adyeshach/2.1.35/adyeshach-2.1.35.jar)，SHA-256 `4d040678f32f7fcc4cd2ab122603854f9eec8be8e15cd4d7d80d041d2a8861ba`。

## JMH（ns/op，分数 ± JMH 报告误差）

每个后端单独启动服务端，执行全量回归后测量。单线程、forks=0、3 轮预热、7 轮测量、每轮 500 ms。

| 场景 | JVMTI | Instrumentation |
| --- | ---: | ---: |
| baseline | 0.546 ± 0.037 | 0.534 ± 0.005 |
| lead | 146.982 ± 1.684 | 180.551 ± 9.976 |
| leadTrail | 308.656 ± 6.419 | 360.345 ± 28.931 |
| predicateTrue | 175.333 ± 26.094 | 193.582 ± 22.997 |
| siteInvoke | 322.194 ± 14.690 | 318.242 ± 8.695 |
| spliceProceed | 265.983 ± 232.324 | 208.820 ± 10.897 |

这是新版本的进程内观测，不是升级前后的对照实验。JVMTI spliceProceed 波动大，不据此推断性能提升。未测其他操作系统的完整 Paper 矩阵。独立旧 transformer 之间不做物理 Site 合并，旧 Bridge 无新返回值协议；详见[设计边界](SHARED-RUNTIME-DESIGN.md)。
