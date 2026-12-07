package taboolib.expansion

import net.bytebuddy.ByteBuddy
import net.bytebuddy.description.modifier.Visibility
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy
import net.bytebuddy.implementation.FieldAccessor
import net.bytebuddy.implementation.FixedValue
import net.bytebuddy.implementation.MethodCall
import net.bytebuddy.implementation.MethodDelegation
import net.bytebuddy.implementation.bind.annotation.FieldValue
import net.bytebuddy.implementation.bind.annotation.Pipe
import net.bytebuddy.implementation.bind.annotation.RuntimeType
import net.bytebuddy.matcher.ElementMatchers
import org.bukkit.Bukkit
import org.bukkit.craftbukkit.CraftServer
import org.bukkit.craftbukkit.entity.CraftPlayer
import org.bukkit.entity.Player
import org.bukkit.permissions.Permission
import taboolib.common.util.unsafeLazy
import taboolib.module.nms.MinecraftVersion
import taboolib.module.nms.nmsClass
import org.tabooproject.reflex.Reflex.Companion.setProperty
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Proxy

class PlayerFakeOpNMSImpl : PlayerFakeOpNMS() {

    val playerFakeOpUtil: PlayerFakeOpUtil by unsafeLazy { PlayerFakeOpUtil() }

    override fun playerFakeOp(player: Player): Player {
        return playerFakeOpUtil.createProxy(player as CraftPlayer)
    }

    override fun dispatchCommandAsOp(player: Player, command: String): Boolean {
        val craftPlayer = player as CraftPlayer
        // 尝试 NMS 派发（1.13+ Brigadier 环境）
        val h = getOrCreateDispatchHelper(craftPlayer)
        if (h != null) {
            val entityPlayer = craftPlayer.handle
            val fakeOpPlayer = playerFakeOpUtil.createProxy(craftPlayer)
            // CommandSourceStack + ALL_PERMISSIONS（NMS 层权限）
            val css = h.createCommandSourceStack.invoke(entityPlayer)
            val opCss = h.withPermission.invoke(css, h.permissionArg)
            // 替换 CommandSource，使 getBukkitSender() 返回 FakeOp 代理（Bukkit 层权限）
            val proxySource = Proxy.newProxyInstance(h.commandSourceClass.classLoader, arrayOf(h.commandSourceClass)) { _, method, args ->
                if (method.name == "getBukkitSender") fakeOpPlayer else method.invoke(entityPlayer, *(args ?: emptyArray()))
            }
            val finalCss = if (h.withSource != null) {
                h.withSource.invoke(opCss, proxySource)
            } else {
                // 1.13~1.16.5 无 withSource 方法，withPermission 已返回新实例，直接替换其 ICommandListener 字段
                opCss.setProperty(h.sourceField!!.name, proxySource)
                opCss
            }
            // NMS 同步派发
            val commands = h.getCommands.invoke(h.getServer.invoke(craftPlayer.server))
            h.dispatchCommand.invoke(commands, finalCss, command)
            return true
        }
        // 回退：无 Brigadier 的旧版本（1.12 及以下），直接用 FakeOp 代理派发
        return Bukkit.dispatchCommand(playerFakeOpUtil.createProxy(craftPlayer), command)
    }

    private fun getOrCreateDispatchHelper(craftPlayer: CraftPlayer): DispatchHelper? {
        val cached = dispatchHelper
        if (cached === UNAVAILABLE) return null
        if (cached is DispatchHelper) return cached
        return try {
            DispatchHelper.create(craftPlayer.handle, craftPlayer.server as CraftServer).also { dispatchHelper = it }
        } catch (e: Throwable) {
            e.printStackTrace()
            dispatchHelper = UNAVAILABLE
            null
        }
    }

    companion object {
        private object UNINITIALIZED
        private object UNAVAILABLE

        @Volatile
        private var dispatchHelper: Any? = UNINITIALIZED
    }

