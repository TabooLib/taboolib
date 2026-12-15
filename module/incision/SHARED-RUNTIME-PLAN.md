# Incision 6.5 共享运行时开发计划

按可独立回退的变更交付。兼容边界与内部模型见[设计说明](SHARED-RUNTIME-DESIGN.md)。所有阶段都保留现有注解，以下不是已发布功能清单。

| 阶段 | 变更 | 合入前证据 |
| --- | --- | --- |
| 0 基线 | 保存 `ec445348` 的类文件，比较公开 ABI；逐步补齐正式发布版旧 JAR 与源码夹具 | 标明提交、JDK、校验值、实际加载来源；旧二进制不得重编译冒充 |
| 1a Gate（首批） | 同名隔离、旧句柄保护、嵌套协议代理、接入与释放一致 | 独立加载器双向回调、注册替换、重复注销、按 loader 清理、并发与模块测试 |
| 1b Paper 集成 | 先定位 `bridge-peer-dual-dispatch` 和 `bridge-peer-disable-isolation`，单独跟踪 `where-this-ref` | 两个真实插件各命中一次，禁用任一方仅减少自己的 lease；分别验证 JVMTI 和 Instrumentation |
| 2 统一协调 | 旧扫描器与 DSL 适配同一声明；显式能力协商、单路由切换、全局续调用、冲突预检 | 三插件交错优先级、静态重载、合法 null、异常、短路、同名不同 loader；有副作用的原方法准确执行一次 |
| 3 计划与性能 | 按类合并 Site，区分结构与执行版本，预编译阶段快照 | 条件/排序变更不触发重织入；失败保留旧计划；对比 JMH 分配率、吞吐和重转换次数 |
| 4 增量语法 | 优先可组合的调用点包装、参数及返回值变换，再评估 Slice、Local | 新旧写法混用，不改变原注解匹配数量和默认顺序；缺失能力明确报告 |
| 5 发布 | 发布兼容矩阵、迁移示例与诊断说明，审查真正冗余的方法 | 未修改旧源码可编译；冻结插件在新核实跑；任何行为差异有用例和说明 |

## 验证与回退

按变更范围选测试，不要求每次开服。使用 JDK 21，在仓库根执行：

```sh
# 日常 Gate 开发：源码变更后重建；跨机器只需复制这个 JAR 和准备 Java。
./gradlew :module:incision:gateSmokeJar
java -jar module/incision/build/smoke/incision-gate-smoke.jar

# 涉及共享槽位接入和释放：补跑对应 JUnit，不启动服务器。
./gradlew :module:incision:test --tests 'taboolib.module.incision.gate.*'

# 涉及并发、生命周期或公共协议：模块回归，仍然不启动服务器。
./gradlew :module:incision:test

# 真实 JVMTI / Instrumentation 安装、执行和恢复，不需要 Minecraft。
./gradlew :module:incision:standaloneJar
java -jar module/incision/build/standalone/incision-standalone.jar --backend jvmti --suite all
java -jar module/incision/build/standalone/incision-standalone.jar --backend instrumentation --suite all
```

设置 `INCISION_BASELINE_CLASSES` 为旧版本 Kotlin 主类输出目录时，Gate 测试可额外加载旧实现；默认测试用独立加载器加载当前产物。快测使用 Kotlin 编写的 JVM 夹具，不依赖 Bukkit、MC 或 native 库，失败时进程非零退出。只验证 Gate 协议，不验证 ASM 织入、实际插件启动或历史插件全部路径。

Paper 使用独立副本，记录实际 Incision 模块及插件摘要。旧基线 388 例（两个后端各 383/3/2），扩充后共 392 例。必须有真实 Adyeshach 才能验证其中两个外部集成用例。不要把 Gate 单测通过当成两个 Peer 故障已修复。

```sh
# 在 TabooLib 根目录；仅本地使用 6.5.2 让共享版本仲裁选中待测核，不是正式发布版本。
./gradlew publishToMavenLocal -PdevLocal -Pversion=6.5.2
version="6.5.2-$(git rev-parse --short=7 HEAD)-local-dev"
cd ../Incision-Test
./gradlew build -PtaboolibVersion="$version"
for backend in jvmti instrumentation; do
  JAVA_BIN="$JAVA_HOME/bin/java" node scripts/run-live.mjs --server "$PAPER_TEMPLATE" \
    --isolate "$(mktemp -d)/paper" --port 25577 --backend "$backend" --adyeshach "$ADYESHACH_JAR" \
    --player-cases shared-null-once,shared-operation-chain,shared-operation-site,shared-operation-heal || exit 1
done
```

模板需要已同意 EULA 的专用本地 Paper 测试服，玩家路径需模板提供 Mineflayer。`--jmh true` 可在全量验证后执行原有 JMH 任务。复测时核对测试服实际的 incision JAR 与本地 Maven 产物，而不只看构建参数。

首批不变更 native 方法表、持久化格式或 Bridge 字节码入口；回退时恢复原模块并完整重启测试进程，避免旧共享槽位污染结果。后续共享调度按目标灰度，在旧路由仍活跃时禁止双写执行。
