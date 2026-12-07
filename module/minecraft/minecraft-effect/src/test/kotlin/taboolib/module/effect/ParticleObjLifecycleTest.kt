package taboolib.module.effect

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common.util.Location
import taboolib.common.util.Vector
import taboolib.module.effect.renderer.GeneralEquationRenderer
import taboolib.module.effect.shape.*
import java.nio.file.Path

class ParticleObjLifecycleTest {

    @TempDir
    lateinit var tempDir: Path

    private class FakeTask(
        val runnable: PlatformExecutor.PlatformRunnable,
    ) : PlatformExecutor.PlatformTask {
        var cancelled = false
            private set
        var executions = 0
            private set

        override fun cancel() {
            cancelled = true
        }

        fun tick() {
            if (!cancelled) {
                executions++
                runnable.executor.invoke(this)
                if (runnable.period <= 0L) {
                    cancelled = true
                }
            }
        }
    }

    private class FakeExecutor : PlatformExecutor {
        val tasks = mutableListOf<FakeTask>()

        override fun start() {}

        override fun submit(runnable: PlatformExecutor.PlatformRunnable): PlatformExecutor.PlatformTask {
            val task = FakeTask(runnable)
            tasks.add(task)
            if (runnable.now) {
                task.tick()
            }
            return task
        }

        fun tickAll(times: Int = 1) {
            repeat(times) {
                tasks.toList().forEach { if (!it.cancelled) it.tick() }
            }
        }
    }

    private fun newContext(id: String): Pair<PluginContext, FakeExecutor> {
        val ctx = PluginContext(
            id,
            "1.0.0",
            tempDir.resolve(id).toFile().apply { mkdirs() },
            null,
            javaClass.classLoader,
            Any()
        )
        val executor = FakeExecutor()
        PlatformFactory.registerService(PlatformExecutor::class.java.name, executor, ctx)
        return ctx to executor
    }

    private fun origin() = Location("world", 0.0, 0.0, 0.0)

    @Test
    fun testAlwaysShowModeSwitchAndTurnOffTask() {
        val (ctx, executor) = newContext("EffectLifecycle")
        try {
            val spawned = mutableListOf<Location>()
            val circle = ScopedContext.callWith(ctx) {
                Circle(origin(), 2.0, 90.0, 5L, object : ParticleSpawner {
                    override fun spawn(location: Location) {
                        spawned.add(location)
                    }
                })
            }

            assertEquals(ShowType.NONE, circle.showType)
            circle.alwaysShow()
            assertEquals(ShowType.ALWAYS_SHOW, circle.showType)
            assertEquals(1, executor.tasks.size)
            assertFalse(executor.tasks[0].runnable.async)

            executor.tickAll(2)
            assertEquals(8, spawned.size) // 4 points per circle * 2 ticks

            // Switch to alwaysShowAsync while running: old task cancelled, delayed starter queued
            circle.alwaysShowAsync()
            assertTrue(executor.tasks[0].cancelled)
            assertEquals(2, executor.tasks.size)
            assertEquals(2L, executor.tasks[1].runnable.delay)

            // Fire delayed starter -> schedules actual async task
            executor.tasks[1].tick()
            assertEquals(ShowType.ALWAYS_SHOW_ASYNC, circle.showType)
            assertEquals(3, executor.tasks.size)
            assertTrue(executor.tasks[2].runnable.async)

            // Stop all tasks
            circle.turnOffTask()
            assertEquals(ShowType.NONE, circle.showType)
            assertTrue(executor.tasks[2].cancelled)

            val countBefore = spawned.size
            executor.tickAll(3)
            assertEquals(countBefore, spawned.size)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun testPlaySelfCancellationWithoutIndexOutOfBounds() {
        val (ctx, executor) = newContext("EffectPlay")
        try {
            val spawned = mutableListOf<Location>()
            val spawner = object : ParticleSpawner {
                override fun spawn(location: Location) {
                    spawned.add(location)
                }
            }
            val p0 = origin()
            val p1 = Location("world", 2.0, 2.0, 0.0)
            val p2 = Location("world", 4.0, 0.0, 0.0)
            val p3 = Location("world", 6.0, 0.0, 0.0)

            val playables = ScopedContext.callWith(ctx) {
                listOf<Playable>(
                    Line(p0, p2, 1.0, 1L, spawner),
                    Arc(p0, 0.0, 90.0, 2.0, 30.0, 1L, spawner),
                    Ray(p0, Vector(1.0, 0.0, 0.0), 3.0, 1.0, spawner),
                    FilledCircle(p0, 2.0, 4, spawner),
                    Star(p0, 2.0, 1.0, 1L, spawner),
                    TwoRankBezierCurve(p0, p1, p2, 0.25, spawner),
                    ThreeRankBezierCurve(p0, p1, p2, p3, 0.25, spawner),
                    NRankBezierCurve(listOf(p0, p1, p2), 0.25, spawner),
                    Heart(1.0, 1.0, p0, 1L, spawner).apply { step = 0.5 },
                    GeneralEquationRenderer(p0, { it }, 0.0, 2.0, 1.0, spawner),
                )
            }

            playables.forEach { it.play() }
            assertEquals(playables.size, executor.tasks.size)

            // Tick enough times for every playable to finish and self-cancel cleanly
            assertDoesNotThrow {
                executor.tickAll(30)
            }
            assertTrue(executor.tasks.all { it.cancelled }, "All finite play() tasks must self-cancel")
            assertTrue(spawned.isNotEmpty())
        } finally {
            ctx.close()
        }
    }

    @Test
    fun testMultiPluginContextIsolationAndAutoCancelOnUnload() {
        val (ctxA, execA) = newContext("EffectPluginA")
        val (ctxB, execB) = newContext("EffectPluginB")
        try {
            val seenContextsA = mutableListOf<String>()
            val seenContextsB = mutableListOf<String>()

            val effectA = ScopedContext.callWith(ctxA) {
                Circle(origin(), 1.0, 180.0, 1L, object : ParticleSpawner {
                    override fun spawn(location: Location) {
                        seenContextsA.add(ScopedContext.require("testA").pluginId)
                    }
                })
            }
            val effectB = ScopedContext.callWith(ctxB) {
                Circle(origin(), 1.0, 180.0, 1L, object : ParticleSpawner {
                    override fun spawn(location: Location) {
                        seenContextsB.add(ScopedContext.require("testB").pluginId)
                    }
                })
            }

            effectA.alwaysShow()
            effectB.alwaysShow()

            // Tick outside any ScopedContext: each effect must restore its own owner PluginContext
            execA.tickAll(1)
            execB.tickAll(1)
            assertEquals(listOf("EffectPluginA", "EffectPluginA"), seenContextsA)
            assertEquals(listOf("EffectPluginB", "EffectPluginB"), seenContextsB)

            // Unload plugin A: A's task auto-cancels on next tick without affecting plugin B
            ctxA.close()
            seenContextsA.clear()
            seenContextsB.clear()

            execA.tickAll(2)
            execB.tickAll(1)

            assertTrue(execA.tasks.single().cancelled)
            assertTrue(seenContextsA.isEmpty())
            assertFalse(execB.tasks.single().cancelled)
            assertEquals(listOf("EffectPluginB", "EffectPluginB"), seenContextsB)
        } finally {
            ctxA.close()
            ctxB.close()
        }
    }
}
