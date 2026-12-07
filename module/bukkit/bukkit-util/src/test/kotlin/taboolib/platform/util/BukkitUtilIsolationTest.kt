package taboolib.platform.util

import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.entity.Entity
import org.bukkit.event.block.Action
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.player.AsyncPlayerChatEvent
import org.bukkit.event.player.PlayerEditBookEvent
import org.bukkit.event.player.PlayerInteractAtEntityEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.bukkit.util.Vector
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import taboolib.common.TabooLib
import taboolib.common.event.InternalEventBus
import taboolib.common.platform.KernelScoped
import taboolib.common.runtime.ScopedContext
import taboolib.platform.event.PlayerJumpEvent
import taboolib.platform.event.PlayerWorldContactEvent
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 6.5 共享核 `bukkit-util` 多插件上下文隔离、热卸载清理与 `@KernelScoped` 事件回归测试。
 */
class BukkitUtilIsolationTest {

    @TempDir
    lateinit var tempDir: Path

    @BeforeEach
    fun setUp() {
        UtilTestHarness.installMockServer()
        ChatListener.inputs.clear()
        BookListener.inputs.clear()
        PlayerJumpEvent.baffle.resetAll()
    }

    @AfterEach
    fun tearDown() {
        ChatListener.inputs.clear()
        BookListener.inputs.clear()
        PlayerJumpEvent.baffle.resetAll()
    }

    @Test
    fun testKernelScopedAnnotationsPresentOnSharedUtilListeners() {
        assertTrue(ChatListener::class.java.isAnnotationPresent(KernelScoped::class.java))
        assertTrue(BookListener::class.java.isAnnotationPresent(KernelScoped::class.java))
        assertTrue(PlayerSessionLifecycle::class.java.isAnnotationPresent(KernelScoped::class.java))
        assertTrue(PlayerJumpEvent.Companion::class.java.isAnnotationPresent(KernelScoped::class.java))
    }

