![](https://wiki.ptms.ink/images/6/69/Taboolib-png-blue-v2.png)

## TabooLib Framework

[![](https://app.codacy.com/project/badge/Grade/3e9c747cd4aa484ab7cd74b7666c4c43)](https://www.codacy.com/gh/TabooLib/TabooLib/dashboard?utm_source=github.com&amp;utm_medium=referral&amp;utm_content=TabooLib/TabooLib&amp;utm_campaign=Badge_Grade)
[![](https://www.codefactor.io/repository/github/taboolib/taboolib/badge)](https://www.codefactor.io/repository/github/taboolib/taboolib)
![](https://img.shields.io/github/contributors/taboolib/taboolib)
![](https://img.shields.io/github/languages/code-size/taboolib/taboolib)

TabooLib 正式创建于 2018/02/06，是面向 Minecraft（Java 版）的跨平台插件开发框架，基于 Kotlin 构建，旨在替代频繁的重复操作，以及解决一些令人头疼的问题。

当前分支是 **6.5 开发线**。6.5 把框架改成了全服共享的运行时：

+ **全服只加载一份框架。** `taboolib.*` 保持原包名，同一系列（`6.5`）的所有插件共用一份框架和一份 Kotlin，不再给每个插件各打一份、各重定位一次。
+ **插件之间可直接依赖最终 JAR。** 用 `compileOnly` 引入另一个 6.5 插件，Gradle 和 IntelliJ IDEA 都能识别其 Kotlin API。见[依赖其他插件](#依赖其他插件)。
+ **插件里只嵌入约 50 KB 的启动器。** 框架本体和依赖在首次启动时下载到服务端并缓存。
+ **插件状态互相隔离。** 每个插件有自己的 `PluginContext`，配置、数据目录、监听器、定时任务和日志都按插件归属，卸载时一并回收。
+ **轻插件与热重载。** 不带启动器的轻插件可以放进 `light-plugins/` 目录随时加载、重载、卸载；普通插件在开发期可以用 `/taboo dev reload` 热重载。

## 版本信息

| 构建版本                                                                                                                                                               | 发行时间                                                                                                                                                              | 发行者                                                                                                                                                                   | 插件版本                                                                                                                                                                            |
|--------------------------------------------------------------------------------------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| ![](https://img.shields.io/badge/dynamic/json?label=Version&query=%24.tag_name&url=https%3A%2F%2Fapi.github.com%2Frepos%2FTabooLib%2FTabooLib%2Freleases%2Flatest) | ![](https://img.shields.io/badge/dynamic/json?label=Date&query=%24.created_at&url=https%3A%2F%2Fapi.github.com%2Frepos%2FTabooLib%2FTabooLib%2Freleases%2Flatest) | ![](https://img.shields.io/badge/dynamic/json?label=Author&query=%24.author.login&url=https%3A%2F%2Fapi.github.com%2Frepos%2FTabooLib%2FTabooLib%2Freleases%2Flatest) | ![](https://img.shields.io/badge/dynamic/json?label=Plugin&query=%24.tag_name&url=https%3A%2F%2Fapi.github.com%2Frepos%2FTabooLib%2Ftaboolib-gradle-plugin%2Freleases%2Flatest) |

上表显示的是最新的正式发行版。6.5 的框架版本号形如 `6.5.0-<7 位提交号>`，对应的构建插件是 [taboolib-gradle-plugin](https://github.com/TabooLib/taboolib-gradle-plugin) `3.0.3`，它只接受 `6.5.` 开头的框架版本。

## 支持范围

| 平台 | `install(...)` 写法 | 说明 |
| --- | --- | --- |
| Bukkit / Spigot / Paper / Folia | `Bukkit` | Minecraft 1.8 至 26.3，个别小版本被跳过，完整列表见 [`MinecraftVersion.supportedVersion`](module/bukkit-nms/src/main/kotlin/taboolib/module/nms/MinecraftVersion.kt) |
| BungeeCord / Waterfall | `BungeeCord` | |
| Velocity | `Velocity` | |
| AfyBroker | `AfyBroker` | |
| 独立程序 | `App` | 用 `application("你的主类")` 指定 `Main-Class` |

框架产物的字节码目标是 Java 8。同一个插件可以同时安装多个平台，构建插件会为每个平台生成入口和描述文件。

## 快速开始

```kotlin
import io.izzel.taboolib.gradle.*

plugins {
    java
    id("io.izzel.taboolib") version "3.0.3"
    id("org.jetbrains.kotlin.jvm") version "1.8.22"
}

// 插件根包取自 group，也可以在 taboolib 块里用 rootPackage 覆盖
group = "com.example.demo"
version = "1.0.0"

taboolib {
    description {
        contributors {
            name("你的名字")
        }
        dependencies {
            name("PlaceholderAPI").optional(true)
        }
    }
    env {
        install(Bukkit, Basic, BukkitUtil, CommandHelper)
    }
    version { taboolib = "6.5.0-xxxxxxx" }
}

repositories {
    mavenCentral()
}

dependencies {
    compileOnly(kotlin("stdlib"))
}
```

```kotlin
package com.example.demo

import taboolib.common.platform.Plugin
import taboolib.common.platform.function.info

object Demo : Plugin() {

    override fun onEnable() {
        info("Hello TabooLib!")
    }
}
```

执行 `./gradlew build`，把 `build/libs` 下的插件放进服务端 `plugins/` 即可。平台由 `install(...)` 里的平台模块推断，`plugin.yml` 等描述文件自动生成，服务端 API 需要自己用 `compileOnly` 引入。

也可以用由 [kirraObj](https://github.com/CziSKY) 主导开发的 [IntelliJ IDEA 插件](https://github.com/TabooLib/taboolib-development) 创建项目。

![](.assets/idea-plugin.png)

## 依赖其他插件

两个 6.5 插件可直接依赖对方发布的插件 JAR，无需另发 `-api.jar`。同步 Gradle 后，IDEA 能识别 Kotlin 类型并跳转到声明。

```kotlin
dependencies { compileOnly("ext:prov:1.0") }
taboolib {
    description { dependencies { name("Prov") } } // Bukkit 加载依赖
}
```

提供方须保留默认的 Kotlin 重定位和清单（`skipKotlinRelocate`、`skipVersionFile` 均为 `false`）。

## 模块

在 `env { install(...) }` 里按需安装，常量定义在构建插件的 `ModuleName.kt`，会自动带上所需的依赖模块。

| 分类 | 可安装的模块 |
| --- | --- |
| 基础 | `Basic`（配置文件、任务链） |
| Bukkit 工具 | `BukkitUI`（箱子菜单）、`BukkitUtil`、`BukkitHook`（Vault、PlaceholderAPI 等）、`BukkitNavigation`（寻路）、`BukkitFakeOp`、`XSeries` |
| Bukkit NMS | `BukkitNMS`、`BukkitNMSUtil`、`BukkitNMSItemTag`、`BukkitNMSDataSerializer`、`BukkitNMSEntityAI` |
| Minecraft 通用 | `MinecraftChat`、`MinecraftEffect`、`I18n`、`CommandHelper`、`Kether`（脚本引擎）、`Metrics`（bStats）、`Porticus`（BungeeCord 通讯） |
| 数据库 | `Database`、`DatabasePlayer`、`DatabasePlayerRedis`、`AlkaidRedis`、`LettuceRedis`、`IOC`、`Ptc` |
| 脚本环境 | `JavaScript`、`Jexl` |
| 字节码 | `Incision` |

没有常量的模块直接写模块名，例如 `install("minecraft-multiblocks")`、`install("database-h2")`、`install("database-postgresql")`。

部分模块在仓库里有单独的说明：[`incision`](module/incision/README.md)、[`basic-submit-chain`](module/basic/basic-submit-chain/README.md)、[`bukkit-util`](module/bukkit/bukkit-util/README.md)、[`bukkit-nms-tag`](module/bukkit-nms/bukkit-nms-tag/README.md)、[`database-player`](module/database/database-player/README.md)、[`database-ioc`](module/database/database-ioc/README.md)、[`minecraft-multiblocks`](module/minecraft/minecraft-multiblocks/README.md)。

## 轻插件

轻插件不带启动器，也不带平台入口，由服务器上已经启动的 TabooLib 插件代为加载，可以在不重启服务端的情况下加载、重载和卸载。

在原有的 `taboolib` 块里加一行即可：

```kotlin
taboolib {
    light()
}
```

把构建出的 JAR 放进服务端根目录的 `light-plugins/`（目录需要自己创建）。服务器上至少要有一个普通的 TabooLib 插件，轻插件在它启用后加载，数据目录默认是 `plugins/<插件名>`。目录位置可以用 `-Dtaboolib.light-plugins=<路径>` 或 `env.properties` 里的 `file-light-plugins` 修改；数据根目录可以用 `-Dtaboolib.light-plugins-data=<路径|self|plugins>` 或 `env.properties` 里的 `file-light-plugins-data` 覆盖（配成 `self` 或 `light-plugins` 即可落到 `light-plugins/<插件名>`）。

## 运维指令

框架自带 `/taboo` 指令，权限为 `taboolib.dev`，默认仅 OP 可用。

| 指令 | 作用 |
| --- | --- |
| `/taboo dev list` | 列出正在使用共享运行时的插件，并标出当前宿主 |
| `/taboo dev reload <插件> [--force]` | 热重载普通插件，支持 Bukkit、BungeeCord、Velocity |
| `/taboo light list [容器]` | 列出已加载的轻插件 |
| `/taboo light load <jar> [容器]` | 加载轻插件 |
| `/taboo light reload <插件\|--all> [容器]` | 重载一个或全部轻插件 |
| `/taboo light unload <插件> [容器]` | 卸载轻插件 |

## 从 6.3 升级

构建脚本的写法没有变。把构建插件换成 `3.0.3`，把 `version { taboolib = ... }` 改成 6.5 的版本号；`env { install(...) }`、`description { ... }`、`relocate(...)`、`exclude(...)`、`taboo(...)`，以及 `taboolibMainTask`、`taboolibBuildApi`、`taboolibRefreshDependencies` 三个任务都照常使用。

需要留意的变化：

+ 框架不再被重定位进插件自己的包。`taboolib.*` 以原包名全服共享，Kotlin、协程等底层依赖统一位于 `taboolib.deps.*`。
+ `enableIsolatedClassloader` 和 `skipTabooLibRelocate` 已标记为过时。前者要求每个插件私有一份框架，与共享运行时矛盾；后者在 6.5 里无事可做，因为框架本来就不再改包名。写 `false` 只会出现过时警告，写 `true` 会让构建失败，删掉即可。原来用 `skipTabooLibRelocate` 发布库的，改用 `subproject = true`。
+ `skipKotlinRelocate` 和 `skipVersionFile` 仍然可用，但打出的插件需要你自己保证能运行。`skipKotlinRelocate = true` 让插件代码保持引用 `kotlin.*` 和 `kotlinx.coroutines.*`，不再指向共享的 `taboolib.deps.*`，启动器和平台入口不受影响；`skipVersionFile = true` 不写 `META-INF/taboolib/manifest.properties` 和 `env.properties`，6.5 的启动器和轻插件加载器都依赖前者。
+ 两个插件都升级到 6.5 后，可以[直接依赖对方的最终 JAR](#依赖其他插件)。已有发布流程仍可继续使用 `taboolibBuildApi`。
+ 同一台服务器上同系列的插件共用一份框架，启动时取其中最高的框架版本，Kotlin 和协程版本同理。
+ Kether 的动作、属性注册表全服共享。`@KetherParser`、`@KetherProperty` 的 `shared` 参数已标记为过时，保留它只是为了让旧代码继续编译，写不写效果都一样。
+ 插件级的状态都归属于各自的 `PluginContext`。在没有插件上下文的线程里调用框架 API 会抛出 `MissingPluginContextException`，而不是悄悄落到某个默认插件上。

## 架构

```mermaid
flowchart TB
    SERVER["服务端 ClassLoader"]
    DEPS["DepsLayer<br/>Kotlin / Coroutines / Reflex / ASM，位于 taboolib.deps.*"]
    CORE["CoreLayer<br/>全部 TabooLib 模块，原包名 taboolib.*"]
    P["各插件的 ClassLoader<br/>内嵌启动器 + 业务代码"]

    SERVER --> DEPS
    DEPS --> CORE
    P -. "taboolib.deps.*" .-> DEPS
    P -. "taboolib.*" .-> CORE
    P -. "其他类" .-> SERVER
```

插件内嵌的启动器读取 `META-INF/taboolib/manifest.properties`，预扫 `plugins/` 和 `light-plugins/` 下的同系列插件，取最高版本和模块并集，下载并挂载共享层，然后通过 `PlatformProvider` 为插件打开平台会话并推进生命周期：

`CONST → INIT → LOAD → ENABLE → ACTIVE → DISABLE`

完整的启动流程、类加载拓扑和清单字段见 [`common/common-core/README.md`](common/common-core/README.md)。

```
common/boot                  插件内嵌的启动器（纯 JDK 8）
common/common-core           全服共享的微内核与运行时装配
common/common-util           工具函数、内部事件总线、类扫描
common/common-platform-api   平台抽象：命令、事件、调度器、ProxyPlayer
common/common-legacy-api     旧版工具 API（taboolib.common5.*）
common/common-light-plugin   轻插件容器
common/common-dev            /taboo 指令与开发期热重载
module/                      功能模块（basic / bukkit / bukkit-nms / minecraft / database / script / incision）
platform/platform-*-entry    普通插件内嵌的平台入口；多平台同包共用一份 boot
platform/platform-*          服务端按清单下载的共享平台实现
verification/                架构约束、回归测试与真实服务端测试
```

## 参与开发

需要 JDK 21，使用仓库自带的 Gradle Wrapper。

```bash
# 编译全部模块和测试代码
./gradlew classes testClasses --continue

# 发布到本地 Maven 仓库
./gradlew publishToMavenLocal

# 架构约束与纯 JVM 回归
./gradlew :verification:test :verification:commonTest :verification:moduleTest

# 真实服务端测试
./gradlew :verification:liveTest -PmcTargets=paper-1.20.4
```

`liveTest` 会启动真实的服务端，需要先把对应核心放到 `.e2e/cache/<目标>.jar`（例如 `.e2e/cache/paper-1.20.4.jar`）。不传 `-PmcTargets` 时默认是 `paper-1.21.1`，另有 `-PprobeFilter` 和 `-PwithBot=false` 两个可选参数。

用本地构建联调插件时，在插件工程的 `repositories` 里加上 `mavenLocal()`，并在 `env` 里写 `repoTabooLib = project.repositories.mavenLocal().url.toString()`，让服务端运行时也从本地仓库取框架。

## 相关链接

+ [TabooLib 主页](https://tabooproject.org)
+ [TabooLib 文档](https://docs.tabooproject.org)
+ [TabooLib 构件仓库](https://repo.tabooproject.org)
+ [TabooLib 非官方文档 (枫溪文档)](https://taboolib.feishu.cn/wiki/Lzf8wFEsfiHclskCuGkctoUNn9b)

## 使用统计

![](https://bstats.org/signatures/bukkit/taboolib-6.svg)
