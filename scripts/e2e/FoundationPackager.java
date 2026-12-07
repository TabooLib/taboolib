import org.objectweb.asm.commons.Remapper;
import taboolib.loader.relocate.JarRelocator;
import taboolib.loader.relocate.PackageRemapper;

import javax.tools.JavaCompiler;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

/**
 * L4 真服多插件共享底座探针打包器：
 * 为真实 Paper / Spigot 服务端生成 3 个严格遵循 6.5/7.0 极薄入口壳规范的测试插件（插件 JAR 内 0 个 taboolib.* 类）：
 * - ProbeAlpha: 默认 standard bundle（仅声明 modules=platform-bukkit），校验生命周期、共享 CorePool 身份、
 *   basic-configuration / minecraft-i18n / bukkit-nms / XMaterial、异步调度上下文隔离、同名业务类隔离、双向无 depend IllegalAccess。
 * - ProbeBeta: 默认 standard bundle，与 Alpha 共存、同名类 com.probe.shared.Box 独立隔离、双向无 depend IllegalAccess、承载热重载后的宿主交接。
 * - ProbeGamma: bundle=minimal，验证 minimal 插件与 standard 插件同服共享同一 CorePool 共存。
 */
public final class FoundationPackager {

    public static void main(String[] args) throws Exception {
        if (args.length < 6) {
            throw new IllegalArgumentException("Usage: FoundationPackager <pluginsDir> <repoUrl> <tabooVersion> <tabooRoot> <compileClasspath> <apiVersion>");
        }
        Path pluginsDir = Paths.get(args[0]);
        String repoUrl = args[1];
        String tabooVersion = args[2];
        Path tabooRoot = Paths.get(args[3]);
        String cp = args[4];
        String apiVersion = args[5];
        Files.createDirectories(pluginsDir);

        buildProbeAlpha(pluginsDir, tabooRoot, cp, repoUrl, tabooVersion, apiVersion);
        buildProbeBeta(pluginsDir, tabooRoot, cp, repoUrl, tabooVersion, apiVersion);
        buildProbeGamma(pluginsDir, tabooRoot, cp, repoUrl, tabooVersion, apiVersion);
        buildNativeLightPlugins(pluginsDir, tabooRoot, cp, repoUrl, tabooVersion, apiVersion);
        System.out.println("[FoundationPackager] Built ProbeAlpha, ProbeBeta, ProbeGamma + standard-JAR light-plugins (economy->shop, quest) in " + pluginsDir.getParent());
    }

    private static void buildProbeAlpha(
            Path pluginsDir, Path tabooRoot, String cp, String repoUrl, String tabooVersion, String apiVersion
    ) throws Exception {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("com/probe/shared/Box.java",
                "package com.probe.shared;\n"
                        + "public final class Box {\n"
                        + "    public static String tag() { return \"alpha-box\"; }\n"
                        + "}\n");
        sources.put("com/probe/alpha/AlphaApi.java",
                "package com.probe.alpha;\n"
                        + "public final class AlphaApi {\n"
                        + "    public static String who() { return \"ProbeAlpha\"; }\n"
                        + "}\n");
        sources.put("com/probe/alpha/AlphaProbe.java",
                "package com.probe.alpha;\n"
                        + "import taboolib.common.LifeCycle;\n"
                        + "import taboolib.common.TabooLib;\n"
                        + "import taboolib.common.platform.Awake;\n"
                        + "import taboolib.common.platform.function.ExecutorKt;\n"
                        + "import taboolib.common.platform.function.IOKt;\n"
                        + "import taboolib.library.xseries.XMaterial;\n"
                        + "import taboolib.module.configuration.Configuration;\n"
                        + "import taboolib.module.configuration.Type;\n"
                        + "import taboolib.module.nms.MinecraftVersion;\n"
                        + "public final class AlphaProbe {\n"
                        + "    @Awake(LifeCycle.LOAD)\n"
                        + "    public static void onLoad() {\n"
                        + "        System.out.println(\"[FOUNDATION_PROBE] LOAD plugin=ProbeAlpha\");\n"
                        + "    }\n"
                        + "    @Awake(LifeCycle.ENABLE)\n"
                        + "    public static void onEnable() {\n"
                        + "        int coreCl = System.identityHashCode(TabooLib.class.getClassLoader());\n"
                        + "        int coreCls = System.identityHashCode(TabooLib.class);\n"
                        + "        String selfId = TabooLib.activeContext().getPluginId();\n"
                        + "        String box = com.probe.shared.Box.tag();\n"
                        + "        String mat = XMaterial.DIAMOND_SWORD.name();\n"
                        + "        int mcVer = MinecraftVersion.INSTANCE.getVersionId();\n"
                        + "        Configuration cfg = Configuration.Companion.loadFromString(\"answer: 42\\n\", Type.YAML, true);\n"
                        + "        int cfgVal = cfg.getInt(\"answer\", -1);\n"
                        + "        String dataDir = IOKt.getDataFolder(TabooLib.activeContext()).getName();\n"
                        + "        String peerWho = \"NONE\";\n"
                        + "        try {\n"
                        + "            Class<?> peer = Class.forName(\"com.probe.beta.BetaApi\", true, AlphaProbe.class.getClassLoader());\n"
                        + "            peerWho = String.valueOf(peer.getMethod(\"who\").invoke(null));\n"
                        + "        } catch (Throwable t) {\n"
                        + "            peerWho = \"ERR:\" + t.getClass().getSimpleName();\n"
                        + "        }\n"
                        + "        System.out.println(\"[FOUNDATION_PROBE] ENABLE plugin=ProbeAlpha self=\" + selfId\n"
                        + "                + \" coreCl=\" + coreCl + \" coreCls=\" + coreCls\n"
                        + "                + \" box=\" + box + \" mat=\" + mat + \" mcVer=\" + mcVer\n"
                        + "                + \" cfg=\" + cfgVal + \" dataDir=\" + dataDir + \" peer=\" + peerWho);\n"
                        + "        ExecutorKt.submit(false, true, 0L, 0L, task -> {\n"
                        + "            String asyncId = TabooLib.activeContext().getPluginId();\n"
                        + "            System.out.println(\"[FOUNDATION_PROBE] ASYNC plugin=ProbeAlpha ctx=\" + asyncId);\n"
                        + "            return kotlin.Unit.INSTANCE;\n"
                        + "        }, TabooLib.activeContext());\n"
                        + "    }\n"
                        + "    @Awake(LifeCycle.ACTIVE)\n"
                        + "    public static void onActive() {\n"
                        + "        System.out.println(\"[FOUNDATION_PROBE] ACTIVE plugin=ProbeAlpha ctx=\" + TabooLib.activeContext().getPluginId());\n"
                        + "    }\n"
                        + "    @Awake(LifeCycle.DISABLE)\n"
                        + "    public static void onDisable() {\n"
                        + "        System.out.println(\"[FOUNDATION_PROBE] DISABLE plugin=ProbeAlpha ctx=\" + TabooLib.activeContext().getPluginId());\n"
                        + "    }\n"
                        + "}\n");
        String alphaModules = "platform-bukkit,basic-configuration,minecraft-chat,minecraft-i18n,bukkit-util,bukkit-nms,bukkit-nms-stable,bukkit-ui";
        Map<String, String> resources = Collections.singletonMap("lang/zh_CN.yml", "probe-hello: 'alpha-zh'\n");
        buildSharedPlugin(pluginsDir, tabooRoot, cp, repoUrl, tabooVersion, apiVersion,
                "ProbeAlpha", "com.probe.alpha", alphaModules, sources, resources);
    }

