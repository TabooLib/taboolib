package taboolib.module.configuration

import com.electronwill.nightconfig.core.CommentedConfig
import com.electronwill.nightconfig.core.Config
import com.electronwill.nightconfig.core.ConfigFormat
import com.electronwill.nightconfig.core.io.ConfigParser
import com.electronwill.nightconfig.core.io.ParsingException
import com.electronwill.nightconfig.core.io.ParsingMode
import com.electronwill.nightconfig.core.utils.FastStringReader
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.nodes.MappingNode
import taboolib.library.configuration.BukkitYaml
import taboolib.library.configuration.ConfigurationSection
import taboolib.library.configuration.YamlConstructor
import taboolib.library.configuration.YamlRepresenter
import java.io.Reader

/**
 * YAML 解析器类，实现了 ConfigParser<CommentedConfig> 接口
 *
 * @property configFormat 配置格式
 */
class YamlParser(val configFormat: ConfigFormat<CommentedConfig>) : ConfigParser<CommentedConfig> {

    private val dumperOptions = DumperOptions().apply {
        defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
    }
    private val loaderOptions = LoaderOptions().apply {
        maxAliasesForCollections = Integer.MAX_VALUE
        isProcessComments = true
    }
    private val representer = YamlRepresenter(dumperOptions).apply {
        defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
    }
    private val yaml: Yaml = BukkitYaml(YamlConstructor(loaderOptions), representer, dumperOptions, loaderOptions)

    override fun getFormat(): ConfigFormat<CommentedConfig> {
        return configFormat
    }

    override fun parse(reader: Reader): CommentedConfig {
        val config = configFormat.createConfig { LinkedHashMap() }
        parse(reader, config, ParsingMode.MERGE)
        return config
    }

    override fun parse(reader: Reader, destination: Config, parsingMode: ParsingMode) {
        try {
            loadFromReader(reader, ConfigSection(destination))
        } catch (e: Exception) {
            throw ParsingException("YAML parsing failed", e)
        }
    }

    /**
     * 从字符串加载 YAML 内容
     *
     * @param contents YAML 内容字符串
     * @param section 目标配置部分
     */
    fun loadFromString(contents: String, section: ConfigurationSection) {
        val normalized = contents.removePrefix("\uFEFF")
        if (normalized.isEmpty()) {
            return
        }
        loadFromReader(FastStringReader(normalized), section)
    }

    private fun loadFromReader(reader: Reader, section: ConfigurationSection) {
        val node = yaml.compose(reader) as? MappingNode ?: return
        val loader = YamlCommentLoader(dumperOptions, loaderOptions, YamlConstructor(loaderOptions), representer, yaml)
        loader.adjustNodeComments(node)
        loader.fromNodeTree(node, section)
    }
}