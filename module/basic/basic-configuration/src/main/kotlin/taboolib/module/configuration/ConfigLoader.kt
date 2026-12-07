package taboolib.module.configuration

import org.tabooproject.reflex.ClassField
import org.tabooproject.reflex.ReflexClass
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.env.RuntimeDependencies
import taboolib.common.env.RuntimeDependency
import taboolib.common.inject.ClassVisitor
import taboolib.common.platform.Awake
import taboolib.common.platform.function.releaseResourceFile
import taboolib.common.runtime.ContextKey
import java.lang.invoke.MethodHandles
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common5.FileWatcher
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
class ConfigLoader : ClassVisitor(1) {

    override fun targetFieldAnnotations(): Set<String> = setOf(Config::class.java.name)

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
                // 兼容模式加载
                val conf = if (field.fieldType == SecuredFile::class.java) {
                    SecuredFile.loadConfiguration(file)
                } else {
                    Configuration.loadFromFile(file, concurrent = configAnno.property("concurrent", true))
                }
                // 赋值
                field.set(instance, conf)
                // 自动重载（Owner Capture：后台文件变更回调与卸载清理均绑定 ownerCtx）
                if (configAnno.property("autoReload", false)) {
                    TabooLib.debug("正在监听文件变更: ${file.absolutePath}")
                    FileWatcher.INSTANCE.addSimpleListener(file) {
                        if (ownerCtx.isClosed) return@addSimpleListener
                        ScopedContext.runWith(ownerCtx) {
                            TabooLib.debug("文件变更: ${file.absolutePath}")
                            if (file.exists()) {
                                conf.loadFromFile(file)
                            }
                        }
                    }
                    ownerCtx.addCloseable(AutoCloseable {
                        try {
                            FileWatcher.INSTANCE.removeListener(file)
                        } catch (_: Throwable) {
                        }
                    })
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

    companion object {

        private val FILES_KEY = ContextKey.of<MutableMap<String, ConfigNodeFile>>("ConfigLoader.files")

        @JvmStatic
        fun filesFor(ctx: PluginContext): MutableMap<String, ConfigNodeFile> {
            return ctx.getOrPut(FILES_KEY) { ConcurrentHashMap() }
        }

        inline val files: MutableMap<String, ConfigNodeFile>
            get() = filesFor(TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
    }
}