    private static void buildProbeBeta(
            Path pluginsDir, Path tabooRoot, String cp, String repoUrl, String tabooVersion, String apiVersion
    ) throws Exception {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("com/probe/shared/Box.java",
                "package com.probe.shared;\n"
                        + "public final class Box {\n"
                        + "    public static String tag() { return \"beta-box\"; }\n"
                        + "}\n");
        sources.put("com/probe/beta/BetaApi.java",
                "package com.probe.beta;\n"
                        + "public final class BetaApi {\n"
                        + "    public static String who() { return \"ProbeBeta\"; }\n"
                        + "}\n");
        sources.put("com/probe/beta/BetaProbe.java",
                "package com.probe.beta;\n"
                        + "import taboolib.common.LifeCycle;\n"
                        + "import taboolib.common.TabooLib;\n"
                        + "import taboolib.common.platform.Awake;\n"
                        + "import taboolib.common.platform.function.ExecutorKt;\n"
                        + "import taboolib.common.platform.function.IOKt;\n"
                        + "public final class BetaProbe {\n"
                        + "    @Awake(LifeCycle.LOAD)\n"
                        + "    public static void onLoad() {\n"
                        + "        System.out.println(\"[FOUNDATION_PROBE] LOAD plugin=ProbeBeta\");\n"
                        + "    }\n"
                        + "    @Awake(LifeCycle.ENABLE)\n"
                        + "    public static void onEnable() {\n"
                        + "        int coreCl = System.identityHashCode(TabooLib.class.getClassLoader());\n"
                        + "        int coreCls = System.identityHashCode(TabooLib.class);\n"
                        + "        String selfId = TabooLib.activeContext().getPluginId();\n"
                        + "        String box = com.probe.shared.Box.tag();\n"
                        + "        String dataDir = IOKt.getDataFolder(TabooLib.activeContext()).getName();\n"
                        + "        String peerWho = \"NONE\";\n"
                        + "        try {\n"
                        + "            Class<?> peer = Class.forName(\"com.probe.alpha.AlphaApi\", true, BetaProbe.class.getClassLoader());\n"
                        + "            peerWho = String.valueOf(peer.getMethod(\"who\").invoke(null));\n"
                        + "        } catch (Throwable t) {\n"
                        + "            peerWho = \"ERR:\" + t.getClass().getSimpleName();\n"
                        + "        }\n"
                        + "        System.out.println(\"[FOUNDATION_PROBE] ENABLE plugin=ProbeBeta self=\" + selfId\n"
                        + "                + \" coreCl=\" + coreCl + \" coreCls=\" + coreCls\n"
                        + "                + \" box=\" + box + \" dataDir=\" + dataDir + \" peer=\" + peerWho);\n"
                        + "        ExecutorKt.submit(false, true, 0L, 0L, task -> {\n"
                        + "            System.out.println(\"[FOUNDATION_PROBE] ASYNC plugin=ProbeBeta ctx=\" + TabooLib.activeContext().getPluginId());\n"
                        + "            return kotlin.Unit.INSTANCE;\n"
                        + "        }, TabooLib.activeContext());\n"
                        + "    }\n"
                        + "    @Awake(LifeCycle.ACTIVE)\n"
                        + "    public static void onActive() {\n"
                        + "        System.out.println(\"[FOUNDATION_PROBE] ACTIVE plugin=ProbeBeta ctx=\" + TabooLib.activeContext().getPluginId());\n"
                        + "    }\n"
                        + "    @Awake(LifeCycle.DISABLE)\n"
                        + "    public static void onDisable() {\n"
                        + "        System.out.println(\"[FOUNDATION_PROBE] DISABLE plugin=ProbeBeta ctx=\" + TabooLib.activeContext().getPluginId());\n"
                        + "    }\n"
                        + "}\n");
        Map<String, String> resources = Collections.singletonMap("lang/zh_CN.yml", "probe-hello: 'beta-zh'\n");
        buildSharedPlugin(pluginsDir, tabooRoot, cp, repoUrl, tabooVersion, apiVersion,
                "ProbeBeta", "com.probe.beta", "platform-bukkit,basic-configuration,minecraft-chat,minecraft-i18n,bukkit-util", sources, resources);
    }