    /**
     * 缓存 NMS 命令派发所需的反射引用。
     * 方法名优先 + 签名回退，兼容 Spigot 1.13+ / Paper 1.20.6+ / Paper 1.21.8+。
     */
    class DispatchHelper(
        val createCommandSourceStack: Method,
        val withPermission: Method,
        val permissionArg: Any,
        val withSource: Method?,
        val sourceField: Field?,
        val commandSourceClass: Class<*>,
        val getServer: Method,
        val getCommands: Method,
        val dispatchCommand: Method,
    ) {
        companion object {

            private fun isCommandSourceStack(type: Class<*>): Boolean {
                if (type.isPrimitive || type == Any::class.java || type == String::class.java) return false
                return type.methods.any { m ->
                    m.name == "getBukkitSender" && m.parameterCount == 0 &&
                        org.bukkit.command.CommandSender::class.java.isAssignableFrom(m.returnType)
                }
            }

            private fun isCommandSourceInterface(type: Class<*>): Boolean {
                if (!type.isInterface) return false
                return type.methods.any { it.name == "getBukkitSender" }
            }

            fun create(entityPlayer: Any, craftServer: CraftServer): DispatchHelper {
                val epClass = entityPlayer.javaClass
                val createCSS = find(epClass, "createCommandSourceStack", "getCommandListener") {
                    it.parameterCount == 0 && isCommandSourceStack(it.returnType)
                }
                val cssClass = createCSS.returnType

                // withPermission：Mojang/Paper 名优先，其次回退到 Spigot 混淆名 (int) -> cssClass
                val withPermIntByName = cssClass.methods.firstOrNull { m ->
                    m.name == "withPermission" && m.parameterCount == 1 && m.parameterTypes[0] == Integer.TYPE && m.returnType == cssClass
                }
                val withPermSetByName = cssClass.methods.firstOrNull { m ->
                    m.name == "withPermission" && m.parameterCount == 1 && m.returnType == cssClass &&
                        m.parameterTypes[0] != Integer.TYPE &&
                        runCatching { m.parameterTypes[0].getField("ALL_PERMISSIONS") }.isSuccess
                }
                val withPerm: Method
                val permArg: Any
                when {
                    withPermIntByName != null -> {
                        withPerm = withPermIntByName
                        permArg = 4
                    }
                    withPermSetByName != null -> {
                        withPerm = withPermSetByName
                        permArg = withPermSetByName.parameterTypes[0].getField("ALL_PERMISSIONS").get(null)!!
                    }
                    else -> {
                        withPerm = find(cssClass, "withPermission", "a") {
                            it.parameterCount == 1 && it.parameterTypes[0] == Integer.TYPE && it.returnType == cssClass
                        }
                        permArg = 4
                    }
                }

                // withSource(CommandSource/ICommandListener)，1.13~1.16.5 无该方法时回退到 ICommandListener 字段
                val withSource = cssClass.methods.firstOrNull {
                    it.name == "withSource" && it.parameterCount == 1 && it.returnType == cssClass && isCommandSourceInterface(it.parameterTypes[0])
                } ?: cssClass.methods.firstOrNull {
                    it.parameterCount == 1 && it.returnType == cssClass && isCommandSourceInterface(it.parameterTypes[0])
                }
                val sourceField: Field?
                val commandSourceClass: Class<*>
                if (withSource != null) {
                    sourceField = null
                    commandSourceClass = withSource.parameterTypes[0]
                } else {
                    sourceField = cssClass.declaredFields.firstOrNull { isCommandSourceInterface(it.type) }
                        ?: error("Cannot find withSource method or ICommandListener field in ${cssClass.name}")
                    commandSourceClass = sourceField.type
                }

                // CraftServer.getServer() → MinecraftServer
                val getServer = craftServer.javaClass.getMethod("getServer")
                val mcServer = getServer.invoke(craftServer)!!

                // getCommands()：返回类型必须具备 (cssClass, String) 派发方法
                fun hasDispatchMethod(type: Class<*>): Boolean {
                    if (type.isPrimitive || type == Any::class.java) return false
                    return type.methods.any { m ->
                        m.parameterCount == 2 && m.parameterTypes[0] == cssClass && m.parameterTypes[1] == String::class.java
                    }
                }
                val getCommands = find(mcServer.javaClass, "getCommands", "vanillaCommandDispatcher") {
                    it.parameterCount == 0 && hasDispatchMethod(it.returnType)
                }

                // performPrefixedCommand / performCommand / dispatchServerCommand / a(css, String)
                val dispatch = find(getCommands.returnType, "performPrefixedCommand", "performCommand", "dispatchServerCommand", "a") {
                    it.parameterCount == 2 && it.parameterTypes[0] == cssClass && it.parameterTypes[1] == String::class.java
                }

                return DispatchHelper(createCSS, withPerm, permArg, withSource, sourceField, commandSourceClass, getServer, getCommands, dispatch)
            }

            /** 按名称优先查找，回退到签名匹配 */
            private fun find(clazz: Class<*>, vararg names: String, predicate: (Method) -> Boolean): Method {
                for (name in names) {
                    clazz.methods.firstOrNull { it.name == name && predicate(it) }?.let { return it }
                }
                return clazz.methods.firstOrNull(predicate)
                    ?: error("Cannot find method [${names.joinToString()}] in ${clazz.name}")
            }
        }
    }

