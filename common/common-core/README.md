# TabooLib 共享微内核与启动流程（`:common:common-core`）

`:common:common-core` 是按系列（`series`）共享的运行时内核。普通插件通过内嵌的 `:common:boot` 挂载内核；轻插件（`light()`）不含启动器，由宿主加载。

## 1. 模块分层与包结构

| 归属 | 包路径 | 职责 |
| --- | --- | --- |
| `:common:boot`（打进普通插件） | `taboolib.boot` | `ClassLoaderBridge`（`Unsafe` / `IMPL_LOOKUP` / `addUrl` / `sharedMap`）、`ClassLoaderRegistry`（跨 `ClassLoader` 共享类加载器注册表与 `Lease` 租约计数）、`ClassLoaderRouter`（挂接宿主 `libraryLoader`/`parent`、路由规则与 SPI 聚合、`Handle` 卸载句柄）、`Environment`（`env.properties` 与仓库/目录/超时配置单源）、`Launcher`（运行时启动入口与 `Handle`）、`MavenRepository`（含 `Artifact` / 传递 POM 解析）、`PluginManifest`（插件清单与 `plugins/` + `light-plugins/` 目录预扫合并清单 `MergedManifest`） |
| `:common:common-core`（全服共享） | `taboolib.loader` | `RuntimeLoader`（运行时加载入口）、`RuntimeLayers`（`DepsLayer`/`CoreLayer` 共享层、门禁与一次性路由挂载）、`ModuleLoader`（内置 4 组底座依赖、固定 `taboolib.deps.*` 改包表、模块并发下载与磁盘缓存）、`BytecodeRelocator`（冷启按需 ASM 9 重定位入口） |
| `:common:common-core`（冷启按需） | `taboolib.loader.relocate` | `JarRelocator` / `PackageRemapper`（基于 ASM 9 的 JAR 重定位器，支持 Multi-Release JAR、Kotlin `@Metadata` 与 SPI 同步重映射；温启动命中缓存时 0 加载 ASM） |
| `:common:common-core`（全服共享） | `taboolib.common` | `TabooLib`（单轨微内核、两级上下文解析与基础日志输出）、`LifeCycle` / `LifeCycleTask` |
| `:common:common-core`（全服共享） | `taboolib.common.runtime.*` | `PluginContext` / `ScopedContext` / `ContextKey`（单插件隔离状态）；`platform.{PlatformProvider, PlatformSession}`（平台 SPI 契约）；`kernel.KernelHooks`（全服级宿主交接协调器） |

> `:common:common-core` 的 `shadowJar` 打包了 `taboolib.boot.{ClassLoaderBridge, ClassLoaderRegistry, ClassLoaderRouter, Environment, MavenRepository, PluginManifest}`（排除 `Launcher*.class`），确保共享核内部不反向持有任何插件的 `ClassLoader`。

## 2. 类加载拓扑与共享边界

```mermaid
flowchart TB
    SERVER["服务端 ClassLoader (Spigot / Paper / Bungee / Velocity)"]
    LOADER["taboolib:loader:&lt;series&gt;<br/>全服共享 common-core 装配器"]
    DEPS["taboolib:deps (DepsLayer)<br/>全服共享底座依赖 (Kotlin / Coroutines / Reflex / ASM 9)"]
    CORE["taboolib:core:&lt;series&gt; (CoreLayer)<br/>全服共享框架核 (taboolib.* 全量原包名共享)"]
    P["PluginClassLoader (服务端创建，一次性挂接 ClassLoaderRouter)"]

    SERVER --> LOADER
    SERVER --> DEPS
    DEPS --> CORE
    P -. "taboolib.deps.*" .-> DEPS
    P -. "taboolib.*" .-> CORE
    P -. "其他类" .-> SERVER
```

- **`DepsLayer`（全服共享，固定前缀 `taboolib.deps.*`）**：仅包含启动期必选的 4 组底层库（Kotlin、Coroutines、Reflex/Analyser、ASM 9），统一重定位至 `taboolib.deps.*`；其余业务三方库（SnakeYAML、Night-Config、HikariCP 等）全部由 `@RuntimeDependency` 按需加载。
- **`CoreLayer`（同 `series` 全服共享）**：全部 TabooLib 模块保持原包名 `taboolib.*`（仅将对底座库的引用重定位至 `taboolib.deps.*` 后落盘缓存），全服唯一加载并按 `PluginContext` 隔离插件态。

