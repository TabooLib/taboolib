package taboolib.expansion

import kotlinx.coroutines.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import taboolib.common.TabooLib
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import java.nio.file.Path

class DispatcherTest {

    @Test
    fun resumeAndUnload(@TempDir dir: Path) = runBlocking {
        val contexts = listOf("a", "b").map { id ->
            PluginContext(id, "1", dir.toFile(), null, javaClass.classLoader, Any()).also { ctx ->
                PlatformFactory.registerService(PlatformExecutor::class.java.name, object : PlatformExecutor {
                    override fun start() = Unit
                    override fun submit(runnable: PlatformExecutor.PlatformRunnable): PlatformExecutor.PlatformTask {
                        val task = object : PlatformExecutor.PlatformTask { override fun cancel() = Unit }
                        runnable.executor(task)
                        return task
                    }
                }, ctx)
            }
        }
        try {
            for (dispatcher in listOf(SyncDispatcher, AsyncDispatcher)) {
                val jobs = contexts.map { ctx -> ScopedContext.callWith(ctx) {
                    CoroutineScope(dispatcher).async { delay(20); TabooLib.activeContextOrNull() }
                } }
                assertEquals(contexts, withTimeout(3000) { jobs.awaitAll() })
            }
            val release = CompletableDeferred<Unit>()
            val jobs = contexts.map { ctx -> ScopedContext.callWith(ctx) {
                CoroutineScope(AsyncDispatcher).async { release.await(); TabooLib.activeContextOrNull() }
            } }
            contexts.first().close()
            release.complete(Unit)
            withTimeout(3000) { jobs.first().join(); assertSame(contexts.last(), jobs.last().await()) }
            assertTrue(jobs.first().isCancelled)
        } finally {
            contexts.forEach { it.close() }
        }
    }
}
