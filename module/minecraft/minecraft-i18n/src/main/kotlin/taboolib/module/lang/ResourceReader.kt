@file:Suppress("DEPRECATION")

package taboolib.module.lang

import taboolib.common.TabooLib
import taboolib.common.io.newFile
import taboolib.common.io.getRunningResourcesInJar
import taboolib.common.platform.function.submitAsync
import taboolib.common.platform.function.warning
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common.util.replaceWithOrder
import taboolib.common.util.t
import taboolib.common5.FileWatcher
import taboolib.library.configuration.ConfigurationSection
import taboolib.module.configuration.Configuration
import taboolib.module.configuration.SecuredFile
import java.io.File
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.concurrent.ConcurrentHashMap

/**
 * TabooLib
 * taboolib.module.lang.ResourceReader
 *
 * @author sky
 * @since 2021/6/21 11:48 下午
 */
class ResourceReader @JvmOverloads constructor(
    val clazz: Class<*>,
    val migrate: Boolean = true,
    val ctx: PluginContext = TabooLib.activeContext(),
) {

    val files = ConcurrentHashMap<String, LanguageFile>()
    val dateFormat by lazy { SimpleDateFormat("yyyy/MM/dd HH:mm") }

    init {
        val state = Language.stateFor(ctx)
        val resources = getRunningResourcesInJar(ctx)
        val codes = synchronized(state.reloadLock) { state.languageCode.toList() }
        codes.forEach { code ->
            val fileName = resources.keys.firstOrNull {
                it.startsWith("${state.path}/$code.") || it == "${state.path}/$code"
            }
            val bytes = fileName?.let { resources[it] }
            if (fileName != null && bytes != null) {
                val nodes = ConcurrentHashMap<String, Type>()
                val source = bytes.toString(StandardCharsets.UTF_8)
                val fileType = Configuration.getTypeFromExtension(fileName.substringAfterLast('.'))
                val sourceFile = Configuration.loadFromString(source, fileType)
                // 加载内存中的原件
                loadNodes(sourceFile, nodes, code)
                // 释放文件
                val file = newFile(state.releasePath.replaceWithOrder(ctx.pluginId, fileName.substringAfterLast('/')))
                if (file.length() == 0L) {
                    file.writeBytes(bytes)
                }
                // 移除文件监听
                if (state.enableFileWatcher) {
                    FileWatcher.INSTANCE.removeListener(file)
                }
                if (file.length() != bytes.size.toLong() || !file.readBytes().contentEquals(bytes)) {
                    val exists = HashMap<String, Type>()
                    // 加载文件
                    loadNodes(Configuration.loadFromFile(file), exists, code)
                    // 检查缺失
                    val missingKeys = nodes.keys.filter { !exists.containsKey(it) }
                    if (missingKeys.isNotEmpty() && migrate) {
                        // 更新文件
                        migrateFile(missingKeys, sourceFile, file)
                    }
                    nodes.putAll(exists)
                }
                val langFile = LanguageFile(file, nodes)
                files[code] = langFile
                // 文件变动监听（绑定 ownerCtx 并在卸载时注销）
                if (state.enableFileWatcher) {
                    FileWatcher.INSTANCE.addSimpleListener(file) { _ ->
                        if (ctx.isClosed) return@addSimpleListener
                        ScopedContext.runWith(ctx) {
                            val fresh = HashMap<String, Type>()
                            loadNodes(sourceFile, fresh, code)
                            loadNodes(Configuration.loadFromFile(file), fresh, code)
                            langFile.nodes.putAll(fresh)
                            langFile.nodes.keys.retainAll(fresh.keys)
                        }
                    }
                    ctx.addCloseable(AutoCloseable {
                        runCatching { FileWatcher.INSTANCE.removeListener(file) }
                    })
                }
            } else {
                val file = fileName?.let { "$code.${it.substringAfterLast('.')}" } ?: code
                warning(
                    """
                        未能找到语言文件: $file
                        Missing language file: $file
                    """.t(),
                    ctx = ctx
                )
            }
        }
    }

    /**
     * 从配置文件中加载语言节点
     *
     * @param file 配置文件对象
     * @param nodesMap 用于存储加载的节点的映射
     * @param code 语言代码
     */
    fun loadNodes(file: Configuration, nodesMap: MutableMap<String, Type>, code: String) {
        // 加载节点
        file.getKeys(false).forEach { node ->
            when (val obj = file[node]) {
                // 列表
                is List<*> -> {
                    nodesMap[node] = TypeList(obj.mapNotNull { sub ->
                        if (sub is Map<*, *>) {
                            loadNode(sub.mapNotNull { (k, v) -> if (k != null && v != null) k.toString() to v else null }.toMap(), code, node)
                        } else {
                            TypeText(sub.toString())
                        }
                    })
                }
                // 嵌套
                is ConfigurationSection -> {
                    val type = loadNode(obj.getValues(false).mapNotNull { (k, v) -> if (v != null) k to v else null }.toMap(), code, node)
                    if (type != null) {
                        nodesMap[node] = type
                    }
                }
                // 其他
                else -> nodesMap[node] = TypeText(obj.toString())
            }
        }
    }

    /**
     * 从映射中加载语言节点
     *
     * @param map 包含节点信息的映射
     * @param code 语言代码
     * @param node 节点名称（可为空）
     * @return 加载的语言类型实例，如果加载失败则返回 null
     */
    private fun loadNode(map: Map<String, Any>, code: String, node: String?): Type? {
        val state = Language.stateFor(ctx)
        return if (map.containsKey("type") || map.containsKey("==")) {
            val type = (map["type"] ?: map["=="]).toString().lowercase()
            val typeInstance = state.languageType[type]?.getDeclaredConstructor()?.newInstance()
            if (typeInstance != null) {
                typeInstance.init(map)
            } else {
                warning(
                    """
                        不支持的语言文件类型: $node > $type ($code)
                        Unsupported language type: $node > $type ($code)
                    """.t(),
                    ctx = ctx
                )
            }
            typeInstance
        } else {
            warning(
                """
                    语言文件类型缺失: $node ($code)
                    Missing language type: $map ($code)
                """.t(),
                ctx = ctx
            )
            null
        }
    }

    /**
     * 迁移文件，将缺失的键值对添加到目标文件中
     *
     * @param missing 缺失的键列表
     * @param source 源配置对象，包含所有键值对
     * @param file 目标文件，用于追加缺失的键值对
     */
    @Suppress("DEPRECATION")
    private fun migrateFile(missing: List<String>, source: Configuration, file: File) {
        submitAsync(executor = {
            val append = ArrayList<String>()
            append += "# ------------------------- #"
            append += "#  UPDATE ${dateFormat.format(System.currentTimeMillis())}  #"
            append += "# ------------------------- #"
            append += ""
            missing.forEach { key ->
                val obj = source[key]
                if (obj != null) {
                    append += SecuredFile.dumpAll(key, obj)
                }
            }
            file.appendText("\n${append.joinToString("\n")}")
        }, ctx = ctx)
    }
}