    private static void buildProbeGamma(
            Path pluginsDir, Path tabooRoot, String cp, String repoUrl, String tabooVersion, String apiVersion
    ) throws Exception {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("com/probe/gamma/GammaProbe.java",
                "package com.probe.gamma;\n"
                        + "import taboolib.common.LifeCycle;\n"
                        + "import taboolib.common.TabooLib;\n"
                        + "import taboolib.common.platform.Awake;\n"
                        + "public final class GammaProbe {\n"
                        + "    @Awake(LifeCycle.LOAD)\n"
                        + "    public static void onLoad() {\n"
                        + "        System.out.println(\"[FOUNDATION_PROBE] LOAD plugin=ProbeGamma\");\n"
                        + "    }\n"
                        + "    @Awake(LifeCycle.ENABLE)\n"
                        + "    public static void onEnable() {\n"
                        + "        int coreCl = System.identityHashCode(TabooLib.class.getClassLoader());\n"
                        + "        int coreCls = System.identityHashCode(TabooLib.class);\n"
                        + "        System.out.println(\"[FOUNDATION_PROBE] ENABLE plugin=ProbeGamma self=\" + TabooLib.activeContext().getPluginId()\n"
                        + "                + \" coreCl=\" + coreCl + \" coreCls=\" + coreCls);\n"
                        + "    }\n"
                        + "    @Awake(LifeCycle.ACTIVE)\n"
                        + "    public static void onActive() {\n"
                        + "        System.out.println(\"[FOUNDATION_PROBE] ACTIVE plugin=ProbeGamma ctx=\" + TabooLib.activeContext().getPluginId());\n"
                        + "    }\n"
                        + "    @Awake(LifeCycle.DISABLE)\n"
                        + "    public static void onDisable() {\n"
                        + "        System.out.println(\"[FOUNDATION_PROBE] DISABLE plugin=ProbeGamma ctx=\" + TabooLib.activeContext().getPluginId());\n"
                        + "    }\n"
                        + "}\n");
        buildSharedPlugin(pluginsDir, tabooRoot, cp, repoUrl, tabooVersion, apiVersion,
                "ProbeGamma", "com.probe.gamma", "platform-bukkit", sources, Collections.emptyMap());
    }

