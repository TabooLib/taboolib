package taboolib.module.kether

import com.google.common.collect.ImmutableList
import com.google.common.collect.ListMultimap
import com.google.common.collect.MultimapBuilder
import com.google.common.collect.Multimaps
import taboolib.common.platform.function.warning
import taboolib.common.util.t
import taboolib.common5.Coerce
import taboolib.library.kether.ExitStatus
import taboolib.library.kether.Quest
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/**
 * TabooLibKotlin
 * taboolib.module.ketherx.Workspace
 *
 * @author sky
 * @since 2021/1/26 3:26 下午
 */
@Suppress("UnstableApiUsage")
class Workspace(val file: File, val extension: String = ".ks", val namespace: List<String> = emptyList()) {

    val scripts: MutableMap<String, Script> = ConcurrentHashMap()
    val scriptsSetting: MutableMap<String, Map<String, Any?>> = ConcurrentHashMap()
    val runningScripts: ListMultimap<String, ScriptContext> = Multimaps.synchronizedListMultimap(
        MultimapBuilder.hashKeys().arrayListValues().build<String, ScriptContext>()
    )

    fun loadAll() {
        loadScripts()
        loadSettings()
        scripts.forEach {
            if (Coerce.toBoolean(scriptsSetting[it.value.id]?.get("autostart"))) {
                runScript(UUID.randomUUID().toString(), ScriptContext.create(it.value))
            }
        }
    }

    fun loadSettings() {
        scriptsSetting.clear()
        scripts.values.forEach { quest ->
            val context = ScriptContext.create(quest)
            quest.getBlock("settings").ifPresent {
                it.actions.forEach { action ->
                    action.process(context.rootFrame())
                }
            }
            scriptsSetting[quest.id] = context.rootFrame().deepVars()
        }
    }

    fun loadScripts() {
        if (!file.exists()) {
            file.mkdirs()
        }
        scripts.clear()
        val loader = KetherScriptLoader()
        val folder = file.toPath()
        val scriptMap = HashMap<String, Quest>()
        if (java.nio.file.Files.notExists(folder)) {
            java.nio.file.Files.createDirectories(folder)
        }
        java.nio.file.Files.walk(folder).use { stream ->
            val iterator = stream.iterator()
            while (iterator.hasNext()) {
                val path = iterator.next()
                if (!java.nio.file.Files.isDirectory(path)) {
                    try {
                        val name = folder.relativize(path).toString().replace(File.separatorChar, '.')
                        if (name.endsWith(extension)) {
                            val text = path.toFile().readText(StandardCharsets.UTF_8).lines()
                            val bytes = text.mapNotNull { if (it.trim().startsWith("#")) null else it }.joinToString("\n").toByteArray(StandardCharsets.UTF_8)
                            scriptMap[name] = loader.load(ScriptService, name, bytes, namespace)
                        }
                    } catch (e: Exception) {
                        warning(
                            """
                                解析 Kether 语句时发生了意外的异常：
                                Unexpected exception while parsing kether script:
                            """.t()
                        )
                        e.localizedMessage?.split('\n')?.forEach { warning(it) }
                    }
                }
            }
        }
        scripts.putAll(scriptMap)
    }

    fun cancelAll() {
        getRunningScript().forEach { terminateScript(it) }
    }

    fun getRunningScript(): List<ScriptContext> {
        return synchronized(runningScripts) {
            ImmutableList.copyOf(runningScripts.values())
        }
    }

    fun runScript(id: String, context: ScriptContext): CompletableFuture<Any> {
        context.id = id
        runningScripts.put(id, context)
        return context.runActions().also { it.whenComplete { _, _ -> runningScripts.remove(id, context) } }
    }

    fun terminateScript(context: ScriptContext) {
        if (!context.exitStatus.isPresent) {
            context.setExitStatus(ExitStatus.paused())
            runningScripts.remove(context.id, context)
            context.rootFrame().close()
        }
    }
}