## 3. 启动与卸载全流程

### 阶段 1：启动挂载（`Launcher.launch`）

以 Bukkit 平台为例，插件入口 `BukkitPlugin` 经打包期重定位至 `<pluginPkg>.boot.BukkitPlugin`，**零 `static {}` 副作用、零共享核符号引用**。构造时调用 `Launcher.launch(...)`：

1. 经单源 `PluginManifest` 与 `Environment` 读取插件 `META-INF/taboolib/manifest.properties` 与 `env.properties`（优先级：插件内 < 工作目录 `env.properties` < 调用方覆盖）；
2. 联合预扫 `plugins/` 与同级轻插件目录（默认 `light-plugins/`）下同 `series` 共享模式插件，选出最高版本（含 `+bN` / `build` 构建号）；
3. 申请全服共享池 `taboolib:loader:<series>`，通过 `MavenRepository` 拉取 `io.izzel.taboolib:common-core:<version>`（支持 `core-jar` 本地直载），反射调用 `RuntimeLoader.load(...)`（仅传递纯 JDK 类型，避免钉死首个宿主插件 `ClassLoader`）。

### 阶段 2：共享运行时加载（`RuntimeLoader.load`）

`RuntimeLoader.load(...)` 按单向直线流程完成加载：

1. **清单与合并清单（`PluginManifest.getOrScan`）**：读取本插件清单并联合预扫 `plugins/` 与同级轻插件目录（默认 `light-plugins/`），按 `series` 分组生成 `MergedManifest`（最高 TabooLib 版本与 build 号、最高 Kotlin / Coroutines 版本、全部 `modules` 并集）。
2. **门禁与共享层会话（`RuntimeLayers.openSession`）**：普通插件要求的版本高于已挂载的同系列 `CoreLayer` 时，拒绝加载（`REFUSE_SPLIT_RUNTIME`）；申请 `DepsLayer`/`CoreLayer` 租约，此时尚未修改宿主 `ClassLoader`。
3. **模块与依赖准备（`ModuleLoader.prepare`）**：取 `CORE_MODULES` 与同系列插件清单 `modules` 的并集；若包含 `platform-bukkit`，再补入 `platform-bukkit-xseries`。下载缺失的模块与依赖，按需重定位并缓存。
4. **一次性挂载（`RuntimeLayers.Session.commit`）**：挂载 `DepsLayer`/`CoreLayer` JAR 并按需预热 Coroutines，**一次性**挂接 `ClassLoaderRouter` 并返回可关闭的 `Lease`；任意前序步骤失败时 `session.abort()` 回滚租约，零宿主污染。

运行中加载轻插件走 `RuntimeLoader.ensureModules`：所需模块已全部挂载时直接返回；缺模块时才比较版本，要求更高版本则拒绝，否则补挂缺失模块。

### 阶段 3：平台会话挂载与生命周期驱动

`Launcher.launch(...)` 返回后，`PluginClassLoader` 已可解析全部 `taboolib.*` 符号，入口直接实例化延迟链接内部类 `Bridge`（强类型调用，0 反射）：

1. `Bridge` 创建插件专属的 `PluginContext`，调用 `PlatformProvider.start("bukkit", context)`。
2. `start` 通过 `PlatformProviderCache` 找到 `BukkitRuntime` 并调用 `open(context)`。`open` 绑定平台服务，执行 `ContextInitializer.runAll`，返回 `PlatformSession`。
3. `start` 依次推进 `CONST`、`INIT`。随后 Bukkit 的 `onLoad` 推进 `LOAD`，`onEnable` 推进 `ENABLE` 并调度 `ACTIVE`，`onDisable` 推进 `DISABLE`。

### 阶段 4：卸载与内存回收