    @Test
    fun testBukkitChatMultiPluginCaptureOverwriteUnloadAndQuitCleanup() {
        val execA = UtilTestHarness.ControllableExecutor(queueDelayedTasks = true)
        val execB = UtilTestHarness.ControllableExecutor(queueDelayedTasks = true)
        val sessionA = UtilTestHarness.createPluginSession("ChatPluginA", tempDir, execA)
        val sessionB = UtilTestHarness.createPluginSession("ChatPluginB", tempDir, execB)
        try {
            val p1 = UtilTestHarness.createMockPlayer("Alice")
            val p2 = UtilTestHarness.createMockPlayer("Bob")
            val pShared = UtilTestHarness.createMockPlayer("Shared")
            val pQuit = UtilTestHarness.createMockPlayer("Quitter")

            val captured = mutableListOf<String>()

            // 1. 插件 A 监听 p1 / pShared / pQuit，插件 B 监听 p2 并覆盖 pShared
            ScopedContext.runWith(sessionA.context) {
                p1.player.nextChat { msg -> captured += "A:${TabooLib.activeContext().pluginId}:$msg" }
                pShared.player.nextChat { msg -> captured += "A-OLD:${TabooLib.activeContext().pluginId}:$msg" }
                pQuit.player.nextChat { msg -> captured += "QUIT-SHOULD-NOT-FIRE:$msg" }
            }
            ScopedContext.runWith(sessionB.context) {
                p2.player.nextChat { msg -> captured += "B:${TabooLib.activeContext().pluginId}:$msg" }
                pShared.player.nextChat { msg -> captured += "B-WIN:${TabooLib.activeContext().pluginId}:$msg" }
            }

            // 2. 玩家退出立即清理该玩家捕获，不影响他人
            ChatListener.e(PlayerQuitEvent(pQuit.player, ""))
            assertFalse(ChatListener.inputs.containsKey(pQuit.name))
            assertTrue(ChatListener.inputs.containsKey(p1.name))

            // 3. 无活跃上下文派发聊天事件 -> 精确路由并恢复各自 PluginContext
            val chat1 = AsyncPlayerChatEvent(true, p1.player, "helloA", mutableSetOf())
            val chat2 = AsyncPlayerChatEvent(true, p2.player, "helloB", mutableSetOf())
            ChatListener.e(chat1)
            ChatListener.e(chat2)
            assertTrue(chat1.isCancelled)
            assertTrue(chat2.isCancelled)
            assertEquals(listOf("A:ChatPluginA:helloA", "B:ChatPluginB:helloB"), captured)
            assertNull(TabooLib.activeContextOrNull())

            // 4. 插件 A 重新注册 p1 后直接卸载 -> 立即清理 p1，绝不误删插件 B 覆盖的 pShared
            ScopedContext.runWith(sessionA.context) {
                p1.player.nextChat { captured += "CLOSED-A" }
            }
            assertTrue(ChatListener.inputs.containsKey(p1.name))
            sessionA.context.close()

            assertFalse(ChatListener.inputs.containsKey(p1.name), "Closed plugin's chat capture must be evicted immediately")
            assertTrue(ChatListener.inputs.containsKey(pShared.name), "PluginA unload must NOT evict PluginB's entry on same player")

            // 已卸载插件的玩家的聊天不再被取消也不执行回调
            val chatAfterClose = AsyncPlayerChatEvent(true, p1.player, "normalChat", mutableSetOf())
            ChatListener.e(chatAfterClose)
            assertFalse(chatAfterClose.isCancelled)

            // 插件 B 覆盖的 pShared 仍可正常在 ChatPluginB 上下文中触发
            val chatShared = AsyncPlayerChatEvent(true, pShared.player, "forB", mutableSetOf())
            ChatListener.e(chatShared)
            assertTrue(chatShared.isCancelled)
            assertEquals("B-WIN:ChatPluginB:forB", captured.last())

            // 5. 回归：已关闭上下文调用 nextChat 不得向 inputs 写入脏条目或覆盖活跃插件
            ScopedContext.runWith(sessionB.context) {
                p1.player.nextChat { captured += "LIVE-B:$it" }
            }
            ScopedContext.runWith(sessionA.context) {
                p1.player.nextChat { captured += "ZOMBIE-A:$it" }
            }
            assertSame(sessionB.context, ChatListener.inputs[p1.name]?.owner)
            ChatListener.e(AsyncPlayerChatEvent(true, p1.player, "stillB", mutableSetOf()))
            assertEquals("LIVE-B:stillB", captured.last())
        } finally {
            runCatching { sessionA.context.close() }
            runCatching { sessionB.context.close() }
        }
    }

    @Test
    fun testBukkitChatReuseTimeoutAndCancelNextChat() {
        val exec = UtilTestHarness.ControllableExecutor(queueDelayedTasks = true)
        val session = UtilTestHarness.createPluginSession("ChatTimeoutPlugin", tempDir, exec)
        try {
            val player = UtilTestHarness.createMockPlayer("TimerUser").player
            var reuseCount = 0
            val timeoutCtx = AtomicReference<String>("")
            val cancelVal = AtomicReference<String>("")

            // 1. nextChat(func, reuse): second registration invokes reuse
            ScopedContext.runWith(session.context) {
                player.nextChat({ cancelVal.set("CB:${TabooLib.activeContext().pluginId}:$it") }, reuse = { reuseCount++ })
                player.nextChat({ fail("Should not replace active capture") }, reuse = { reuseCount++ })
            }
            assertEquals(1, reuseCount)

            // 2. cancelNextChat(execute = true) runs callback with "" under owner context
            player.cancelNextChat(execute = true)
            assertEquals("CB:ChatTimeoutPlugin:", cancelVal.get())
            assertFalse(ChatListener.inputs.containsKey(player.name))

            // 3. nextChatInTick timeout triggers under owner context when unanswered
            ScopedContext.runWith(session.context) {
                player.nextChatInTick(
                    tick = 20,
                    func = { fail("Should time out") },
                    timeout = { timeoutCtx.set("TIMEOUT:${TabooLib.activeContext().pluginId}") }
                )
            }
            assertEquals(1, exec.queuedTasks.size)
            exec.runQueued()
            assertEquals("TIMEOUT:ChatTimeoutPlugin", timeoutCtx.get())
            assertFalse(ChatListener.inputs.containsKey(player.name))

            // 4. nextChatInTick does NOT fire timeout after ctx.close()
            timeoutCtx.set("")
            ScopedContext.runWith(session.context) {
                player.nextChatInTick(
                    tick = 20,
                    func = {},
                    timeout = { timeoutCtx.set("SHOULD_NOT_TIMEOUT") }
                )
            }
            session.context.close()
            exec.runQueued()
            assertEquals("", timeoutCtx.get())
        } finally {
            runCatching { session.context.close() }
        }
    }