    // ============================================================
    // FakeOp CraftPlayer 代理（ByteBuddy 生成）
    // ============================================================

    class PlayerFakeOpUtil {

        val playerFakeOpClass: Class<out CraftPlayer>
        val playerFakeOpConstructor: Constructor<out CraftPlayer>

        private val tempCraftPlayer = ThreadLocal<CraftPlayer>()

        init {
            // 26.1+ 非混淆服务端，Spigot/Paper 映射表为空，直接使用 Mojang Deobf 全限定名
            val entityPlayerClass = if (MinecraftVersion.isUnobfuscated) {
                Class.forName("net.minecraft.server.level.ServerPlayer")
            } else {
                nmsClass("EntityPlayer")
            }
            // Generate the bytecode of the new class, which extends CraftPlayer
            val dynamicType = ByteBuddy()
                .subclass(CraftPlayer::class.java)
                // Define the field craftPlayer to save the original CraftPlayer
                .defineField("craftPlayer", CraftPlayer::class.java, Visibility.PUBLIC)
                // Define the method hasPermission(String) always returning true
                .defineMethod("hasPermission", Boolean::class.java, Visibility.PUBLIC)
                .withParameter(String::class.java)
                .intercept(FixedValue.value(true))
                // Define the method hasPermission(Permission) always returning true
                .defineMethod("hasPermission", Boolean::class.java, Visibility.PUBLIC)
                .withParameter(Permission::class.java)
                .intercept(FixedValue.value(true))
                // Define the constructor(CraftServer, EntityPlayer, CraftPlayer) to save the original CraftPlayer in the field craftPlayer
                .defineConstructor(Visibility.PUBLIC)
                .withParameters(CraftServer::class.java, entityPlayerClass, CraftPlayer::class.java)
                .intercept(
                    MethodCall.invoke(CraftPlayer::class.java.getDeclaredConstructor(CraftServer::class.java,entityPlayerClass))
                        .withArgument(0, 1)
                        .andThen(FieldAccessor.ofField("craftPlayer").setsArgumentAt(2))
                )
                // Intercept the methods declared by CraftPlayer to the original craftPlayer
                .method(ElementMatchers.isDeclaredBy(CraftPlayer::class.java))
                .intercept(
                    MethodDelegation.withDefaultConfiguration()
                        .withBinders(Pipe.Binder.install(Forwarder::class.java))
                        .to(this)
                )
                // Intercept the method isOp() to make it always return true
                .method(ElementMatchers.named("isOp"))
                .intercept(FixedValue.value(true))
                .make()
            // CHILD_FIRST: avoid Java 16+ module restrictions (INJECTION) and AsmClassLoader interference (WRAPPER)
            playerFakeOpClass = dynamicType.load(javaClass.classLoader, ClassLoadingStrategy.Default.CHILD_FIRST).loaded
            playerFakeOpConstructor = playerFakeOpClass.getConstructor(CraftServer::class.java, entityPlayerClass, CraftPlayer::class.java)
        }

        @RuntimeType
        fun whatever(@Pipe pipe: Forwarder<Any, CraftPlayer>, @FieldValue("craftPlayer") craftPlayer: CraftPlayer?): Any {
            // When the object is being initialized, its field craftPlayer will be null, so using tempCraftPlayer instead
            return pipe.to(craftPlayer ?: tempCraftPlayer.get()!!)
        }

        fun createProxy(player: CraftPlayer): CraftPlayer {
            tempCraftPlayer.set(player)
            return try {
                playerFakeOpConstructor.newInstance(player.server, player.handle, player)
            } finally {
                tempCraftPlayer.remove()
            }
        }

        interface Forwarder<T, S> {
            fun to(target: S): T
        }
    }
}
