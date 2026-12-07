package taboolib.module.kether

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.tabooproject.reflex.ReflexClass
import taboolib.common.TabooLib
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.PlatformServices
import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.ProxyPlayer
import taboolib.common.platform.service.PlatformAdapter
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.platform.service.PlatformIO
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.library.kether.QuestAction
import taboolib.library.kether.QuestCloseException
import taboolib.library.kether.QuestContext
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Proxy
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Kether 核心引擎、内置 Action、异步异常防挂死与 6.5 共享核多插件隔离综合单测。
 */
class KetherEngineAndIsolationTest {

    companion object {

        @Volatile
        private var builtInsLoaded = false

        @JvmStatic
        @BeforeAll
        fun loadBuiltInActions() {
            if (builtInsLoaded) return
            builtInsLoaded = true
            val loader = KetherLoader()
            val classes = listOf(
                "taboolib.module.kether.action.Actions",
                "taboolib.module.kether.action.ActionGet\$Companion",
                "taboolib.module.kether.action.ActionSet\$Companion",
                "taboolib.module.kether.action.ActionLiteral",
                "taboolib.module.kether.action.loop.Actions",
                "taboolib.module.kether.action.loop.ActionFor\$Companion",
                "taboolib.module.kether.action.loop.ActionMap\$Companion",
                "taboolib.module.kether.action.loop.ActionJoin\$Companion",
                "taboolib.module.kether.action.loop.ActionWhile\$Companion",
                "taboolib.module.kether.action.transform.Actions",
                "taboolib.module.kether.action.transform.ActionArray",
                "taboolib.module.kether.action.transform.ActionMath\$Companion",
                "taboolib.module.kether.action.transform.ActionRandom\$Companion",
                "taboolib.module.kether.action.transform.ActionType",
                "taboolib.module.kether.action.transform.ActionWhen",
                "taboolib.module.kether.action.transform.ActionJexl3",
                "taboolib.module.kether.action.supplier.Actions",
                "taboolib.module.kether.action.game.ActionCommand\$Companion",
                "taboolib.module.kether.action.game.ActionPlayer\$Companion",
            )
            val bootCtx = PluginContext(Any(), "KetherTestBootstrap", KetherEngineAndIsolationTest::class.java.classLoader)
            try {
                ScopedContext.runWith(bootCtx) {
                    for (name in classes) {
                        val clazz = Class.forName(name)
                        val reflex = ReflexClass.of(clazz)
                        for (method in reflex.structure.methods) {
                            if (method.isAnnotationPresent(KetherParser::class.java) || method.isAnnotationPresent(KetherProperty::class.java)) {
                                loader.visit(method, reflex)
                            }
                        }
                    }
                }
            } finally {
                bootCtx.close()
            }
        }
    }

    private open class BaseItem(var title: String)
    private class SpecialItem(title: String, var rarity: String) : BaseItem(title)

    @Suppress("DEPRECATION")
    private object LegacySharedAnnotationSample {
        @KetherParser(["legacy_shared_ping"], namespace = "legacy_ns", shared = true)
        fun ping() = scriptParser { actionNow { "pong" } }

        @KetherProperty(bind = BaseItem::class, shared = true)
        fun prop() = object : ScriptProperty<BaseItem>("legacy.prop") {
            override fun read(instance: BaseItem, key: String): Any? = if (key == "title") instance.title else UNSUPPORTED
            override fun write(instance: BaseItem, key: String, value: Any?): Boolean = false
        }
    }