    @Test
    fun testBukkitBookMultiPluginContextDisposableReusableUnloadAndQuit() {
        val execA = UtilTestHarness.ControllableExecutor(queueDelayedTasks = false)
        val execB = UtilTestHarness.ControllableExecutor(queueDelayedTasks = false)
        val sessionA = UtilTestHarness.createPluginSession("BookPluginA", tempDir, execA)
        val sessionB = UtilTestHarness.createPluginSession("BookPluginB", tempDir, execB)
        try {
            val pA = UtilTestHarness.createMockPlayer("BookUserA")
            val pB = UtilTestHarness.createMockPlayer("BookUserB")
            val pQuit = UtilTestHarness.createMockPlayer("BookQuitter")

            val capturedA = mutableListOf<String>()
            val capturedB = mutableListOf<String>()

            // 1. 插件 A 注册一次性书本（disposable=true），插件 B 注册可复用书本（disposable=false）
            ScopedContext.runWith(sessionA.context) {
                pA.player.inputBook("EditA", disposable = true, content = listOf("init")) { lines ->
                    capturedA += "${TabooLib.activeContext().pluginId}:${lines.joinToString("|")}"
                }
                pQuit.player.inputBook("QuitBook", disposable = true) {
                    capturedA += "QUIT_SHOULD_NOT_FIRE"
                }
            }
            ScopedContext.runWith(sessionB.context) {
                pB.player.inputBook("EditB", disposable = false) { lines ->
                    capturedB += "${TabooLib.activeContext().pluginId}:${lines.joinToString("|")}"
                }
            }

            assertTrue(BookListener.inputs.containsKey(pA.name))
            assertTrue(BookListener.inputs.containsKey(pB.name))
            assertTrue(pA.playerInventory.hasItem(1) { it.hasLore(BookListener.regex[0]) })

            // 2. 退出清理
            BookListener.onQuit(PlayerQuitEvent(pQuit.player, ""))
            assertFalse(BookListener.inputs.containsKey(pQuit.name))

            // 3. 编辑一次性书本 -> 在 BookPluginA 上下文回调、移除条目、销毁背包书本
            val oldMeta = UtilTestHarness.createMockBookMeta(emptyList(), emptyList())
            val metaA = UtilTestHarness.createMockBookMeta(
                listOf(BookListener.regex[0], BookListener.regex[1]),
                listOf("§0Hello\nWorld")
            )
            BookListener.onPlayerEditBookEvent(PlayerEditBookEvent(pA.player, 0, oldMeta, metaA, false))
            assertEquals(listOf("BookPluginA:Hello|World"), capturedA)
            assertFalse(BookListener.inputs.containsKey(pA.name))
            assertFalse(pA.playerInventory.hasItem(1) { it.hasLore(BookListener.regex[0]) }, "Disposable book must be removed after edit")

            // 4. 编辑可复用书本 -> 在 BookPluginB 上下文回调且可多次触发
            val metaB = UtilTestHarness.createMockBookMeta(
                listOf(BookListener.regex[0], BookListener.regex[2]),
                listOf("First")
            )
            BookListener.onPlayerEditBookEvent(PlayerEditBookEvent(pB.player, 0, oldMeta, metaB, false))
            BookListener.onPlayerEditBookEvent(PlayerEditBookEvent(pB.player, 0, oldMeta, metaB, false))
            assertEquals(listOf("BookPluginB:First", "BookPluginB:First"), capturedB)
            assertTrue(BookListener.inputs.containsKey(pB.name))

            // 非捕获书本被忽略
            val unrelatedMeta = UtilTestHarness.createMockBookMeta(listOf("Other Lore"), listOf("Ignored"))
            BookListener.onPlayerEditBookEvent(PlayerEditBookEvent(pB.player, 0, oldMeta, unrelatedMeta, false))
            assertEquals(2, capturedB.size)

            // 5. 插件 A 再次注册后卸载 -> 立即清理且不影响插件 B
            ScopedContext.runWith(sessionA.context) {
                pA.player.inputBook("PendingA", disposable = true) { capturedA += "SHOULD_NOT_RUN" }
            }
            assertTrue(BookListener.inputs.containsKey(pA.name))
            sessionA.context.close()
            assertFalse(BookListener.inputs.containsKey(pA.name), "PluginA unload must evict pending book capture")
            assertTrue(BookListener.inputs.containsKey(pB.name), "PluginB book capture must survive PluginA unload")

            BookListener.onPlayerEditBookEvent(PlayerEditBookEvent(pA.player, 0, oldMeta, metaA, false))
            assertEquals(1, capturedA.size)

            // 6. 回归：已关闭插件调用 inputBook 不得覆盖活跃插件 B 的捕获项
            ScopedContext.runWith(sessionA.context) {
                pB.player.inputBook("ZombieBook", disposable = true) { capturedA += "ZOMBIE_BOOK" }
            }
            assertSame(sessionB.context, BookListener.inputs[pB.name]?.owner)
        } finally {
            runCatching { sessionA.context.close() }
            runCatching { sessionB.context.close() }
        }
    }

