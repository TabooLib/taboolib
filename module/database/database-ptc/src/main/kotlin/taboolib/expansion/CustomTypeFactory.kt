package taboolib.expansion

import org.tabooproject.reflex.ReflexClass
import taboolib.common.LifeCycle
import taboolib.common.inject.ClassVisitor
import taboolib.common.platform.Awake
import java.util.concurrent.ConcurrentHashMap

/**
 * TabooLib
 * taboolib.expansion.CustomTypeFactory
 *
 * @author 坏黑
 * @since 2023/8/12 01:05
 */
@Awake
class CustomTypeFactory : ClassVisitor() {

    override fun targetSuperTypes(): Set<String> = setOf(CustomType::class.java.name)

    override fun getLifeCycle(): LifeCycle {
        return LifeCycle.INIT
    }

    override fun visitStart(clazz: ReflexClass) {
        if (clazz.structure.interfaces.any { it.name == CustomType::class.java.name }) {
            val customType = findInstance(clazz) as? CustomType ?: error("CustomType must have an instance")
            val elemType = customType.elementType
            if (elemType != null) {
                // 集合 CustomType：按 (集合类型, 元素类型) 注册
                registeredCollectionTypes.getOrPut(customType.type) { ConcurrentHashMap() }[elemType] = customType
            } else {
                // 普通 CustomType：按类型注册
                registeredTypes[customType.type] = customType
            }
        }
    }

    companion object {

        private class Registry {
            val registeredTypes = ConcurrentHashMap<Class<*>, CustomType>()
            val registeredCollectionTypes = ConcurrentHashMap<Class<*>, ConcurrentHashMap<Class<*>, CustomType>>()
        }

        private val REGISTRY_KEY = taboolib.common.runtime.ContextKey.of<Registry>("CustomTypeFactory.registry")
        private val fallbackRegistry = Registry()

        private fun currentRegistry(): Registry {
            val ctx = taboolib.common.TabooLib.activeContextOrNull()
            return if (ctx != null) ctx.getOrPut(REGISTRY_KEY) { Registry() } else fallbackRegistry
        }

        /** 已注册的所有自定义类型（key 为 CustomType.type） */
        val registeredTypes: ConcurrentHashMap<Class<*>, CustomType>
            get() = currentRegistry().registeredTypes

        /** 已注册的集合自定义类型（外层 key = 集合类型，内层 key = 元素类型） */
        val registeredCollectionTypes: ConcurrentHashMap<Class<*>, ConcurrentHashMap<Class<*>, CustomType>>
            get() = currentRegistry().registeredCollectionTypes

        /** 通过值获取自定义类型 */
        fun getCustomType(value: Any): CustomType? {
            return registeredTypes[value.javaClass] ?: registeredTypes.values.find { it.match(value) }
        }

        /** 通过类获取自定义类型 */
        fun getCustomTypeByClass(clazz: Class<*>): CustomType? {
            return registeredTypes[clazz] ?: registeredTypes.values.find { it.matchType(clazz) }
        }

        /**
         * 通过集合类型和元素类型获取集合 CustomType。
         * 先精确匹配，再兼容子类（isAssignableFrom）。
         */
        fun getCustomTypeForCollection(collectionClass: Class<*>, elementClass: Class<*>): CustomType? {
            val innerMap = registeredCollectionTypes[collectionClass] ?: return null
            // 精确匹配
            innerMap[elementClass]?.let { return it }
            // 兼容子类
            return innerMap.entries.firstOrNull { it.key.isAssignableFrom(elementClass) }?.value
        }
    }
}