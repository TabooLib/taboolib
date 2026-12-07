package com.probe.bukkit.common

import com.probe.bukkit.ProbeBukkitEntry
import org.tabooproject.reflex.ReflexClass
import taboolib.common.LifeCycle
import taboolib.common.Requires
import taboolib.common.TabooLib
import taboolib.common.inject.ClassVisitor
import taboolib.common.io.findClassesWithAnnotation
import taboolib.common.io.findSubClasses
import taboolib.common.io.runningClassIndex
import taboolib.common.light.LightPluginRuntime
import taboolib.common.platform.Awake
import taboolib.common.platform.DelayTo
import taboolib.common.platform.Ghost
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.PlatformService
import taboolib.common.platform.SkipTo
import taboolib.common.platform.function.getDataFolder
import taboolib.common.platform.function.runningPlatform
import taboolib.common.platform.service.PlatformIO
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.verification.probe.LiveAssert.assertEquals
import taboolib.verification.probe.LiveAssert.assertFalse
import taboolib.verification.probe.LiveAssert.assertNotNull
import taboolib.verification.probe.LiveAssert.assertNull
import taboolib.verification.probe.LiveAssert.assertSame
import taboolib.verification.probe.LiveAssert.assertTrue
import taboolib.verification.probe.LiveCase
import taboolib.verification.probe.LiveSuite
import taboolib.verification.probe.LiveTestSuite

object AwakeLifecycleProbes {
    val awakeLog = ArrayList<String>()

    @Awake(LifeCycle.LOAD)
    fun onLoad() { awakeLog += "LOAD" }

    @Awake(LifeCycle.ENABLE)
    fun onEnable() { awakeLog += "ENABLE" }

    @Awake(LifeCycle.ACTIVE)
    fun onActive() { awakeLog += "ACTIVE" }
}

@Ghost
object GhostProbeBean {
    @Volatile var touched = false

    @Awake(LifeCycle.ENABLE)
    fun neverRuns() { touched = true }
}

@DelayTo(LifeCycle.ACTIVE)
object DelayedProbeBean {
    @Volatile var enabledAtCycle: LifeCycle? = null

    @Awake(LifeCycle.LOAD)
    fun deferredLoad() {
        enabledAtCycle = TabooLib.getCurrentLifeCycle()
    }
}

@SkipTo(LifeCycle.ENABLE)
object SkipToProbeBean {
    val phases = ArrayList<String>()

    @Awake(LifeCycle.LOAD)
    fun skippedLoad() { phases += "LOAD" }

    @Awake(LifeCycle.ENABLE)
    fun runEnable() { phases += "ENABLE" }
}

@PlatformService
interface BukkitProbeService {
    fun owner(): String
}

interface UnregisteredProbeService

@Awake
object BukkitProbeServiceImpl : BukkitProbeService {
    override fun owner(): String = "ProbeBukkit"
}

@Retention(AnnotationRetention.RUNTIME)
annotation class ProbeCustomMarker

interface ProbeSubBase

@ProbeCustomMarker
class ProbeMarkedSample : ProbeSubBase

@Requires(classes = ["com.nonexistent.NeverPresentClass"])
@ProbeCustomMarker
class ProbeUnsatisfiedRequiresSample

@Awake
class ProbeTargetedVisitor : ClassVisitor(0) {
    override fun getLifeCycle(): LifeCycle = LifeCycle.ENABLE
    override fun targetClassAnnotations(): Set<String> = setOf(ProbeCustomMarker::class.java.name)
    override fun visitStart(clazz: ReflexClass) {
        visited += clazz.name!!
    }

    companion object {
        val visited = ArrayList<String>()
    }
}

/**
 * 合并核心真服探针：生命周期顺序、@Ghost/@DelayTo/@SkipTo、多插件 @PlatformService/PlatformIO 隔离、
 * 以及编译期索引与定向 ClassVisitor/@Requires 过滤。
 */
@LiveTestSuite("common.core.inject", order = 10)
object CoreAndInjectLiveSuite : LiveSuite {