    @Test
    fun testPlayerJumpEventTriggerBoundariesBaffleCancelAndQuitReset() {
        val jumper = UtilTestHarness.createMockPlayer("Jumper")
        val other = UtilTestHarness.createMockPlayer("OtherJumper")
        val jumped = mutableListOf<String>()
        var shouldCancel = false

        val listener = InternalEventBus.listen<PlayerJumpEvent> { e ->
            jumped += e.player.name
            if (shouldCancel) {
                e.isCancelled = true
            }
        }
        try {
            fun move(p: UtilTestHarness.MockPlayerState, deltaY: Double): PlayerMoveEvent {
                val from = Location(p.world, 0.0, 64.0, 0.0)
                val to = Location(p.world, 0.0, 64.0 + deltaY, 0.0)
                val event = PlayerMoveEvent(p.player, from, to)
                PlayerJumpEvent.onMove(event)
                return event
            }

            // 1. 边界条件：台阶 (+0.5) / 低于阈值 (+0.419) / 飞行 / 旁观模式 不触发跳跃
            move(jumper, 0.5)
            move(jumper, 0.419)
            move(jumper, 0.2)
            jumper.isFlying = true
            move(jumper, 0.42)
            jumper.isFlying = false
            jumper.gameMode = GameMode.SPECTATOR
            move(jumper, 0.42)
            jumper.gameMode = GameMode.SURVIVAL
            assertTrue(jumped.isEmpty(), "Non-jump movements, flying, and spectator must not fire PlayerJumpEvent")

            // 2. 正常起跳 (+0.42 > 0.419) 触发，且 350ms 节流期间同玩家连续移动不再重复触发
            move(jumper, 0.42)
            move(jumper, 0.42)
            assertEquals(listOf("Jumper"), jumped)

            // 另一名玩家不受节流影响
            move(other, 0.42)
            assertEquals(listOf("Jumper", "OtherJumper"), jumped)

            // 3. PlayerQuitEvent 重置节流，允许再次触发
            PlayerJumpEvent.onQuit(PlayerQuitEvent(jumper.player, ""))
            shouldCancel = true
            val cancelledMove = move(jumper, 0.42)
            assertEquals(listOf("Jumper", "OtherJumper", "Jumper"), jumped)
            assertEquals(cancelledMove.from, cancelledMove.to, "Cancelling PlayerJumpEvent must reset destination to from")

            // 取消跳跃同时重置节流，下一次可立即再次触发
            shouldCancel = false
            move(jumper, 0.42)
            assertEquals(4, jumped.size)
        } finally {
            listener.cancel()
        }
    }