    private class FakeRuntime(
        val id: String,
        val dataDir: File,
        val consoleCommands: CopyOnWriteArrayList<String> = CopyOnWriteArrayList(),
        val cancelledTasks: AtomicInteger = AtomicInteger(0),
    ) : AutoCloseable {
        val ctx = PluginContext(Any(), id, KetherEngineAndIsolationTest::class.java.classLoader)
        private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "kether-test-$id").apply { isDaemon = true }
        }

        val consoleSender: ProxyCommandSender = Proxy.newProxyInstance(
            ProxyCommandSender::class.java.classLoader,
            arrayOf(ProxyCommandSender::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getName" -> "CONSOLE"
                "isOnline" -> true
                "performCommand" -> {
                    consoleCommands += args[0].toString()
                    true
                }
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    else -> null
                }
            }
        } as ProxyCommandSender

        init {
            val io = Proxy.newProxyInstance(
                PlatformIO::class.java.classLoader,
                arrayOf(PlatformIO::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getPluginId" -> id
                    "getPluginVersion" -> "1.0.0"
                    "isPrimaryThread" -> true
                    "getDataFolder" -> dataDir
                    "getPlatformData" -> emptyMap<String, Any>()
                    else -> when (method.returnType) {
                        Boolean::class.javaPrimitiveType -> false
                        Int::class.javaPrimitiveType -> 0
                        else -> null
                    }
                }
            } as PlatformIO

            val executor = object : PlatformExecutor {
                override fun start() {}
                override fun submit(runnable: PlatformExecutor.PlatformRunnable): PlatformExecutor.PlatformTask {
                    val cancelled = AtomicBoolean(false)
                    lateinit var task: PlatformExecutor.PlatformTask
                    val scheduled = if (runnable.delay > 0L) {
                        scheduler.schedule({
                            if (!cancelled.get()) {
                                runnable.executor(task)
                            }
                        }, runnable.delay * 5L, TimeUnit.MILLISECONDS)
                    } else {
                        null
                    }
                    task = object : PlatformExecutor.PlatformTask {
                        override fun cancel() {
                            if (cancelled.compareAndSet(false, true)) {
                                cancelledTasks.incrementAndGet()
                                scheduled?.cancel(false)
                            }
                        }
                    }
                    if (scheduled == null) {
                        runnable.executor(task)
                    }
                    return task
                }
            }

            val adapter = Proxy.newProxyInstance(
                PlatformAdapter::class.java.classLoader,
                arrayOf(PlatformAdapter::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "console" -> consoleSender
                    "onlinePlayers" -> emptyList<ProxyPlayer>()
                    else -> null
                }
            } as PlatformAdapter

            PlatformFactory.bindPlatform(ctx, PlatformServices(io = io, executor = executor, adapter = adapter), sharedAdapter = false)
        }

        fun <T> run(block: () -> T): T = ScopedContext.callWith(ctx, block)

        override fun close() {
            ctx.close()
            scheduler.shutdownNow()
        }
    }

    private fun eval(
        rt: FakeRuntime,
        source: String,
        namespaces: List<String> = emptyList(),
        sender: ProxyCommandSender? = null,
        vars: Map<String, Any?> = emptyMap(),
        useCache: Boolean = true,
    ): Any? {
        return rt.run {
            val opts = ScriptOptions.builder()
                .namespace(namespaces)
                .useCache(useCache)
                .sandbox(false)
                .apply {
                    if (sender != null) sender(sender)
                    if (vars.isNotEmpty()) vars(vars)
                }
                .build()
            KetherShell.eval(source, opts).get(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun aliasesBuildOneGrammarOnFirstParse(@TempDir tempDir: Path) {
        FakeRuntime("LazyGrammar", tempDir.toFile()).use { rt ->
            val builds = AtomicInteger()
            val parser = lazyCombinationParser {
                builds.incrementAndGet()
                it.group(text()).apply(it) { value -> now { value } }
            }
            rt.run { KetherLoader.registerParser(parser, arrayOf("first", "alias"), "probe") }
            assertEquals(0, builds.get())
            assertEquals("one", eval(rt, "first one", listOf("probe"), useCache = false))
            assertEquals("two", eval(rt, "alias two", listOf("probe"), useCache = false))
            assertEquals(1, builds.get())
        }
    }

    @Test
    fun testCoreControlFlowCollectionsMathAndNegativeRangeGuard(@TempDir tempDir: Path) {
        FakeRuntime("CorePlugin", tempDir.toFile()).use { rt ->
            // 1. if / check / not / all / any / seq / optional
            assertEquals("yes", eval(rt, "if check 10 > 5 then \"yes\" else \"no\""))
            assertEquals("no", eval(rt, "if not check 10 > 5 then \"yes\" else \"no\""))
            assertEquals(true, eval(rt, "all [ check 1 == 1 check 2 < 3 ]"))
            assertEquals(false, eval(rt, "all [ check 1 == 1 check 2 > 3 ]"))
            assertEquals(true, eval(rt, "any [ check 1 == 2 check 3 == 3 ]"))
            assertEquals("fallback", eval(rt, "optional &missing else \"fallback\""))

            // 2. case / when / else
            val caseScript = """
                case &tier [
                    when 1 -> "common"
                    when [ 2 3 ] -> "rare"
                    else "legendary"
                ]
            """.trimIndent()
            assertEquals("common", eval(rt, caseScript, vars = mapOf("tier" to 1)))
            assertEquals("rare", eval(rt, caseScript, vars = mapOf("tier" to 3)))
            assertEquals("legendary", eval(rt, caseScript, vars = mapOf("tier" to 9)))

            // 3. for / break / map / join / while
            assertEquals(
                "1-2-3",
                eval(rt, "join [ 1 2 3 ] by \"-\""),
            )
            assertEquals(
                listOf("a!", "b!", "c!"),
                eval(rt, "map i in split \"a,b,c\" by \",\" with join [ &i \"!\" ]"),
            )
            val forBreak = """
                set total to 0
                for n in range 1 to 10 then {
                    if check &n > 3 then break else set total to math &total + &n
                }
                &total
            """.trimIndent()
            assertEquals(6, eval(rt, forBreak))

            val whileLoop = """
                set count to 0
                while check &count < 4 then {
                    set count to math &count + 1
                }
                &count
            """.trimIndent()
            assertEquals(4, eval(rt, whileLoop))

            // 4. call / goto
            val callScript = """
                def main = {
                    set res to call helper
                    join [ "main:" &res ]
                }
                def helper = {
                    "ok"
                }
            """.trimIndent()
            assertEquals("main:ok", eval(rt, callScript))

            // 5. range 正/负步长回归：此前负步长会无限死循环 OOM
            assertEquals(listOf(1, 3, 5), eval(rt, "range 1 to 5 step 2"))
            assertEquals(listOf(5, 3, 1), eval(rt, "range 5 to 1 step -2"))
            assertEquals(emptyList<Any>(), eval(rt, "range 1 to 5 step -1"))

            // 6. random 支持含 null 元素的集合不 NPE
            val picked = eval(rt, "random &list", vars = mapOf("list" to listOf(null, null)))
            assertNull(picked)

            // 7. calc (JEXL) 与 KetherFunction 嵌套替换
            assertEquals(14, eval(rt, "calc \"2 + 3 * 4\""))
            val rendered = rt.run {
                val opts = ScriptOptions.builder().sandbox(false).vars(mapOf("who" to "Steve")).build()
                KetherFunction.parse("Hello {{ &who }}, 2+2={{ math 2 + 2 }}", opts)
            }
            assertEquals("Hello Steve, 2+2=4", rendered)
        }
    }

    @Test
    fun testAsyncErrorPropagationExitCompletionAndWaitTermination(@TempDir tempDir: Path) {
        FakeRuntime("AsyncPlugin", tempDir.toFile()).use { rt ->
            val asyncEx = Executors.newSingleThreadExecutor { r -> Thread(r, "kether-fail").apply { isDaemon = true } }
            try {
                rt.run {
                    KetherLoader.registerParser(scriptParser {
                        object : QuestAction<Any>() {
                            override fun process(frame: QuestContext.Frame): CompletableFuture<Any> {
                                val f = CompletableFuture<Any>()
                                asyncEx.submit { f.completeExceptionally(IllegalStateException("boom-async")) }
                                return f
                            }
                        }
                    }, arrayOf("fail_async"), "err_ns")

                    KetherLoader.registerParser(scriptParser {
                        object : QuestAction<Any>() {
                            override fun process(frame: QuestContext.Frame): CompletableFuture<Any> {
                                return CompletableFuture<Any>().apply {
                                    completeExceptionally(IllegalStateException("boom-sync"))
                                }
                            }
                        }
                    }, arrayOf("fail_sync"), "err_ns")
                }

                // 1. 此前会永久挂死的 5 类手写 CompletableFuture Action，现在都必须在限时内异常完成
                val hangingCases = listOf(
                    "set property title from fail_async to \"x\"",
                    "set property title from &bean to fail_async",
                    "random fail_async",
                    "math fail_async + 1",
                    "repeat 2 fail_async",
                    "await fail_async",
                )
                for (script in hangingCases) {
                    val ex = assertThrows(ExecutionException::class.java, {
                        eval(rt, script, namespaces = listOf("err_ns"), vars = mapOf("bean" to BaseItem("init")), useCache = false)
                    }, "Script must fail fast instead of hanging forever: $script")
                    assertTrue(ex.cause?.message?.contains("boom-async") == true, "Expected boom-async for '$script', got ${ex.cause}")
                }
                // 使用 .str() 软容错的参数表达式同样必须在限时内完成，不得挂死
                assertNotNull(eval(rt, "random 1 to fail_async", namespaces = listOf("err_ns"), useCache = false))
                assertEquals("12", eval(rt, "join [ 1 2 ] by fail_async", namespaces = listOf("err_ns"), useCache = false))

                // 2. 同步返回 completedExceptionally 的 Action 必须立刻中止后续语句并透传异常
                val sideEffectAfterFail = AtomicBoolean(false)
                rt.run {
                    KetherLoader.registerParser(scriptParser {
                        actionNow {
                            sideEffectAfterFail.set(true)
                            "ran"
                        }
                    }, arrayOf("mark_ran"), "err_ns")
                }
                val syncEx = assertThrows(ExecutionException::class.java) {
                    eval(rt, "fail_sync\nmark_ran", namespaces = listOf("err_ns"), useCache = false)
                }
                assertTrue(syncEx.cause?.message?.contains("boom-sync") == true)
                assertFalse(sideEffectAfterFail.get(), "Statements after a failed action must not execute")

                // 3. exit 必须立即完成 future 返回 null 且跳过后续语句（此前会永久挂死）
                sideEffectAfterFail.set(false)
                val exitResult = eval(rt, "exit\nmark_ran", namespaces = listOf("err_ns"), useCache = false)
                assertNull(exitResult)
                assertFalse(sideEffectAfterFail.get(), "Statements after exit must not execute")

                // 4. wait 续执行恢复插件上下文，且 Workspace.terminateScript 会取消挂起的定时任务
                val afterWaitCtx = AtomicReference<String?>()
                rt.run {
                    KetherLoader.registerParser(scriptParser {
                        actionNow {
                            val id = TabooLib.activeContextOrNull()?.pluginId
                            afterWaitCtx.set(id)
                            id
                        }
                    }, arrayOf("capture_ctx"), "err_ns")
                }
                val waitedResult = eval(rt, "wait 0.05s\ncapture_ctx", namespaces = listOf("err_ns"), useCache = false)
                assertEquals("AsyncPlugin", waitedResult)
                assertEquals("AsyncPlugin", afterWaitCtx.get())

                // 挂起一个长 wait，调用 terminateScript 必须取消底层调度任务
                val beforeCancel = rt.cancelledTasks.get()
                val longCtx = rt.run {
                    val script = "def main = { wait 60s }".parseKetherScript(emptyList())
                    val sc = ScriptContext.create(script)
                    ScriptService.mainspace.runScript("long-wait", sc)
                    sc
                }
                rt.run { ScriptService.mainspace.terminateScript(longCtx) }
                assertTrue(rt.cancelledTasks.get() > beforeCancel, "Workspace.terminateScript must close rootFrame and cancel pending wait tasks")
            } finally {
                asyncEx.shutdownNow()
            }
        }
    }

    @Test
    fun testActionCommandConsoleWithoutPlayerAndOpFinallyRestore(@TempDir tempDir: Path) {
        FakeRuntime("CmdPlugin", tempDir.toFile()).use { rt ->
            // 1. 无玩家上下文执行 command "..." as console 不应崩溃
            eval(rt, "command \"say hello @sender\" as console", useCache = false)
            assertEquals(listOf("say hello console"), rt.consoleCommands.toList())

            // 2. as op 执行命令抛出异常时，finally 必须把玩家 isOp 还原为 false
            val isOpState = AtomicBoolean(false)
            val failingPlayer = Proxy.newProxyInstance(
                ProxyPlayer::class.java.classLoader,
                arrayOf(ProxyPlayer::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "getName" -> "Victim"
                    "isOnline" -> true
                    "isOp" -> isOpState.get()
                    "setOp" -> {
                        isOpState.set(args[0] as Boolean)
                        null
                    }
                    "performCommand" -> throw AssertionError("simulated fatal error inside op command")
                    else -> when (method.returnType) {
                        Boolean::class.javaPrimitiveType -> false
                        Int::class.javaPrimitiveType -> 0
                        else -> null
                    }
                }
            } as ProxyPlayer

            assertThrows(ExecutionException::class.java) {
                eval(rt, "command \"boom\" as op", sender = failingPlayer, useCache = false)
            }
            assertFalse(isOpState.get(), "ActionCommand OPERATOR must always restore player.isOp in finally even on Error")
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun testMultiPluginOverrideStackCacheEvictionPropertyPrecedenceWorkspaceAndDeprecatedShared(@TempDir tempDir: Path) {
        val dirA = tempDir.resolve("pluginA").toFile().apply { mkdirs() }
        val dirB = tempDir.resolve("pluginB").toFile().apply { mkdirs() }

        val rtA = FakeRuntime("PluginA", dirA)
        val rtB = FakeRuntime("PluginB", dirB)
        try {
            // 1. 验证 6.x deprecated shared 参数/重载全部兼容且标注了 @Deprecated
            val parserSharedProp = KetherParser::class.java.getDeclaredMethod("shared")
            assertNotNull(parserSharedProp.getAnnotation(Deprecated::class.java), "@KetherParser.shared must be marked @Deprecated")
            val propSharedProp = KetherProperty::class.java.getDeclaredMethod("shared")
            assertNotNull(propSharedProp.getAnnotation(Deprecated::class.java), "@KetherProperty.shared must be marked @Deprecated")
            val loader = KetherLoader()
            val sampleReflex = ReflexClass.of(LegacySharedAnnotationSample::class.java)
            rtA.run {
                sampleReflex.structure.methods.forEach { m ->
                    if (m.isAnnotationPresent(KetherParser::class.java) || m.isAnnotationPresent(KetherProperty::class.java)) {
                        loader.visit(m, sampleReflex)
                    }
                }
                // 4 参 / 3 参 deprecated 重载（模拟 Adyeshach ActionModelEngine）
                KetherLoader.registerParser(scriptParser { actionNow { "A-val" } }, arrayOf("stacked_op"), "shared_ns", true)
                KetherLoader.registerProperty(object : ScriptProperty<SpecialItem>("special.prop") {
                    override fun read(instance: SpecialItem, key: String): Any? =
                        if (key == "title") "special:${instance.title}" else UNSUPPORTED
                    override fun write(instance: SpecialItem, key: String, value: Any?): Boolean = false
                }, SpecialItem::class.java, true)
            }

            // 插件 B 直接调用插件 A 用 @KetherParser(..., shared = true) 注册的动作与子父类属性优先级
            assertEquals("pong", eval(rtB, "legacy_shared_ping", namespaces = listOf("legacy_ns")))
            val special = SpecialItem("Sword", "Epic")
            assertEquals(
                "special:Sword",
                eval(rtB, "get property title from &item", vars = mapOf("item" to special)),
                "Subclass ScriptProperty must take precedence over superclass ScriptProperty",
            )

            // 2. 双向覆盖栈：B 覆盖 A 的 stacked_op，卸载 B 后自动恢复 A 的实现
            rtB.run {
                KetherLoader.registerParser(scriptParser { actionNow { "B-val" } }, arrayOf("stacked_op"), "shared_ns")
            }
            assertEquals("B-val", eval(rtA, "stacked_op", namespaces = listOf("shared_ns"), useCache = true))
            assertTrue(Kether.stateFor(rtA.ctx).mainCache.scriptMap.isNotEmpty())

            // 插件 A 与插件 B 的 Workspace 与 isAllowToleranceParser 互不串扰
            File(dirA, "kether/hello.ks").apply {
                parentFile.mkdirs()
                writeText("def settings = { set autostart false }\ndef main = { literal \"from-ws-A\" }")
            }
            rtA.run {
                Kether.isAllowToleranceParser = false
                ScriptService.mainspace.loadAll()
                Kether.addPlayerOperator("custom_badge", PlayerOperator(reader = PlayerOperator.Reader { "A:${TabooLib.activeContext().pluginId}" }))
            }
            rtB.run {
                assertTrue(Kether.isAllowToleranceParser, "isAllowToleranceParser must be isolated per PluginContext")
                assertTrue(ScriptService.mainspace.scripts.isEmpty(), "Workspace scripts must be isolated per PluginContext")
                Kether.addPlayerOperator("custom_badge", PlayerOperator(reader = PlayerOperator.Reader { "B:${TabooLib.activeContext().pluginId}" }))
            }
            rtA.run {
                assertTrue(ScriptService.mainspace.scripts.containsKey("hello.ks"))
            }
            val dummyPlayer = Proxy.newProxyInstance(
                ProxyPlayer::class.java.classLoader,
                arrayOf(ProxyPlayer::class.java),
            ) { _, method, _ -> if (method.name == "getName") "Alex" else null } as ProxyPlayer
            assertEquals("B:PluginB", Kether.registeredPlayerOperator["custom_badge"]?.reader?.func?.invoke(dummyPlayer))

            // 卸载插件 B：
            //  - B 覆盖的 stacked_op 与 PlayerOperator 均退栈恢复为 A 的实现
            //  - 插件 A 中缓存了依赖 B 动作的脚本缓存必须被自动驱逐，重新执行后返回 A-val！
            rtB.close()
            assertEquals("A:PluginA", Kether.registeredPlayerOperator["custom_badge"]?.reader?.func?.invoke(dummyPlayer))
            assertEquals(
                "A-val",
                eval(rtA, "stacked_op", namespaces = listOf("shared_ns"), useCache = true),
                "Unloading overriding PluginB must restore PluginA's action and evict stale script cache",
            )

            // 卸载插件 A 后，A 注册的动作、属性和 PlayerOperator 全部清理干净
            rtA.close()
            assertFalse(Kether.scriptRegistry.getParser("stacked_op", "shared_ns").isPresent)
            assertFalse(Kether.scriptRegistry.getParser("legacy_shared_ping", "legacy_ns").isPresent)
            assertNull(Kether.registeredPlayerOperator["custom_badge"])
            assertNull(taboolib.module.kether.action.ActionProperty.getScriptProperty(special, "title"))
        } finally {
            rtB.close()
            rtA.close()
        }
    }

    @Test
    fun testThreePluginNestedAsyncCrossInvocationAndNestedEval(@TempDir tempDir: Path) {
        val rtA = FakeRuntime("PluginA", tempDir.resolve("a").toFile().apply { mkdirs() })
        val rtB = FakeRuntime("PluginB", tempDir.resolve("b").toFile().apply { mkdirs() })
        val rtC = FakeRuntime("PluginC", tempDir.resolve("c").toFile().apply { mkdirs() })
        val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "kether-cross-async").apply { isDaemon = true } }
        try {
            // 插件 A：提供异步动作 a_async、同步动作 a_ping，以及属性读取
            rtA.run {
                KetherLoader.registerParser(scriptParser {
                    object : QuestAction<Any>() {
                        override fun process(frame: QuestContext.Frame): CompletableFuture<Any> {
                            val resolveOwner = TabooLib.activeContext().pluginId
                            val f = CompletableFuture<Any>()
                            worker.submit {
                                Thread.sleep(25L)
                                f.complete("A_ASYNC($resolveOwner)")
                            }
                            return f
                        }
                    }
                }, arrayOf("a_async"), "ns_a")

                KetherLoader.registerParser(scriptParser {
                    actionNow { "A_SYNC(${TabooLib.activeContext().pluginId})" }
                }, arrayOf("a_sync"), "ns_a")
            }

            // 插件 B：组合动作 b_combine 吃一个异步子参数（来自插件 A），并在回调体里：
            // 1. 检查 activeContext 必须是 PluginB（不能串台成发起方 PluginC！）
            // 2. 内部再嵌套 KetherShell.eval 调用插件 A 的同步动作 a_sync
            val observedCombineCtx = AtomicReference<String?>()
            rtB.run {
                KetherLoader.registerParser(combinationParser {
                    it.group(text()).apply(it) { inner ->
                        now {
                            val selfCtx = TabooLib.activeContext().pluginId
                            observedCombineCtx.set(selfCtx)
                            val nested = KetherShell.eval(
                                "a_sync",
                                ScriptOptions.builder().namespace(listOf("ns_a")).sandbox(false).build(),
                            ).get(3, TimeUnit.SECONDS)
                            "B[$selfCtx|arg=$inner|nested=$nested]"
                        }
                    }
                }, arrayOf("b_combine"), "ns_b")
            }

            // 插件 C：提供收尾动作 c_tail，检查异步跨插件交互完成后，脚本后续语句恢复为 PluginC 上下文
            rtC.run {
                KetherLoader.registerParser(scriptParser {
                    actionNow { "C_TAIL(${TabooLib.activeContext().pluginId})" }
                }, arrayOf("c_tail"), "ns_c")
            }

            val script = """
                set mid to b_combine a_async
                join [ &mid c_tail ] by "|"
            """.trimIndent()
            val result = eval(rtC, script, namespaces = listOf("ns_a", "ns_b", "ns_c"), useCache = true)
            assertEquals("PluginB", observedCombineCtx.get(), "combinationParser callback in PluginB must run under PluginB context even after async arg from PluginA")
            assertEquals("B[PluginB|arg=A_ASYNC(PluginA)|nested=A_SYNC(PluginA)]|C_TAIL(PluginC)", result)

            // 缓存依赖必须同时记录了 PluginA 和 PluginB（解析 b_combine a_async 跨两插件），卸载任意一方都能驱逐 PluginC 缓存
            assertTrue(Kether.stateFor(rtC.ctx).mainCache.scriptMap.isNotEmpty())
            rtA.close()
            assertTrue(
                Kether.stateFor(rtC.ctx).mainCache.scriptMap.isEmpty(),
                "Unloading nested dependency PluginA must evict PluginC's cached script",
            )
        } finally {
            worker.shutdownNow()
            rtC.close()
            rtB.close()
            rtA.close()
        }
    }

    @Test
    fun testMidFlightPluginUnloadCancelsPendingCrossPluginScriptWithoutHanging(@TempDir tempDir: Path) {
        val rtA = FakeRuntime("PluginA", tempDir.resolve("a").toFile().apply { mkdirs() })
        val rtB = FakeRuntime("PluginB", tempDir.resolve("b").toFile().apply { mkdirs() })
        val rtC = FakeRuntime("PluginC", tempDir.resolve("c").toFile().apply { mkdirs() })
        try {
            val gate1 = CompletableFuture<Any>()
            val gate2 = CompletableFuture<Any>()
            val afterCallerUnloadRan = AtomicBoolean(false)
            val afterTargetUnloadRan = AtomicBoolean(false)

            rtA.run {
                KetherLoader.registerParser(scriptParser {
                    object : QuestAction<Any>() {
                        override fun process(frame: QuestContext.Frame): CompletableFuture<Any> = gate1
                    }
                }, arrayOf("a_gate1"), "gate_ns")

                KetherLoader.registerParser(scriptParser {
                    object : QuestAction<Any>() {
                        override fun process(frame: QuestContext.Frame): CompletableFuture<Any> = gate2
                    }
                }, arrayOf("a_gate2"), "gate_ns")
            }

            rtB.run {
                KetherLoader.registerParser(combinationParser {
                    it.group(text()).apply(it) { v ->
                        now {
                            afterTargetUnloadRan.set(true)
                            "B:$v"
                        }
                    }
                }, arrayOf("b_wait"), "gate_ns")
            }

            rtC.run {
                KetherLoader.registerParser(scriptParser {
                    actionNow {
                        afterCallerUnloadRan.set(true)
                        "C_AFTER"
                    }
                }, arrayOf("c_after"), "gate_ns")
            }

            // 场景 1：插件 C 等待插件 B 的异步组合动作，中途卸载插件 B，随后门闩放行 -> B 回调绝不执行且脚本以 QuestCloseException 迅速结束
            val f1 = rtC.run {
                KetherShell.eval(
                    "b_wait a_gate1",
                    ScriptOptions.builder().namespace(listOf("gate_ns")).sandbox(false).useCache(false).build(),
                )
            }
            rtB.close()
            gate1.complete("released")
            val ex1 = assertThrows(ExecutionException::class.java) { f1.get(3, TimeUnit.SECONDS) }
            assertTrue(hasCause(ex1, QuestCloseException::class.java), "Expected QuestCloseException after PluginB unload, got $ex1")
            assertFalse(afterTargetUnloadRan.get(), "Unloaded PluginB's callback must NOT execute after close")

            // 场景 2：插件 C 发起脚本等待异步门闩，中途卸载发起方插件 C，随后门闩放行 -> wrapContinuation 必须立即结束 future 不挂死，后续语句不执行
            val f2 = rtC.run {
                KetherShell.eval(
                    "a_gate2\nc_after",
                    ScriptOptions.builder().namespace(listOf("gate_ns")).sandbox(false).useCache(false).build(),
                )
            }
            rtC.close()
            gate2.complete("released")
            val ex2 = assertThrows(ExecutionException::class.java) { f2.get(3, TimeUnit.SECONDS) }
            assertTrue(hasCause(ex2, QuestCloseException::class.java), "Expected QuestCloseException after caller PluginC unload, got $ex2")
            assertFalse(afterCallerUnloadRan.get(), "Unloaded caller PluginC's continuation must NOT execute after close")
        } finally {
            rtC.close()
            rtB.close()
            rtA.close()
        }
    }

    @Test
    fun testHotReloadEvictsConsumerCacheSwitchesToNewVersionAndAllowsOldClassLoaderGC(@TempDir tempDir: Path) {
        val rtConsumer = FakeRuntime("ConsumerPlugin", tempDir.resolve("consumer").toFile().apply { mkdirs() })
        val clRef: WeakReference<ClassLoader>
        try {
            // 1. 用独立 ClassLoader 模拟可卸载插件 A v1，由 ConsumerPlugin 缓存执行
            run {
                var clV1: URLClassLoader? = URLClassLoader(emptyArray(), javaClass.classLoader)
                clRef = WeakReference(clV1!!)
                val ctxV1 = PluginContext(Any(), "ReloadableA", clV1)
                ScopedContext.runWith(ctxV1) {
                    val v1ClassLoader = clV1
                    KetherLoader.registerParser(scriptParser {
                        actionNow { "v1:${v1ClassLoader.hashCode()}:${TabooLib.activeContext().pluginId}" }
                    }, arrayOf("reload_ver"), "reload_ns")
                }

                val first = eval(rtConsumer, "reload_ver", namespaces = listOf("reload_ns"), useCache = true).toString()
                assertTrue(first.startsWith("v1:"), "First run must hit v1, got $first")

                // 卸载 v1
                ctxV1.close()
                clV1.close()
                clV1 = null
            }

            // 2. 热重载：加载独立 ClassLoader 的插件 A v2 注册同名动作，ConsumerPlugin 再次执行必须无缝切到 v2
            val clV2 = URLClassLoader(emptyArray(), javaClass.classLoader)
            val ctxV2 = PluginContext(Any(), "ReloadableA", clV2)
            try {
                ScopedContext.runWith(ctxV2) {
                    KetherLoader.registerParser(scriptParser {
                        actionNow { "v2:${TabooLib.activeContext().pluginId}" }
                    }, arrayOf("reload_ver"), "reload_ns")
                }

                val second = eval(rtConsumer, "reload_ver", namespaces = listOf("reload_ns"), useCache = true)
                assertEquals("v2:ReloadableA", second, "Consumer must seamlessly pick up reloaded v2 action instead of stale cached v1")

                // 3. 验证旧版 v1 的 ClassLoader 没有任何 Kether 注册表或缓存强引用残留，可被完整 GC
                var collected = false
                for (i in 0 until 25) {
                    System.gc()
                    if (clRef.get() == null) {
                        collected = true
                        break
                    }
                    Thread.sleep(30L)
                }
                assertTrue(collected, "Unloaded plugin ClassLoader must be GC-eligible with zero Kether registry/cache leak")
            } finally {
                ctxV2.close()
                clV2.close()
            }
        } finally {
            rtConsumer.close()
        }
    }

    @Test
    fun testConcurrentCrossPluginEvalAndReloadChurnHasZeroRaces(@TempDir tempDir: Path) {
        val rtA = FakeRuntime("ConcA", tempDir.resolve("ca").toFile().apply { mkdirs() })
        val rtB = FakeRuntime("ConcB", tempDir.resolve("cb").toFile().apply { mkdirs() })
        val pool = Executors.newFixedThreadPool(6)
        try {
            rtA.run {
                KetherLoader.registerParser(scriptParser {
                    actionNow { "A:${TabooLib.activeContext().pluginId}" }
                }, arrayOf("conc_a"), "conc_ns")
            }
            rtB.run {
                KetherLoader.registerParser(combinationParser {
                    it.group(text()).apply(it) { v ->
                        now { "B:${TabooLib.activeContext().pluginId}:$v" }
                    }
                }, arrayOf("conc_b"), "conc_ns")
            }

            val errors = CopyOnWriteArrayList<Throwable>()
            val stop = AtomicBoolean(false)
            val startLatch = CountDownLatch(1)
            val doneLatch = CountDownLatch(5)

            // 4 个工作线程并发跨插件解析与执行
            repeat(4) { workerId ->
                pool.submit {
                    try {
                        startLatch.await(5, TimeUnit.SECONDS)
                        repeat(60) { iter ->
                            val out = eval(rtA, "conc_b conc_a", namespaces = listOf("conc_ns"), useCache = (iter % 2 == 0))
                            if (out != "B:ConcB:A:ConcA") {
                                errors += AssertionError("Worker $workerId iter $iter unexpected output: $out")
                            }
                        }
                    } catch (t: Throwable) {
                        errors += t
                    } finally {
                        doneLatch.countDown()
                    }
                }
            }

            // 1 个热重载抖动线程并发注册/卸载第 3 个插件，同时覆盖和恢复额外动作
            pool.submit {
                try {
                    startLatch.await(5, TimeUnit.SECONDS)
                    var cycle = 0
                    while (!stop.get() && cycle < 25) {
                        val churnCtx = PluginContext(Any(), "Churn-$cycle", javaClass.classLoader)
                        ScopedContext.runWith(churnCtx) {
                            KetherLoader.registerParser(scriptParser { actionNow { "churn-$cycle" } }, arrayOf("churn_op"), "conc_ns")
                        }
                        churnCtx.close()
                        cycle++
                    }
                } catch (t: Throwable) {
                    errors += t
                } finally {
                    doneLatch.countDown()
                }
            }

            startLatch.countDown()
            assertTrue(doneLatch.await(15, TimeUnit.SECONDS), "Concurrent cross-plugin Kether stress test timed out")
            stop.set(true)
            assertTrue(errors.isEmpty()) {
                "Concurrent cross-plugin Kether stress test failed with ${errors.size} error(s): ${errors.first().stackTraceToString()}"
            }
        } finally {
            pool.shutdownNow()
            rtB.close()
            rtA.close()
        }
    }

    @Test
    fun testLazyBuiltInParserResolvesWithoutActivePluginContext() {
        val loader = KetherLoader()
        val rc = org.tabooproject.reflex.ReflexClass.of(taboolib.module.kether.action.transform.Actions::class.java)
        for (method in rc.structure.methods) {
            if (method.name == "actionRound") {
                loader.visit(method, rc)
            }
        }
        // 在完全没有 ScopedContext 绑定的情况下首次触发懒加载内置动作，不应抛出 MissingPluginContextException
        assertNull(ScopedContext.currentOrNull())
        val result = KetherShell.eval("round 1.6", ScriptOptions()).get(5, TimeUnit.SECONDS)
        assertEquals(2L, (result as Number).toLong())
    }

    private fun hasCause(t: Throwable, target: Class<out Throwable>): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            if (target.isInstance(cur)) return true
            cur = cur.cause
        }
        return false
    }
}
