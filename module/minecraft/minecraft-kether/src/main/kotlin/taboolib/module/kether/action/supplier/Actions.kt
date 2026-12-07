package taboolib.module.kether.action.supplier

import taboolib.module.kether.*

/**
 * @author IzzelAliz
 */
internal object Actions {

    @KetherParser(["null"])
    fun parser1() = scriptParser {
        actionNow { null }
    }

    @KetherParser(["pass"])
    fun parser2() = scriptParser {
        actionNow { "" }
    }

    @KetherParser(["vars", "variables"])
    fun parser3() = scriptParser {
        actionNow { deepVars().keys.toList() }
    }

    @KetherProperty(bind = String::class)
    fun propertyString() = object : ScriptProperty<String>("string.operator") {

        override fun read(instance: String, key: String): Any? {
            return when (key) {
                "upper", "uppercase" -> instance.uppercase()
                "lower", "lowercase" -> instance.lowercase()
                "length", "size" -> instance.length
                "trim" -> instance.trim()
                else -> UNSUPPORTED
            }
        }

        override fun write(instance: String, key: String, value: Any?): Boolean {
            return false
        }
    }

    @KetherProperty(bind = Map::class)
    fun propertyMap() = object : ScriptProperty<MutableMap<Any, Any?>>("map.operator") {

        override fun read(instance: MutableMap<Any, Any?>, key: String): Any? {
            return when {
                key.startsWith("@") -> instance[key.substring(1)]
                key == "length" || key == "size" -> instance.size
                key == "keys" -> instance.keys
                key == "values" -> instance.values
                else -> UNSUPPORTED
            }
        }

        override fun write(instance: MutableMap<Any, Any?>, key: String, value: Any?): Boolean {
            return if (key.startsWith("@")) {
                if (value != null) {
                    instance[key.substring(1)] = value
                } else {
                    instance.remove(key.substring(1))
                }
                true
            } else {
                false
            }
        }
    }

    @KetherProperty(bind = List::class)
    fun propertyList() = object : ScriptProperty<MutableList<Any?>>("list.operator") {

        override fun read(instance: MutableList<Any?>, key: String): Any? {
            return when {
                key.isInt() -> instance[key.toInt()]
                key == "length" || key == "size" -> instance.size
                else -> UNSUPPORTED
            }
        }

        override fun write(instance: MutableList<Any?>, key: String, value: Any?): Boolean {
            return if (key.isInt()) {
                instance[key.toInt()] = value
                true
            } else {
                false
            }
        }
    }

    @KetherProperty(bind = Array::class)
    fun propertyArray() = object : ScriptProperty<Array<Any?>>("array.operator") {

        override fun read(instance: Array<Any?>, key: String): Any? {
            return when {
                key.isInt() -> instance[key.toInt()]
                key == "length" || key == "size" -> instance.size
                else -> UNSUPPORTED
            }
        }

        override fun write(instance: Array<Any?>, key: String, value: Any?): Boolean {
            return if (key.isInt()) {
                instance[key.toInt()] = value
                true
            } else {
                false
            }
        }
    }
}