    @LiveCase("runs on BUKKIT in LOAD->ENABLE->ACTIVE order and honors @Ghost, @DelayTo(ACTIVE), and @SkipTo(ENABLE)")
    fun lifecycleAndAnnotations() {
        assertEquals(Platform.BUKKIT, runningPlatform)
        assertEquals("ProbeBukkit", TabooLib.activeContext().pluginId)
        assertEquals(listOf(LifeCycle.LOAD, LifeCycle.ENABLE, LifeCycle.ACTIVE), ProbeBukkitEntry.lifecycleEvents)
        assertEquals(listOf("LOAD", "ENABLE", "ACTIVE"), AwakeLifecycleProbes.awakeLog)
        assertFalse(GhostProbeBean.touched, "@Ghost class must never be invoked")
        assertEquals(LifeCycle.ACTIVE, DelayedProbeBean.enabledAtCycle)
        assertEquals(listOf("ENABLE"), SkipToProbeBean.phases)
        assertTrue("LOAD" !in SkipToProbeBean.phases)
    }

    @LiveCase("resolves @Awake @PlatformService and isolates same interface across ProbeBukkit and ProbePeer contexts")
    fun isolatesSameServiceInterfaceAcrossTwoPlugins() {
        val self = PlatformFactory.getService<BukkitProbeService>()
        assertEquals("ProbeBukkit", self.owner())

        val peerCls = Class.forName("com.probe.peer.PeerApi", true, javaClass.classLoader)
        val peerCtx = assertNotNull(
            peerCls.getMethod("getPluginContext").invoke(null) as? PluginContext,
            "ProbePeer PluginContext must be active",
        )
        val peerOverride = object : BukkitProbeService {
            override fun owner(): String = "PeerInjected"
        }
        PlatformFactory.registerService(BukkitProbeService::class.java.name, peerOverride, peerCtx)

        assertSame(peerOverride, PlatformFactory.getService<BukkitProbeService>(peerCtx))
        assertEquals("PeerInjected", PlatformFactory.getService<BukkitProbeService>(peerCtx).owner())

        ScopedContext.runWith(peerCtx) {
            assertSame(peerCtx, TabooLib.activeContext())
            assertSame(self, PlatformFactory.getService<BukkitProbeService>())
            assertEquals("ProbeBukkit", PlatformFactory.getService<BukkitProbeService>().owner())
        }
        assertNull(PlatformFactory.getServiceOrNull<UnregisteredProbeService>())
    }

    @LiveCase("isolates PlatformIO pluginId and dataFolder across ProbeBukkit, ProbePeer, and light plugins")
    fun isolatesPlatformIoAcrossFourContexts() {
        assertEquals("ProbeBukkit", PlatformFactory.getService<PlatformIO>().pluginId)
        assertEquals("ProbeBukkit", getDataFolder().name)

        val peerCls = Class.forName("com.probe.peer.PeerApi", true, javaClass.classLoader)
        val peerCtx = peerCls.getMethod("getPluginContext").invoke(null) as PluginContext
        assertEquals("ProbePeer", peerCls.getMethod("getDataFolderName").invoke(null))
        assertEquals("ProbePeer", PlatformFactory.getService<PlatformIO>(peerCtx).pluginId)
        assertEquals("ProbePeer", getDataFolder(peerCtx).name)

        val container = assertNotNull(LightPluginRuntime.container(), "LightPluginContainer must be active")
        val eco = assertNotNull(container.get("probe-light-eco"), "probe-light-eco must be loaded")
        val shop = assertNotNull(container.get("probe-light-shop"), "probe-light-shop must be loaded")

        assertEquals("probe-light-eco", PlatformFactory.getService<PlatformIO>(eco.context).pluginId)
        assertEquals("probe-light-eco", getDataFolder(eco.context).name)
        assertEquals("probe-light-shop", PlatformFactory.getService<PlatformIO>(shop.context).pluginId)
        assertEquals("probe-light-shop", getDataFolder(shop.context).name)
        assertEquals("ProbeBukkit", TabooLib.activeContext().pluginId)
    }

    @LiveCase("compile-time runningClassIndex and targeted ClassVisitor honor annotations, subtypes, and @Requires")
    fun projectIndexAndTargetedVisitor() {
        assertTrue(runningClassIndex.size > 0)
        val marked = findClassesWithAnnotation<ProbeCustomMarker>().map { it.name }
        assertTrue(ProbeMarkedSample::class.java.name in marked)
        val subs = findSubClasses<ProbeSubBase>().map { it.name }
        assertEquals(listOf(ProbeMarkedSample::class.java.name), subs)
        assertTrue(ProbeMarkedSample::class.java.name in ProbeTargetedVisitor.visited)
        assertFalse(ProbeUnsatisfiedRequiresSample::class.java.name in ProbeTargetedVisitor.visited)
    }
}