    private static void buildNativeLightPlugins(
            Path pluginsDir, Path tabooRoot, String cp, String repoUrl, String tabooVersion, String apiVersion
    ) throws Exception {
        // 同一份标准 TabooLib Bukkit 插件 JAR（含 plugin.yml + manifest.properties + <pkg>.boot.BukkitPlugin 极薄壳），
        // 无需任何私有配置文件，直接放进 <serverDir>/light-plugins/ 即自动以轻插件运行！
        Path lightDir = pluginsDir.getParent().resolve("light-plugins");
        Files.createDirectories(lightDir);

        // 1. 标准 Bukkit 插件 JAR: economy.jar（直接复用 buildSharedPlugin 打包）
        Map<String, String> econSrc = new LinkedHashMap<>();
        econSrc.put("com/probe/light/economy/EconomyService.java",
                "package com.probe.light.economy;\n"
                        + "import taboolib.common.LifeCycle;\n"
                        + "import taboolib.common.TabooLib;\n"
                        + "import taboolib.common.platform.Awake;\n"
                        + "public final class EconomyService {\n"
                        + "    public static String currency() { return \"GOLD\"; }\n"
                        + "    @Awake(LifeCycle.ENABLE)\n"
                        + "    public static void onEnable() {\n"
                        + "        String carrier = TabooLib.activeContext().getParent().getPluginId();\n"
                        + "        System.out.println(\"[LIGHT_PROBE] ENABLE id=\" + TabooLib.activeContext().getPluginId()\n"
                        + "                + \" carrier=\" + carrier + \" currency=\" + currency());\n"
                        + "    }\n"
                        + "    @Awake(LifeCycle.DISABLE)\n"
                        + "    public static void onDisable() {\n"
                        + "        System.out.println(\"[LIGHT_PROBE] DISABLE id=\" + TabooLib.activeContext().getPluginId());\n"
                        + "    }\n"
                        + "}\n");
        buildSharedPlugin(lightDir, tabooRoot, cp, repoUrl, tabooVersion, apiVersion,
                "economy", "com.probe.light.economy", "platform-bukkit", econSrc, Collections.emptyMap(), Collections.emptyList());

        // 2. 标准 Bukkit 插件 JAR: shop.jar（plugin.yml 同时声明外部 Bukkit 前置 ProbeBeta + 同目录轻插件前置 economy！）
        Path econJar = lightDir.resolve("economy.jar");
        String shopCp = econJar.toAbsolutePath() + File.pathSeparator + cp;
        Map<String, String> shopSrc = new LinkedHashMap<>();
        shopSrc.put("com/probe/light/shop/ShopLight.java",
                "package com.probe.light.shop;\n"
                        + "import com.probe.light.economy.EconomyService;\n"
                        + "import taboolib.common.LifeCycle;\n"
                        + "import taboolib.common.TabooLib;\n"
                        + "import taboolib.common.platform.Awake;\n"
                        + "import taboolib.common.platform.function.IOKt;\n"
                        + "import taboolib.module.configuration.Configuration;\n"
                        + "import java.io.File;\n"
                        + "public final class ShopLight {\n"
                        + "    @Awake(LifeCycle.ENABLE)\n"
                        + "    public static void onEnable() {\n"
                        + "        String id = TabooLib.activeContext().getPluginId();\n"
                        + "        String carrier = TabooLib.activeContext().getParent().getPluginId();\n"
                        + "        File cfgFile = IOKt.releaseResourceFile(\"config.yml\", true, \"config.yml\", TabooLib.activeContext());\n"
                        + "        int price = Configuration.Companion.loadFromFile(cfgFile, null, true).getInt(\"price\", -1);\n"
                        + "        System.out.println(\"[LIGHT_PROBE] ENABLE id=\" + id + \" carrier=\" + carrier\n"
                        + "                + \" currency=\" + EconomyService.currency() + \" price=\" + price);\n"
                        + "    }\n"
                        + "    @Awake(LifeCycle.ACTIVE)\n"
                        + "    public static void onActive() {\n"
                        + "        System.out.println(\"[LIGHT_PROBE] ACTIVE id=\" + TabooLib.activeContext().getPluginId());\n"
                        + "    }\n"
                        + "    @Awake(LifeCycle.DISABLE)\n"
                        + "    public static void onDisable() {\n"
                        + "        System.out.println(\"[LIGHT_PROBE] DISABLE id=\" + TabooLib.activeContext().getPluginId());\n"
                        + "    }\n"
                        + "}\n");
        buildSharedPlugin(lightDir, tabooRoot, shopCp, repoUrl, tabooVersion, apiVersion,
                "shop", "com.probe.light.shop", "platform-bukkit,basic-configuration", shopSrc,
                Collections.singletonMap("config.yml", "price: 100\n"), Arrays.asList("ProbeBeta", "economy"));

        // 3. 零配置纯业务裸 JAR: quest.jar（无 plugin.yml 无 manifest.properties，验证兜底与兄弟隔离）
        Map<String, String> questSrc = new LinkedHashMap<>();
        questSrc.put("com/probe/light/quest/QuestLight.java",
                "package com.probe.light.quest;\n"
                        + "import taboolib.common.LifeCycle;\n"
                        + "import taboolib.common.TabooLib;\n"
                        + "import taboolib.common.platform.Awake;\n"
                        + "public final class QuestLight {\n"
                        + "    @Awake(LifeCycle.ENABLE)\n"
                        + "    public static void onEnable() {\n"
                        + "        boolean isolated = false;\n"
                        + "        try {\n"
                        + "            Class.forName(\"com.probe.light.economy.EconomyService\", false, QuestLight.class.getClassLoader());\n"
                        + "        } catch (ClassNotFoundException expected) {\n"
                        + "            isolated = true;\n"
                        + "        }\n"
                        + "        String carrier = TabooLib.activeContext().getParent().getPluginId();\n"
                        + "        System.out.println(\"[LIGHT_PROBE] ENABLE id=\" + TabooLib.activeContext().getPluginId()\n"
                        + "                + \" carrier=\" + carrier + \" isolated=\" + isolated);\n"
                        + "    }\n"
                        + "    @Awake(LifeCycle.DISABLE)\n"
                        + "    public static void onDisable() {\n"
                        + "        System.out.println(\"[LIGHT_PROBE] DISABLE id=\" + TabooLib.activeContext().getPluginId());\n"
                        + "    }\n"
                        + "}\n");
        buildLightJar(lightDir.resolve("quest.jar"), questSrc, Collections.emptyMap(), cp);

        // 4. 真实 Paper 1.21.1 NMS 实战轻插件: nmsprobe.jar（标准 Bukkit 插件 JAR，含 nmsProxy + @NMSProxy .bin + bukkit-nms-tag + ProtocolHandler）
        buildNmsProbeLightPlugin(lightDir, tabooRoot, cp, repoUrl, tabooVersion, apiVersion);
    }

