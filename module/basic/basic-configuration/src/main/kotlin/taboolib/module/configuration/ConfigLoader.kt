package taboolib.module.configuration

import com.electronwill.nightconfig.core.CommentedConfig
import com.electronwill.nightconfig.core.file.CommentedFileConfig
import org.tabooproject.reflex.ClassField
import org.tabooproject.reflex.ReflexClass
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.composer.Composer
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.emitter.Emitter
import org.yaml.snakeyaml.parser.ParserImpl
import org.yaml.snakeyaml.representer.Representer
import org.yaml.snakeyaml.scanner.ScannerImpl
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.env.RuntimeDependencies
import taboolib.common.env.RuntimeDependency
import taboolib.common.inject.BatchClassVisitor
import taboolib.common.inject.ClassPreloader
import taboolib.common.inject.ClassVisitor
import taboolib.common.platform.Awake
import taboolib.common.platform.function.getDataFolder
import taboolib.common.platform.function.releaseResourceFile
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common5.FileWatcher
import taboolib.library.configuration.BukkitYaml
import taboolib.library.configuration.YamlConstructor
import taboolib.library.configuration.YamlRepresenter
import java.io.File
import java.util.concurrent.ConcurrentHashMap

@RuntimeDependencies(
    RuntimeDependency(
        "!org.yaml:snakeyaml:2.6",
        test = "!org.yaml.snakeyaml_2_6.Yaml",
        relocate = ["!org.yaml.snakeyaml", "!org.yaml.snakeyaml_2_6"]
    ),
    RuntimeDependency(
        "!com.typesafe:config:1.4.3",
        test = "!com.typesafe.config_1_4_3.Config",
        relocate = ["!com.typesafe.config", "!com.typesafe.config_1_4_3"]
    ),
    RuntimeDependency(
        "!com.electronwill.night-config:core:3.6.7",
        test = "!com.electronwill.nightconfig_3_6_7.core.Config",
        relocate = ["!com.electronwill.nightconfig", "!com.electronwill.nightconfig_3_6_7", "!com.typesafe.config", "!com.typesafe.config_1_4_3"]
    ),
    RuntimeDependency(
        "!com.electronwill.night-config:toml:3.6.7",
        test = "!com.electronwill.nightconfig_3_6_7.toml.TomlFormat",
        relocate = ["!com.electronwill.nightconfig", "!com.electronwill.nightconfig_3_6_7", "!com.typesafe.config", "!com.typesafe.config_1_4_3"]
    ),
    RuntimeDependency(
        "!com.electronwill.night-config:json:3.6.7",
        test = "!com.electronwill.nightconfig_3_6_7.json.JsonFormat",
        relocate = ["!com.electronwill.nightconfig", "!com.electronwill.nightconfig_3_6_7", "!com.typesafe.config", "!com.typesafe.config_1_4_3"]
    ),
    RuntimeDependency(
        "!com.electronwill.night-config:hocon:3.6.7",
        test = "!com.electronwill.nightconfig_3_6_7.hocon.HoconFormat",
        relocate = ["!com.electronwill.nightconfig", "!com.electronwill.nightconfig_3_6_7", "!com.typesafe.config", "!com.typesafe.config_1_4_3"]
    )
)
@Awake
class ConfigLoader : ClassVisitor(1), BatchClassVisitor {

    // 仅在单次 INIT visitAll 作用域内暂存并行读盘结果，退出即清空
    var batchConfigs: MutableMap<File, Configuration>? = null
    var batchErrors: MutableMap<File, Throwable>? = null

    init {
        ClassPreloader.preloadOnce(
            "basic-configuration",
            { arrayOf(YamlParser::class.java, BukkitYaml::class.java, YamlConstructor::class.java, YamlRepresenter::class.java) },
            { arrayOf(Yaml::class.java, DumperOptions::class.java, LoaderOptions::class.java, SafeConstructor::class.java, Representer::class.java) },
            { arrayOf(ParserImpl::class.java, ScannerImpl::class.java, Composer::class.java, Emitter::class.java) },
            { arrayOf(CommentedConfig::class.java, CommentedFileConfig::class.java) },
        )
    }

    override fun targetFieldAnnotations(): Set<String> = setOf(Config::class.java.name)

