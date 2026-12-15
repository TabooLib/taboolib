# Incision 6.5 兼容快测

适用于只改 Gate 内部、注解解析或 DSL 的迭代。输入是**已经编译好的**两版 Kotlin 主类目录或未重定位的原始模块 JAR。本工具不会启动 Gradle、Bukkit、MC、agent 或网络请求，也不会自动编译待测模块。确认候选产物已包含最新修改。

## 用法

在仓库根目录执行。`freeze` 仅在建立基线时运行一次；后续迭代保留同一个快照，不能用候选版本重新冻结来消除失败。

```sh
export JAVA_HOME="$HOME/.local/share/mise/installs/java/21"
tool=module/incision/compatibility/check.py
snapshot="$HOME/.cache/incision-compat/ec445348"
current=module/incision/build/classes/kotlin/main

# 本机示例：修改前保存的 ec445348 主类，不是正式发布插件。
python3 "$tool" freeze "$snapshot" "${INCISION_BASELINE_CLASSES:?请先指定旧版主类目录}"

# 日常：只检查公开 JVM 声明，不需要 Kotlin 编译器。
python3 "$tool" abi "$snapshot" "$current"

# 对外接口改动：ABI、运行旧二进制、重新编译并运行原样源码。
python3 "$tool" check "$snapshot" "$current"
```

依赖 Python 3.9+ 和完整 JDK 21（`JAVA_HOME` 或 PATH）。`freeze` / `check` 还从 `${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1` 读取以下已缓存的依赖；缺失时明确报错，不下载。基线为 Kotlin 1.8 字节码，编译参数为 Java `--release 8 -Xlint:all,-options -Werror -proc:none` 和 Kotlin `-jvm-target 1.8 -Werror`。只排除 JDK 21 对旧目标版本的选项告警，弃用警告仍然检查。

- `org.jetbrains.kotlin:kotlin-{compiler-embeddable,stdlib,script-runtime}:1.8.22`
- `org.jetbrains.kotlin:kotlin-reflect:1.6.10`
- `org.jetbrains.intellij.deps:trove4j:1.0.20200330`
- `org.jetbrains:annotations:13.0`

## 判断依据

1. `freeze` 对旧运行时编译并运行两个消费者，保存不含 Incision 实现的 `clients.jar` 和 `snapshot.json`（基线路径、JAR SHA-256、两份夹具源码 SHA-256、ABI 声明）。目录已存在则拒绝覆盖。将二者作为一组可信的 CI 制品保存，同时归档基线 commit、原始模块、JDK 版本与夹具源码；本地 `/tmp` 不是持久归档。
2. `abi` 用 `javap -protected -constants -s` 检查 `annotation`、`api`、`dsl`、`gate` 下公开/受保护的类、成员和描述符，包括嵌套类、`copy$default` 等桥接入口。删除或改变声明、增加抽象成员都会报错。策略偏保守：泛型签名、Kotlin internal 的 JVM 可见成员或带默认值的新注解属性也可能触发人工复核。使用同一 JDK 的 `javap` 建立和读取快照。
3. `check` 先做 ABI 检查，再校验旧 JAR 并以 `-Xverify:all` 单独启动 Java/Kotlin 消费者。类路径仅包含冻结 JAR、候选运行时和 Kotlin stdlib；Java 夹具还检查 Gate、Lead、ScalpelBuilder 的加载来源。最后核对原始源码摘要，再对候选运行时重新编译到临时目录并运行，绝不覆盖冻结二进制。任一步失败时退出码非零。

## 覆盖边界

- Java：旧 `@Lead(scope=...)`、默认 Pointcut、注册、列表、分发及注销后不再命中。
- Kotlin：`@Surgeon`、结构化 `@Pointcut`、`copy$default`、`Scalpel.deferred`、`priority` / `lead ... where` / `on` / `trail` / `splice` 声明，以及 Gate 返回值和注销。夹具通过反射构造 internal Builder 运行声明，以免初始化服务端；此处构造方式变化需复核，不能直接认定为公共 ABI 破坏。
- 这是轻量消费者，不是完整历史插件。没有验证每个注解默认值、扫描器织入、`proceed()` 的执行语义、Java Bridge、不同 ClassLoader 混用或 Paper 生命周期。对这些路径仍应运行相应的独立 Gate 测试、模块回归或真实插件集成测试。
