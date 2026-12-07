package com.probe.app

import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.event.CancelableInternalEvent
import taboolib.common.event.InternalEventBus
import taboolib.common.io.findClassesWithAnnotation
import taboolib.common.platform.Awake
import taboolib.common.platform.Ghost
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.PlatformService
import taboolib.common.platform.command.simpleCommand
import taboolib.common.platform.function.getCommandService
import taboolib.common.platform.function.runningPlatform
import taboolib.common.platform.function.submit
import taboolib.expansion.DispatcherType
import taboolib.expansion.submitChain
import taboolib.module.configuration.Configuration
import taboolib.module.configuration.Type
import taboolib.platform.AppCommand
import taboolib.verification.probe.LiveAssert.assertEquals
import taboolib.verification.probe.LiveAssert.assertFalse
import taboolib.verification.probe.LiveAssert.assertTrue
import taboolib.verification.probe.LiveCase
import taboolib.verification.probe.LiveSuite
import taboolib.verification.probe.LiveTestSuite
import taboolib.verification.probe.ProbeEngine
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

@Retention(AnnotationRetention.RUNTIME)
annotation class AppIndexMarker

@AppIndexMarker
class AppIndexedSample

@Ghost
object AppGhostBean {
    @Volatile var touched = false

    @Awake(LifeCycle.ENABLE)
    fun neverRuns() { touched = true }
}

@PlatformService
interface AppEchoService {
    fun echo(msg: String): String
}

@Awake
object AppEchoServiceImpl : AppEchoService {
    override fun echo(msg: String): String = "app:$msg"
}

data class AppConfigDto(
    val name: String = "",
    val port: Int = 0,
    val features: List<String> = emptyList(),
)

object ProbeAppEntry {

    val lifecycleLog = ArrayList<LifeCycle>()

    @Awake(LifeCycle.LOAD)
    fun onLoad() {
        lifecycleLog += LifeCycle.LOAD
    }

    @Awake(LifeCycle.ENABLE)
    fun onEnable() {
        lifecycleLog += LifeCycle.ENABLE
        ProbeEngine.runAndWriteReport()
    }
}

@LiveTestSuite("platform.application.core", order = 1)
object AppCoreLiveSuite : LiveSuite {

    class AppCancelEvent(val text: String) : CancelableInternalEvent()

    @LiveCase("boots APPLICATION platform in LOAD -> ENABLE order, honors @Ghost, and resolves compile-time ClassIndex")
    fun platformLifecycleAndIndex() {
        assertEquals(Platform.APPLICATION, runningPlatform)
        assertEquals(listOf(LifeCycle.LOAD, LifeCycle.ENABLE), ProbeAppEntry.lifecycleLog)
        assertEquals("application", TabooLib.activeContext().pluginId)
        assertFalse(AppGhostBean.touched, "@Ghost bean must not execute in Application platform")
        val indexed = findClassesWithAnnotation<AppIndexMarker>().map { it.name }
        assertTrue(AppIndexedSample::class.java.name in indexed) {
            "Expected AppIndexedSample in compile-time ClassIndex, got $indexed"
        }
    }

    @LiveCase("registers and resolves @PlatformService inside real Application CorePool")
    fun platformService() {
        val svc = PlatformFactory.getService<AppEchoService>()
        assertEquals("app:hello", svc.echo("hello"))
    }

    @LiveCase("dispatches CancelableInternalEvent in priority order and respects ignoreCancelled")
    fun internalEventCancellation() {
        val trace = ArrayList<String>()
        val l1 = InternalEventBus.listen(AppCancelEvent::class.java, priority = 0, ignoreCancelled = false) {
            trace += "p0:${it.text}"
            it.isCancelled = true
        }
        val l2 = InternalEventBus.listen(AppCancelEvent::class.java, priority = 1, ignoreCancelled = true) {
            trace += "p1-skipped"
        }
        try {
            val ev = AppCancelEvent("pong")
            ev.call()
            assertTrue(ev.isCancelled)
            assertEquals(listOf("p0:pong"), trace)
        } finally {
            l1.cancel()
            l2.cancel()
        }
    }

    @LiveCase("roundtrips Configuration.serialize/deserialize for YAML and JSON inside relocated CorePool")
    fun configurationRoundtrip() {
        val orig = AppConfigDto(name = "TabooApp", port = 8080, features = listOf("http", "metrics"))
        for (type in listOf(Type.YAML, Type.JSON)) {
            val serialized = Configuration.empty(type).apply {
                Configuration.serialize(orig, type).toMap().forEach { (k, v) -> set(k, v) }
            }
            val restored = Configuration.deserialize<AppConfigDto>(
                Configuration.loadFromString(serialized.saveToString(), type),
            )
            assertEquals(orig, restored, "Roundtrip failed for $type")
        }
    }

    @LiveCase("AppCommand executes/suggests/unregisters cleanly and AppExecutor propagates ScopedContext with daemon pool")
    fun appCommandAndExecutorInRealProcess() {
        val hits = ArrayList<String>()
        simpleCommand("appprobe", aliases = listOf("ap")) { _, args ->
            hits += "${TabooLib.activeContext().pluginId}:${args.joinToString(",")}"
        }
        AppCommand.runCommand("appprobe hello world")
        AppCommand.runCommand("ap ok")
        assertEquals(listOf("application:hello,world", "application:ok"), hits)

        // 回归：主名注销 & unregister(name) 不得 StackOverflowError；批量注销不得 ConcurrentModificationException
        AppCommand.unregister("appprobe")
        assertTrue(AppCommand.commands.none { it.command.name == "appprobe" })

        simpleCommand("appbulk1") { _, _ -> }
        simpleCommand("appbulk2") { _, _ -> }
        val cmdSvc = getCommandService(TabooLib.activeContext())
        cmdSvc.unregisterCommand("appbulk1")
        assertTrue(AppCommand.commands.none { it.command.name == "appbulk1" })
        cmdSvc.unregisterCommands()
        assertTrue(AppCommand.commands.isEmpty())

        // AppExecutor 异步任务传播 ScopedContext 且使用 daemon 线程（JVM 退出不挂死）
        val latch = CountDownLatch(1)
        var captured = ""
        var daemon = false
        submit(async = true) {
            captured = TabooLib.activeContext().pluginId
            daemon = Thread.currentThread().isDaemon
            latch.countDown()
        }
        assertTrue(latch.await(3, TimeUnit.SECONDS), "AppExecutor async task timed out")
        assertEquals("application", captured)
        assertTrue(daemon, "AppExecutor worker thread must be daemon")
    }

    @LiveCase("basic-submit-chain runs async/sync steps and propagates exceptions without hanging inside relocated Application CorePool")
    fun submitChainInRelocatedApp() {
        val ok = submitChain(DispatcherType.ASYNC) {
            val a = async { "a:${TabooLib.activeContext().pluginId}" }
            val b = sync { "b:${TabooLib.activeContext().pluginId}" }
            "$a->$b"
        }.get(5, TimeUnit.SECONDS)
        assertEquals("a:application->b:application", ok)

        val boom = submitChain<String>(DispatcherType.ASYNC) {
            sync<String> { throw IllegalStateException("app-chain-boom") }
        }
        var caught: Throwable? = null
        try {
            boom.get(5, TimeUnit.SECONDS)
        } catch (e: ExecutionException) {
            caught = e.cause
        }
        assertTrue(caught is IllegalStateException && caught.message == "app-chain-boom") {
            "Expected IllegalStateException('app-chain-boom'), got $caught"
        }
    }
}