    override fun visitAll(classes: List<ReflexClass>, visit: (ReflexClass) -> Unit) {
        val ownerCtx = TabooLib.activeContext()
        val dataFolder = runCatching { getDataFolder(ownerCtx) }.getOrNull() ?: ownerCtx.dataFolder
        val files = if (dataFolder != null) collectExistingFiles(classes, dataFolder, filesFor(ownerCtx)) else emptyList()
        if (files.size < 2) {
            classes.forEach(visit)
            return
        }
        val errors = HashMap<File, Throwable>()
        val loaded = Configuration.loadFromFiles(files, concurrent = true, parallel = true, onError = { f, ex -> errors[f] = ex })
        batchConfigs = HashMap(loaded)
        batchErrors = if (errors.isEmpty()) null else errors
        try {
            classes.forEach(visit)
        } finally {
            batchConfigs = null
            batchErrors = null
        }
    }

    override fun visit(field: ClassField, owner: ReflexClass) {
        field.getAnnotationIfPresent(Config::class.java)?.let { configAnno ->
            val ownerCtx = TabooLib.activeContext()
            val pluginFiles = filesFor(ownerCtx)
            val instance = if (field.isStatic) null else findInstance(owner)
            val name = configAnno.property("value", "config.yml")
            val target = configAnno.property("target", name).let {
                it.ifEmpty { name }
            }
            val loaded = pluginFiles[name]
            if (loaded != null) {
                field.set(instance, loaded.configuration)
            } else {
                val file = releaseResourceFile(name, target = target, ctx = ownerCtx)
                val concurrent = configAnno.property("concurrent", true)
                // 兼容模式加载
                val conf = if (field.fieldType == SecuredFile::class.java) {
                    SecuredFile.loadConfiguration(file)
                } else if (concurrent) {
                    val key = file.normalize()
                    batchConfigs?.remove(key)
                        ?: batchErrors?.remove(key)?.let { throw it }
                        ?: Configuration.loadFromFile(file, concurrent = true)
                } else {
                    Configuration.loadFromFile(file, concurrent = false)
                }
                // 赋值
                field.set(instance, conf)
                // 自动重载（Owner Capture：由 FileWatcher 统一绑定 ownerCtx 并在卸载时仅注销本插件监听）
                if (configAnno.property("autoReload", false)) {
                    TabooLib.debug("正在监听文件变更: ${file.absolutePath}")
                    FileWatcher.INSTANCE.addSimpleListener(file, {
                        if (ownerCtx.isClosed) return@addSimpleListener
                        ScopedContext.runWith(ownerCtx) {
                            TabooLib.debug("文件变更: ${file.absolutePath}")
                            if (file.exists()) {
                                conf.loadFromFile(file)
                            }
                        }
                    }, false, ownerCtx)
                }
                val configFile = ConfigNodeFile(conf, file)
                // Owner Capture：即便其他插件触发 conf.reload()，回调依然运行在原宿主 ownerCtx 下
                conf.onReload {
                    if (ownerCtx.isClosed) return@onReload
                    ScopedContext.runWith(ownerCtx) {
                        configFile.reloadNodes()
                    }
                }
                pluginFiles[name] = configFile
                // 开发模式
                TabooLib.debug("加载配置文件: ${file.absolutePath}")
            }
        }
    }

    override fun getLifeCycle(): LifeCycle {
        return LifeCycle.INIT
    }

    fun collectExistingFiles(
        classes: List<ReflexClass>,
        dataFolder: File,
        pluginFiles: Map<String, ConfigNodeFile>,
    ): List<File> {
        val files = LinkedHashSet<File>()
        for (owner in classes) {
            for (field in owner.structure.fields) {
                val anno = field.getAnnotationIfPresent(Config::class.java) ?: continue
                if (field.type.name == SecuredFile::class.java.name || !anno.property("concurrent", true)) continue
                val name = anno.property("value", "config.yml")
                if (pluginFiles.containsKey(name)) continue
                val file = File(dataFolder, anno.property("target", name).ifEmpty { name }).normalize()
                if (file.isFile) files += file
            }
        }
        return files.toList()
    }

    companion object {

        val FILES_KEY = ContextKey.of<MutableMap<String, ConfigNodeFile>>("ConfigLoader.files")

        @JvmStatic
        fun filesFor(ctx: PluginContext): MutableMap<String, ConfigNodeFile> {
            return ctx.getOrPut(FILES_KEY) { ConcurrentHashMap() }
        }

        inline val files: MutableMap<String, ConfigNodeFile>
            get() = filesFor(TabooLib.callerContext())
    }
}