    @Test
    fun testPlayerWorldContactEventFlagsAndKernelBindingsDispatch() {
        val playerState = UtilTestHarness.createMockPlayer("Interactor")
        val player = playerState.player
        val targetEntity = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Entity::class.java)) { _, m, _ ->
            if (m.name == "getName") "Target" else null
        } as Entity
        val targetBlock = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Block::class.java)) { _, m, _ ->
            if (m.name == "getType") Material.STONE else null
        } as Block

        // 1. 验证各 Action 布尔标记语义
        val leftAir = PlayerInteractEvent(player, Action.LEFT_CLICK_AIR, ItemStack(Material.STICK), null, BlockFace.SELF, EquipmentSlot.HAND)
        val evLeftAir = PlayerWorldContactEvent(player, PlayerWorldContactEvent.Action.LeftClickBlock(EquipmentSlot.HAND, null, BlockFace.SELF, leftAir))
        assertTrue(evLeftAir.isLeftClick)
        assertTrue(evLeftAir.isLeftClickBlock)
        assertTrue(evLeftAir.isLeftClickAir)
        assertFalse(evLeftAir.isLeftClickNotAir)
        assertTrue(evLeftAir.isMainHand)
        assertFalse(evLeftAir.isOffHand)

        val rightBlock = PlayerInteractEvent(player, Action.RIGHT_CLICK_BLOCK, ItemStack(Material.STICK), targetBlock, BlockFace.UP, EquipmentSlot.OFF_HAND)
        val evRightBlock = PlayerWorldContactEvent(player, PlayerWorldContactEvent.Action.RightClickBlock(EquipmentSlot.OFF_HAND, targetBlock, BlockFace.UP, rightBlock))
        assertTrue(evRightBlock.isRightClick)
        assertTrue(evRightBlock.isRightClickNotAir)
        assertFalse(evRightBlock.isRightClickAir)
        assertTrue(evRightBlock.isOffHand)

        val physInteract = PlayerInteractEvent(player, Action.PHYSICAL, null, targetBlock, BlockFace.UP)
        val evPhysical = PlayerWorldContactEvent(player, PlayerWorldContactEvent.Action.Physical(targetBlock, BlockFace.UP, physInteract))
        assertTrue(evPhysical.isPhysical)
        assertFalse(evPhysical.isMainHand)
        assertFalse(evPhysical.isOffHand)

        // 2. 验证通过 KernelBindings 注册底层 Bukkit 监听、过滤非普攻伤害并透传取消状态
        val session = UtilTestHarness.createPluginSession("ContactPlugin", tempDir)
        val contacts = mutableListOf<String>()
        val busListener = InternalEventBus.listen<PlayerWorldContactEvent> { e ->
            contacts += e.action::class.java.simpleName
            e.isCancelled = true
        }
        try {
            assertTrue(PlayerWorldContactEvent.isListened)
            val onEnable = PlayerWorldContactEvent.Companion::class.java.getDeclaredMethod("onEnable").apply {
                isAccessible = true
            }
            ScopedContext.runWith(session.context) {
                onEnable.invoke(PlayerWorldContactEvent.Companion)
            }
            assertTrue(UtilTestHarness.registeredEventHooks.size >= 3, "Expected 3 Bukkit hooks via KernelBindings")

            // ENTITY_ATTACK -> triggers LeftClickEntity and cancels damage event
            @Suppress("DEPRECATION")
            val attackEvent = EntityDamageByEntityEvent(player, targetEntity, EntityDamageEvent.DamageCause.ENTITY_ATTACK, 5.0)
            org.bukkit.Bukkit.getPluginManager().callEvent(attackEvent)
            assertTrue(attackEvent.isCancelled)

            // PROJECTILE -> ignored
            @Suppress("DEPRECATION")
            val projEvent = EntityDamageByEntityEvent(player, targetEntity, EntityDamageEvent.DamageCause.PROJECTILE, 5.0)
            org.bukkit.Bukkit.getPluginManager().callEvent(projEvent)
            assertFalse(projEvent.isCancelled)

            // PlayerInteractEvent (RIGHT_CLICK_BLOCK) -> triggers RightClickBlock and cancels
            org.bukkit.Bukkit.getPluginManager().callEvent(rightBlock)
            assertTrue(rightBlock.isCancelled)

            // PlayerInteractAtEntityEvent -> triggers RightClickEntity and cancels
            val interactEntity = PlayerInteractAtEntityEvent(player, targetEntity, Vector(0, 1, 0), EquipmentSlot.HAND)
            org.bukkit.Bukkit.getPluginManager().callEvent(interactEntity)
            assertTrue(interactEntity.isCancelled)

            assertEquals(listOf("LeftClickEntity", "RightClickBlock", "RightClickEntity"), contacts)
        } finally {
            busListener.cancel()
            session.context.close()
        }
    }

    @Test
    fun testPlayerWorldContactEventHostHandoffSurvivesFirstPluginUnload() {
        val sessionA = UtilTestHarness.createPluginSession("ContactHostA", tempDir)
        val sessionB = UtilTestHarness.createPluginSession("ContactHostB", tempDir)
        val contacts = AtomicInteger(0)
        val busListener = InternalEventBus.listen<PlayerWorldContactEvent> {
            contacts.incrementAndGet()
        }
        try {
            val onEnable = PlayerWorldContactEvent.Companion::class.java.getDeclaredMethod("onEnable").apply {
                isAccessible = true
            }
            ScopedContext.runWith(sessionA.context) { onEnable.invoke(PlayerWorldContactEvent.Companion) }
            ScopedContext.runWith(sessionB.context) { onEnable.invoke(PlayerWorldContactEvent.Companion) }

            val hooksBeforeUnload = UtilTestHarness.registeredEventHooks.size
            // 卸载初始宿主插件 A -> KernelBindings 交接至存活插件 B
            sessionA.context.close()
            assertTrue(
                UtilTestHarness.registeredEventHooks.size > hooksBeforeUnload,
                "Host handoff to PluginB must remount PlayerWorldContactEvent Bukkit listeners on PluginB"
            )

            val player = UtilTestHarness.createMockPlayer("HandoffUser").player
            val rightAir = PlayerInteractEvent(player, Action.RIGHT_CLICK_AIR, ItemStack(Material.STICK), null, BlockFace.SELF, EquipmentSlot.HAND)
            // 只触发属于存活插件 B 的 hook（模拟 Bukkit 注销旧插件 A 的监听后）
            val activeHooks = UtilTestHarness.registeredEventHooks.filter { it.plugin.name == "ContactHostB" }
            assertEquals(3, activeHooks.size)
            activeHooks.filter { it.eventClass.isInstance(rightAir) }.forEach { it.executor.execute(it.listener, rightAir) }
            assertEquals(1, contacts.get(), "PlayerWorldContactEvent must keep firing via PluginB after PluginA unloads")
        } finally {
            busListener.cancel()
            runCatching { sessionA.context.close() }
            runCatching { sessionB.context.close() }
        }
    }
}