插件 `onDisable()` 时依次执行：
1. `PlatformSession.lifeCycle(LifeCycle.DISABLE)`：触发 `DISABLE` 生命周期任务、关闭 `PluginContext`（清空 `ClassValue` 槽位、逆序执行所有 `Closeable` 清理回调）；
2. `Launcher.Handle.close()`：幂等卸载 `ClassLoaderRouter`（还原宿主原 `libraryLoader`/`parent`）、释放 `CoreLayer` / `DepsLayer` / `loader` 共享层租约；
3. 任意非末位插件卸载后，其 `PluginClassLoader` 可被完整 GC；最后一个插件卸载、租约归零时，共享池自动关闭并从全局注册表摘除。

## 4. 多插件上下文解析机制

共享核中所有插件级状态均收口于各自的 `PluginContext`，不再存在全局默认回退（无上下文调用立即抛出 `MissingPluginContextException`）。

`TabooLib.contextOf(Class<?> caller)` 采用两级解析，**无需编译期或运行期字节码织入，也不做调用栈遍历**：

1. **快路径（Kotlin `inline` API）**：上层上下文敏感 API（如 `info`、`submit`、`getDataFolder`、`bukkitPlugin` 等）为 `inline fun`，由 `kotlinc` 在调用点直接内联 `MethodHandles.lookup().lookupClass()`，经 `ClassValue<AtomicReference<PluginContext>>` O(1) 命中当前插件；
2. **线程上下文路径（共享核内部或同步/异步传播回调）**：读取当前线程的 `ScopedContext.currentOrNull()`。

## 5. 关键元数据约定

`skipVersionFile = true` 会跳过以下两个 JAR 内的文件。

| 资源路径 | 位置 | 来源 | 用途 |
| --- | --- | --- | --- |
| `META-INF/taboolib/manifest.properties` | 插件 JAR | 插件构建期生成 | 声明共享运行时元数据（由 `PluginManifest` 解析并参与全服预扫与版本协商） |
| `META-INF/taboolib/env.properties` | 插件 JAR；工作目录下为 `env.properties` | 可选配置 | 覆盖仓库地址、`file-libs`、`file-light-plugins`、`file-light-plugins-data`、`cache-dir`、`core-jar`、`taboolib-dev` 等运行环境参数 |

### `META-INF/taboolib/manifest.properties` 字段说明（`PluginManifest`）

| 字段 | 默认值 | 说明 |
| --- | --- | --- |
| `runtime-mode` | `legacy` | 运行模式，共享模式填 `shared`；非 `shared` 插件不参与共享池版本协商 |
| `version` | `0.0.0` | 插件依赖的 TabooLib 版本号（不允许空白，支持预发布标签与 `+bN` 构建后缀） |
| `build` | `0` | 显式构建号（正整数）；未显式提供时自动从 `version` 的 `+bN`/`+N` 后缀解析 |
| `series` | 由 `version` 前两段推导 | 共享核大代系列标识（如 `6.5`、`7.0`），决定挂载至 `taboolib:core:<series>` |
| `kotlin` | `1.8.22` | 声明的 Kotlin 标准库版本（同系列共享池取最高版本） |
| `kotlin-coroutines` | `1.7.3` | 声明的 Kotlinx Coroutines 版本（同系列共享池取最高版本） |
| `modules` | 空 | 逗号分隔的 TabooLib 模块列表（如 `platform-bukkit,basic-configuration,bukkit-nms`），启动前取 `plugins/` 与 `light-plugins/` 并集 |
| `plugin-id` | 源 JAR 文件名 | 插件逻辑 ID（缺省且无源 JAR 时回退 `unknown`） |
| `plugin-package` | 自动推导 | 插件业务根包；缺省时由 `resolvePackage` 从入口类名剥离 `.boot` 后缀推导 |

> 预扫缓存按目录路径维护；调用 `PluginManifest.readCachedManifest` 时会校验源 JAR 的文件大小与修改时间，热重载原地覆盖 JAR 时自动失效并重读。

## 总结

相比 6.0–6.3 时代每插件独享一份 `IsolatedClassLoader` + `PrimitiveLoader` + `jar-relocator` 的重复制造与重复装载，新架构收敛为：

> `Launcher (:common:boot)` → `RuntimeLoader (:common:common-core)` → `RuntimeLayers (DepsLayer + CoreLayer)` → `PlatformProvider (SPI 强类型会话)`