    private static void buildNmsProbeLightPlugin(
            Path lightDir, Path tabooRoot, String cp, String repoUrl, String tabooVersion, String apiVersion
    ) throws Exception {
        Path work = Files.createTempDirectory("tb-nms-probe-");
        try {
            // 仅在编译期使用的旧版 OBC (v1_20_R3) + Spigot NMS (v1_16_R3 / NBTTagCompound) 桩类，绝不打入最终 JAR
            Path stubSrc = work.resolve("stub-src");
            Path stubCls = work.resolve("stub-cls");
            Files.createDirectories(stubCls);
            Map<String, String> stubs = new LinkedHashMap<>();
            stubs.put("net/minecraft/nbt/NBTBase.java",
                    "package net.minecraft.nbt;\npublic interface NBTBase {}\n");
            stubs.put("net/minecraft/nbt/NBTTagString.java",
                    "package net.minecraft.nbt;\npublic class NBTTagString implements NBTBase {\n"
                            + "    public static NBTTagString valueOf(String s) { return null; }\n}\n");
            stubs.put("net/minecraft/nbt/NBTTagCompound.java",
                    "package net.minecraft.nbt;\npublic class NBTTagCompound implements NBTBase {\n"
                            + "    public NBTBase put(String key, NBTBase value) { return null; }\n"
                            + "    public String getString(String key) { return null; }\n}\n");
            stubs.put("net/minecraft/world/item/ItemStack.java",
                    "package net.minecraft.world.item;\npublic class ItemStack {}\n");
            stubs.put("net/minecraft/server/v1_16_R3/MinecraftServer.java",
                    "package net.minecraft.server.v1_16_R3;\npublic class MinecraftServer {\n"
                            + "    public String getServerVersion() { return null; }\n}\n");
            stubs.put("net/minecraft/server/dedicated/DedicatedServer.java",
                    "package net.minecraft.server.dedicated;\n"
                            + "import net.minecraft.server.v1_16_R3.MinecraftServer;\n"
                            + "public class DedicatedServer extends MinecraftServer {}\n");
            stubs.put("org/bukkit/craftbukkit/v1_20_R3/CraftServer.java",
                    "package org.bukkit.craftbukkit.v1_20_R3;\n"
                            + "import net.minecraft.server.dedicated.DedicatedServer;\n"
                            + "public class CraftServer {\n"
                            + "    public DedicatedServer getServer() { return null; }\n}\n");
            stubs.put("org/bukkit/craftbukkit/v1_20_R3/inventory/CraftItemStack.java",
                    "package org.bukkit.craftbukkit.v1_20_R3.inventory;\n"
                            + "public class CraftItemStack {\n"
                            + "    public static net.minecraft.world.item.ItemStack asNMSCopy(org.bukkit.inventory.ItemStack item) { return null; }\n"
                            + "    public static org.bukkit.inventory.ItemStack asBukkitCopy(net.minecraft.world.item.ItemStack item) { return null; }\n}\n");
            List<Path> stubFiles = new ArrayList<>();
            for (Map.Entry<String, String> e : stubs.entrySet()) {
                Path f = stubSrc.resolve(e.getKey());
                Files.createDirectories(f.getParent());
                Files.write(f, e.getValue().getBytes(StandardCharsets.UTF_8));
                stubFiles.add(f);
            }
            compile(stubFiles, stubCls, cp);
            String stubCp = stubCls.toAbsolutePath() + File.pathSeparator + cp;

            // 单独编译 @NMSProxy (.bin) 类：绝不作为普通 .class 放入 JAR，仅打包进 META-INF/taboolib/nms-proxy/*.bin
            Path binSrc = work.resolve("bin-src");
            Path binCls = work.resolve("bin-cls");
            Files.createDirectories(binCls);
            Path binJava = binSrc.resolve("com/probe/light/nms/BinNmsAccess.java");
            Files.createDirectories(binJava.getParent());
            Files.write(binJava, (
                    "package com.probe.light.nms;\n"
                            + "import net.minecraft.nbt.NBTTagCompound;\n"
                            + "import net.minecraft.nbt.NBTTagString;\n"
                            + "import org.bukkit.Material;\n"
                            + "import org.bukkit.craftbukkit.v1_20_R3.inventory.CraftItemStack;\n"
                            + "import org.bukkit.inventory.ItemStack;\n"
                            + "import taboolib.module.nms.NMSProxy;\n"
                            + "@NMSProxy\n"
                            + "public final class BinNmsAccess {\n"
                            + "    public String run() {\n"
                            + "        net.minecraft.world.item.ItemStack nms = CraftItemStack.asNMSCopy(new ItemStack(Material.GOLD_INGOT, 3));\n"
                            + "        ItemStack back = CraftItemStack.asBukkitCopy(nms);\n"
                            + "        NBTTagCompound tag = new NBTTagCompound();\n"
                            + "        tag.put(\"k\", NBTTagString.valueOf(\"bin-ok\"));\n"
                            + "        return \"CraftItemStack->\" + back.getType().name() + \":\" + back.getAmount() + \"|nbt=\" + tag.getString(\"k\");\n"
                            + "    }\n"
                            + "}\n"
            ).getBytes(StandardCharsets.UTF_8));
            compile(Collections.singletonList(binJava), binCls, stubCp);
            byte[] binBytes = Files.readAllBytes(binCls.resolve("com/probe/light/nms/BinNmsAccess.class"));

            // 业务类：旧版 nmsProxy<ProbeNms>() + 新版 @NMSProxy (.bin) + bukkit-nms-tag ItemTag + ProtocolHandler PacketSendEvent
            Map<String, String> src = new LinkedHashMap<>();
            src.put("com/probe/light/nms/ProbeNms.java",
                    "package com.probe.light.nms;\n"
                            + "public abstract class ProbeNms {\n"
                            + "    public abstract String runRealNms();\n"
                            + "}\n");
            src.put("com/probe/light/nms/ProbeNmsImpl.java",
                    "package com.probe.light.nms;\n"
                            + "import net.minecraft.nbt.NBTTagCompound;\n"
                            + "import net.minecraft.nbt.NBTTagString;\n"
                            + "import org.bukkit.Bukkit;\n"
                            + "import org.bukkit.Material;\n"
                            + "import org.bukkit.craftbukkit.v1_20_R3.CraftServer;\n"
                            + "import org.bukkit.craftbukkit.v1_20_R3.inventory.CraftItemStack;\n"
                            + "import org.bukkit.inventory.ItemStack;\n"
                            + "public final class ProbeNmsImpl extends ProbeNms {\n"
                            + "    @Override\n"
                            + "    public String runRealNms() {\n"
                            + "        net.minecraft.world.item.ItemStack nms = CraftItemStack.asNMSCopy(new ItemStack(Material.DIAMOND_SWORD, 7));\n"
                            + "        ItemStack back = CraftItemStack.asBukkitCopy(nms);\n"
                            + "        NBTTagCompound tag = new NBTTagCompound();\n"
                            + "        tag.put(\"k\", NBTTagString.valueOf(\"proxy-ok\"));\n"
                            + "        String ver = ((CraftServer) Bukkit.getServer()).getServer().getServerVersion();\n"
                            + "        return \"CraftItemStack->\" + back.getType().name() + \":\" + back.getAmount()\n"
                            + "                + \"|nbt=\" + tag.getString(\"k\") + \"|ver=\" + ver;\n"
                            + "    }\n"
                            + "}\n");
            src.put("com/probe/light/nms/NmsProbeLight.java",
                    "package com.probe.light.nms;\n"
                            + "import org.bukkit.Material;\n"
                            + "import org.bukkit.inventory.ItemStack;\n"
                            + "import taboolib.common.LifeCycle;\n"
                            + "import taboolib.common.TabooLib;\n"
                            + "import taboolib.common.platform.Awake;\n"
                            + "import taboolib.common.platform.event.SubscribeEvent;\n"
                            + "import taboolib.module.nms.ItemTag;\n"
                            + "import taboolib.module.nms.ItemTagData;\n"
                            + "import taboolib.module.nms.MinecraftServerUtilKt;\n"
                            + "import taboolib.module.nms.NMSItemTagKt;\n"
                            + "import taboolib.module.nms.PacketSendEvent;\n"
                            + "import taboolib.module.nms.ProtocolHandler;\n"
                            + "public final class NmsProbeLight {\n"
                            + "    @SubscribeEvent\n"
                            + "    public static void onPacketSend(PacketSendEvent e) {\n"
                            + "        // 注册真实发包监听器，验证事件总线挂载与卸载清理\n"
                            + "    }\n"
                            + "    @Awake(LifeCycle.ENABLE)\n"
                            + "    public static void onEnable() {\n"
                            + "        String carrier = TabooLib.activeContext().getParent().getPluginId();\n"
                            + "        ProbeNms proxy = MinecraftServerUtilKt.nmsProxy(ProbeNms.class, \"{name}Impl\", new Object[0]);\n"
                            + "        String proxyOut = proxy.runRealNms();\n"
                            + "        String binOut = new BinNmsAccess().run();\n"
                            + "        ItemStack sword = new ItemStack(Material.NETHERITE_SWORD);\n"
                            + "        ItemTag tag = NMSItemTagKt.getItemTag(sword, true);\n"
                            + "        tag.put(\"light_key\", new ItemTagData(\"light_tag_121\"));\n"
                            + "        ItemStack tagged = NMSItemTagKt.setItemTag(sword, tag, true);\n"
                            + "        String tagOut = NMSItemTagKt.getItemTag(tagged, true).get(\"light_key\").asString();\n"
                            + "        boolean injected = ProtocolHandler.INSTANCE.isInjected();\n"
                            + "        Object protoHost = ProtocolHandler.INSTANCE.getHostPluginId();\n"
                            + "        System.out.println(\"[LIGHT_NMS_PROBE] OK id=\" + TabooLib.activeContext().getPluginId()\n"
                            + "                + \" carrier=\" + carrier\n"
                            + "                + \" proxy=\" + proxyOut\n"
                            + "                + \" bin=\" + binOut\n"
                            + "                + \" tag=\" + tagOut\n"
                            + "                + \" injected=\" + injected\n"
                            + "                + \" protoHost=\" + protoHost);\n"
                            + "    }\n"
                            + "    @Awake(LifeCycle.DISABLE)\n"
                            + "    public static void onDisable() {\n"
                            + "        System.out.println(\"[LIGHT_NMS_PROBE] DISABLE id=\" + TabooLib.activeContext().getPluginId());\n"
                            + "    }\n"
                            + "}\n");

            Map<String, byte[]> binaryRes = new LinkedHashMap<>();
            binaryRes.put("META-INF/taboolib/nms-proxy/index",
                    "com.probe.light.nms.BinNmsAccess\n".getBytes(StandardCharsets.UTF_8));
            binaryRes.put("META-INF/taboolib/nms-proxy/com/probe/light/nms/BinNmsAccess.bin", binBytes);

            String nmsProbeCp = binCls.toAbsolutePath() + File.pathSeparator + stubCp;
            buildSharedPlugin(lightDir, tabooRoot, nmsProbeCp, repoUrl, tabooVersion, apiVersion,
                    "nmsprobe", "com.probe.light.nms", "platform-bukkit,bukkit-nms,bukkit-nms-tag,bukkit-nms-tag-modern",
                    src, Collections.emptyMap(), Collections.emptyList(), binaryRes);
        } finally {
            deleteRec(work);
        }
    }

