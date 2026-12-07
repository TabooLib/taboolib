package taboolib.platform

import org.bukkit.Bukkit
import org.bukkit.Server
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginDescriptionFile
import org.bukkit.plugin.PluginManager
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import taboolib.common.runtime.PluginContext
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

class IllegalAccessTest {

    private class FakeSpigotPluginClassLoader(
        @Suppress("unused") val description: PluginDescriptionFile,
        val seenIllegalAccess: MutableSet<String> = ConcurrentHashMap.newKeySet(),
    ) : ClassLoader(IllegalAccessTest::class.java.classLoader) {

        fun defineRelocatedBukkitPlugin(fqcn: String): Class<*> {
            val internal = fqcn.replace('.', '/')
            val cw = ClassWriter(ClassWriter.COMPUTE_FRAMES or ClassWriter.COMPUTE_MAXS)
            cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internal, null, "java/lang/Object", arrayOf("org/bukkit/plugin/Plugin"))
            // Field: name
            cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_FINAL, "pluginName", "Ljava/lang/String;", null, null).visitEnd()
            // Constructor(String)
            val ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(Ljava/lang/String;)V", null, null)
            ctor.visitCode()
            ctor.visitVarInsn(Opcodes.ALOAD, 0)
            ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            ctor.visitVarInsn(Opcodes.ALOAD, 0)
            ctor.visitVarInsn(Opcodes.ALOAD, 1)
            ctor.visitFieldInsn(Opcodes.PUTFIELD, internal, "pluginName", "Ljava/lang/String;")
            ctor.visitInsn(Opcodes.RETURN)
            ctor.visitMaxs(0, 0)
            ctor.visitEnd()
            // getName()
            val getName = cw.visitMethod(Opcodes.ACC_PUBLIC, "getName", "()Ljava/lang/String;", null, null)
            getName.visitCode()
            getName.visitVarInsn(Opcodes.ALOAD, 0)
            getName.visitFieldInsn(Opcodes.GETFIELD, internal, "pluginName", "Ljava/lang/String;")
            getName.visitInsn(Opcodes.ARETURN)
            getName.visitMaxs(0, 0)
            getName.visitEnd()
            cw.visitEnd()
            val bytes = cw.toByteArray()
            return defineClass(fqcn, bytes, 0, bytes.size)
        }
    }

    @Test
    fun testIllegalAccessInjectsSeenSetBidirectionallyForRelocatedBootBukkitPlugins() {
        val descA = PluginDescriptionFile("AlphaPlugin", "1.0.0", "com.alpha.boot.BukkitPlugin")
        val descB = PluginDescriptionFile("BetaPlugin", "1.0.0", "com.beta.boot.BukkitPlugin")
        val clA = FakeSpigotPluginClassLoader(descA)
        val clB = FakeSpigotPluginClassLoader(descB)
        val pluginA = clA.defineRelocatedBukkitPlugin("com.alpha.boot.BukkitPlugin")
            .getConstructor(String::class.java).newInstance("AlphaPlugin") as Plugin
        val pluginB = clB.defineRelocatedBukkitPlugin("com.beta.boot.BukkitPlugin")
            .getConstructor(String::class.java).newInstance("BetaPlugin") as Plugin

        val pm = Proxy.newProxyInstance(
            PluginManager::class.java.classLoader,
            arrayOf(PluginManager::class.java)
        ) { _, method, _ ->
            if (method.name == "getPlugins") arrayOf(pluginA, pluginB) else null
        } as PluginManager

        val server = Proxy.newProxyInstance(
            Server::class.java.classLoader,
            arrayOf(Server::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getPluginManager" -> pm
                "getName" -> "MockSpigot"
                "getVersion" -> "1.21"
                "getLogger" -> java.util.logging.Logger.getLogger("IllegalAccessTest")
                else -> null
            }
        } as Server

        val serverField = Bukkit::class.java.getDeclaredField("server")
        serverField.isAccessible = true
        val prevServer = serverField.get(null)
        val ctxA = PluginContext("AlphaPlugin", "1.0.0", null, File("AlphaPlugin.jar"), clA, pluginA)
        try {
            serverField.set(null, server)
            IllegalAccess.inject(ctxA)
            assertTrue(clA.seenIllegalAccess.contains("BetaPlugin"), "Alpha 的 seenIllegalAccess 应包含 BetaPlugin")
            assertTrue(clB.seenIllegalAccess.contains("AlphaPlugin"), "Beta 的 seenIllegalAccess 应双向包含 AlphaPlugin")
        } finally {
            ctxA.close()
            serverField.set(null, prevServer)
        }
    }
}