    private static void buildLightJar(Path outJar, Map<String, String> sources, Map<String, String> resources, String cp) throws Exception {
        Path work = Files.createTempDirectory("tb-addon-pack-");
        try {
            Path srcRoot = work.resolve("src");
            Path clsRoot = work.resolve("cls");
            Files.createDirectories(clsRoot);
            List<Path> javaFiles = new ArrayList<>();
            for (Map.Entry<String, String> e : sources.entrySet()) {
                Path f = srcRoot.resolve(e.getKey());
                Files.createDirectories(f.getParent());
                Files.write(f, e.getValue().getBytes(StandardCharsets.UTF_8));
                javaFiles.add(f);
            }
            compile(javaFiles, clsRoot, cp);
            Path rawJar = work.resolve("raw-addon.jar");
            try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(rawJar))) {
                addDir(jos, new HashSet<>(), clsRoot, clsRoot);
            }
            Path relocJar = work.resolve("reloc-addon.jar");
            JarRelocator.remapJar(rawJar.toFile(), relocJar.toFile(), PackageRemapper.forDeps());
            Set<String> seen = new HashSet<>();
            try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(outJar))) {
                for (Map.Entry<String, String> res : resources.entrySet()) {
                    writeEntry(jos, seen, res.getKey(), res.getValue().getBytes(StandardCharsets.UTF_8));
                }
                copyJar(relocJar, jos, seen);
            }
            appendTabooLibIndex(outJar.toFile());
        } finally {
            deleteRec(work);
        }
    }

    private static void buildSharedPlugin(
            Path pluginsDir, Path tabooRoot, String cp, String repoUrl, String tabooVersion, String apiVersion,
            String pluginId, String pluginPkg, String modules,
            Map<String, String> sources, Map<String, String> resources
    ) throws Exception {
        buildSharedPlugin(pluginsDir, tabooRoot, cp, repoUrl, tabooVersion, apiVersion,
                pluginId, pluginPkg, modules, sources, resources, Collections.emptyList());
    }

    private static void buildSharedPlugin(
            Path pluginsDir, Path tabooRoot, String cp, String repoUrl, String tabooVersion, String apiVersion,
            String pluginId, String pluginPkg, String modules,
            Map<String, String> sources, Map<String, String> resources, List<String> depends
    ) throws Exception {
        buildSharedPlugin(pluginsDir, tabooRoot, cp, repoUrl, tabooVersion, apiVersion,
                pluginId, pluginPkg, modules, sources, resources, depends, Collections.emptyMap());
    }

    private static void buildSharedPlugin(
            Path pluginsDir, Path tabooRoot, String cp, String repoUrl, String tabooVersion, String apiVersion,
            String pluginId, String pluginPkg, String modules,
            Map<String, String> sources, Map<String, String> resources, List<String> depends,
            Map<String, byte[]> binaryResources
    ) throws Exception {
        Path work = pluginsDir.resolve(".work-" + pluginId);
        Files.createDirectories(work);
        try {
            Path bootJar = tabooRoot.resolve("common/boot/build/libs/boot-" + tabooVersion + ".jar");
            Path bukkitClasses = tabooRoot.resolve("platform/platform-bukkit-entry/build/classes/java/main");

            // 1. 打包并重定位极薄启动壳至 <pluginPkg>.boot.*（零 taboolib/* 残留）
            Path rawShell = work.resolve("raw-shell.jar");
            try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(rawShell))) {
                Set<String> seen = new HashSet<>();
                copyJar(bootJar, jos, seen);
                for (String c : new String[]{"taboolib/platform/BukkitPlugin.class", "taboolib/platform/BukkitPlugin$Bridge.class"}) {
                    writeEntry(jos, seen, c, Files.readAllBytes(bukkitClasses.resolve(c)));
                }
            }
            String bootPkg = pluginPkg + ".boot";
            String bootSlash = bootPkg.replace('.', '/');
            Path relocShell = work.resolve("reloc-shell.jar");
            JarRelocator.remapJar(rawShell.toFile(), relocShell.toFile(), new Remapper() {
                @Override
                public String map(String n) {
                    if (n.startsWith("taboolib/boot/")) return bootSlash + "/" + n.substring("taboolib/boot/".length());
                    if (n.equals("taboolib/platform/BukkitPlugin")) return bootSlash + "/BukkitPlugin";
                    if (n.startsWith("taboolib/platform/BukkitPlugin$")) return bootSlash + "/BukkitPlugin" + n.substring("taboolib/platform/BukkitPlugin".length());
                    return n;
                }
            });

            // 2. 编译插件业务类（Java 8 字节码）并用生产 PackageRemapper.forDeps 重定位 kotlin.* 等底座包
            Path srcRoot = work.resolve("src");
            Path clsRoot = work.resolve("cls");
            Files.createDirectories(srcRoot);
            Files.createDirectories(clsRoot);
            List<Path> javaFiles = new ArrayList<>();
            for (Map.Entry<String, String> e : sources.entrySet()) {
                Path f = srcRoot.resolve(e.getKey());
                Files.createDirectories(f.getParent());
                Files.write(f, e.getValue().getBytes(StandardCharsets.UTF_8));
                javaFiles.add(f);
            }
            compile(javaFiles, clsRoot, cp);

            Path rawBiz = work.resolve("raw-biz.jar");
            try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(rawBiz))) {
                addDir(jos, new HashSet<>(), clsRoot, clsRoot);
            }
            Path relocBiz = work.resolve("reloc-biz.jar");
            JarRelocator.remapJar(rawBiz.toFile(), relocBiz.toFile(), PackageRemapper.forDeps());

            // 3. 拼装最终插件 JAR（含 plugin.yml / manifest.properties / env.properties）
            Path outJar = pluginsDir.resolve(pluginId + ".jar");
            Set<String> seen = new HashSet<>();
            try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(outJar))) {
                StringBuilder yml = new StringBuilder();
                yml.append("name: ").append(pluginId).append('\n');
                yml.append("version: 1.0.0\n");
                yml.append("main: ").append(bootPkg).append(".BukkitPlugin\n");
                if (apiVersion != null && !apiVersion.isEmpty()) {
                    yml.append("api-version: '").append(apiVersion).append("'\n");
                }
                if (depends != null && !depends.isEmpty()) {
                    yml.append("depend: [").append(String.join(", ", depends)).append("]\n");
                }
                writeEntry(jos, seen, "plugin.yml", yml.toString().getBytes(StandardCharsets.UTF_8));

                String manifest =
                        "runtime-mode=shared\n"
                                + "series=6.5\n"
                                + "version=" + tabooVersion + "\n"
                                + "kotlin=1.8.22\n"
                                + "kotlin-coroutines=1.7.3\n"
                                + "plugin-id=" + pluginId + "\n"
                                + "plugin-package=" + pluginPkg + "\n"
                                + "modules=" + modules + "\n";
                writeEntry(jos, seen, "META-INF/taboolib/manifest.properties", manifest.getBytes(StandardCharsets.UTF_8));

                String env =
                        "debug=false\n"
                                + "repo-central=" + repoUrl + "\n"
                                + "repo-taboolib=" + repoUrl + "\n"
                                + "disable-when-primitive-loader-error=true\n";
                writeEntry(jos, seen, "META-INF/taboolib/env.properties", env.getBytes(StandardCharsets.UTF_8));

                for (Map.Entry<String, String> res : resources.entrySet()) {
                    writeEntry(jos, seen, res.getKey(), res.getValue().getBytes(StandardCharsets.UTF_8));
                }
                for (Map.Entry<String, byte[]> res : binaryResources.entrySet()) {
                    writeEntry(jos, seen, res.getKey(), res.getValue());
                }
                copyJar(relocShell, jos, seen);
                copyJar(relocBiz, jos, seen);
            }
            appendTabooLibIndex(outJar.toFile());
        } finally {
            deleteRec(work);
        }
    }

    private static void appendTabooLibIndex(File jarFile) throws IOException {
        org.tabooproject.reflex.index.ClassIndexWriter.appendToJar(
                jarFile,
                "META-INF/taboolib/index",
                entry -> {
                    if (!entry.hasMetadata()) {
                        return false;
                    }
                    String name = entry.getClassName();
                    if (name.contains(".boot.") || name.startsWith("taboolib.boot.") || name.contains(".library.") || name.contains(".libs.")) {
                        return false;
                    }
                    int dollar = name.lastIndexOf('$');
                    if (dollar != -1 && dollar < name.length() - 1) {
                        boolean digits = true;
                        for (int i = dollar + 1; i < name.length(); i++) {
                            char c = name.charAt(i);
                            if (c < '0' || c > '9') {
                                digits = false;
                                break;
                            }
                        }
                        if (digits) return false;
                    }
                    return true;
                },
                Collections.singleton("taboolib.deps.kotlin."),
                new HashSet<>(Arrays.asList("taboolib.deps.kotlin.jvm.internal.", "taboolib.deps.kotlin.coroutines.jvm.internal.")),
                path -> path.startsWith("META-INF/taboolib/nms-proxy/") && path.endsWith(".bin")
        );
    }

    private static void compile(List<Path> files, Path outDir, String cp) throws Exception {
        JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
        if (jc == null) throw new IllegalStateException("JDK javac required");
        try (StandardJavaFileManager fm = jc.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            List<File> fs = new ArrayList<>();
            for (Path p : files) fs.add(p.toFile());
            StringWriter sw = new StringWriter();
            Boolean ok = jc.getTask(sw, fm, null, Arrays.asList("-cp", cp, "-d", outDir.toString(), "--release", "8"), null, fm.getJavaFileObjectsFromFiles(fs)).call();
            if (!Boolean.TRUE.equals(ok)) {
                throw new IllegalStateException("javac failed:\n" + sw);
            }
        }
    }

    private static void addDir(JarOutputStream jos, Set<String> seen, Path root, Path dir) throws IOException {
        Files.walk(dir).filter(Files::isRegularFile).forEach(p -> {
            String rel = root.relativize(p).toString().replace('\\', '/');
            try {
                writeEntry(jos, seen, rel, Files.readAllBytes(p));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    private static void copyJar(Path src, JarOutputStream jos, Set<String> seen) throws IOException {
        try (JarFile jf = new JarFile(src.toFile())) {
            Enumeration<JarEntry> en = jf.entries();
            while (en.hasMoreElements()) {
                JarEntry e = en.nextElement();
                if (e.isDirectory() || "META-INF/MANIFEST.MF".equals(e.getName()) || !seen.add(e.getName())) continue;
                jos.putNextEntry(new JarEntry(e.getName()));
                try (InputStream is = jf.getInputStream(e)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = is.read(buf)) > 0) jos.write(buf, 0, n);
                }
                jos.closeEntry();
            }
        }
    }

    private static void writeEntry(JarOutputStream jos, Set<String> seen, String name, byte[] b) throws IOException {
        if (!seen.add(name)) return;
        jos.putNextEntry(new JarEntry(name));
        jos.write(b);
        jos.closeEntry();
    }

    private static void deleteRec(Path d) throws IOException {
        if (!Files.exists(d)) return;
        Files.walk(d).sorted(Comparator.reverseOrder()).forEach(p -> {
            try { Files.deleteIfExists(p); } catch (IOException ignored) {}
        });
    }
}
