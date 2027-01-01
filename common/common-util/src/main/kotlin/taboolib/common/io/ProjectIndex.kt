package taboolib.common.io

import org.tabooproject.reflex.ReflexClass
import org.tabooproject.reflex.index.ClassIndex
import taboolib.common.TabooLib
import taboolib.common.runtime.PluginContext
import java.io.InputStream
import java.util.jar.JarEntry
import java.util.jar.JarFile

/** TabooLib 编译期类索引在 JAR 与类路径中的标准路径。 */
const val TABOOLIB_INDEX_ENTRY: String = PluginClassIndex.ENTRY_PATH

/** 当前插件本体 JAR 的编译期类索引（按当前 [PluginContext] 路由，零全包扫盘）。 */
inline val runningClassIndex: ClassIndex
    get() = PluginClassIndex.get(TabooLib.callerContext())

/** 按类级注解全限定名查询指定插件中带有该注解的类（O(1) 索引定位 + 按需解析）。 */
fun getClassesWithAnnotation(annotationName: String, ctx: PluginContext): List<ReflexClass> {
    return PluginClassIndex.resolveAll(PluginClassIndex.get(ctx).classesWithClassAnnotation(annotationName), ctx)
}

/** 按类级注解类型查询指定插件中带有该注解的类（O(1) 索引定位 + 按需解析）。 */
fun getClassesWithAnnotation(annotation: Class<out Annotation>, ctx: PluginContext): List<ReflexClass> {
    return getClassesWithAnnotation(annotation.name, ctx)
}

/** 按类、字段或方法任意位置注解全限定名查询指定插件中带有该注解的类（O(1) 索引定位 + 按需解析）。 */
fun getClassesWithAnyAnnotation(annotationName: String, ctx: PluginContext): List<ReflexClass> {
    return PluginClassIndex.resolveAll(PluginClassIndex.get(ctx).classesWithAnnotation(annotationName), ctx)
}

/** 按类、字段或方法任意位置注解类型查询指定插件中带有该注解的类（O(1) 索引定位 + 按需解析）。 */
fun getClassesWithAnyAnnotation(annotation: Class<out Annotation>, ctx: PluginContext): List<ReflexClass> {
    return getClassesWithAnyAnnotation(annotation.name, ctx)
}

/** 按直接或间接父类/接口全限定名查询指定插件中的所有子类型（BFS 传递闭包 + 按需解析）。 */
fun getSubClasses(superTypeName: String, ctx: PluginContext): List<ReflexClass> {
    return PluginClassIndex.resolveAll(PluginClassIndex.get(ctx).subTypesOf(superTypeName), ctx)
}

/** 按直接或间接父类/接口类型查询指定插件中的所有子类型（BFS 传递闭包 + 按需解析）。 */
fun getSubClasses(superType: Class<*>, ctx: PluginContext): List<ReflexClass> {
    return getSubClasses(superType.name, ctx)
}

/** 查询当前插件中类级标注了 [A] 的类（O(1) 走编译期 [ClassIndex]，避免 `runningClassMapInJar` 全包扫描）。 */
inline fun <reified A : Annotation> findClassesWithAnnotation(): List<ReflexClass> {
    return getClassesWithAnnotation(A::class.java, TabooLib.callerContext())
}

/** 查询当前插件中类、字段或方法任意位置标注了 [A] 的类（O(1) 走编译期 [ClassIndex]）。 */
inline fun <reified A : Annotation> findClassesWithAnyAnnotation(): List<ReflexClass> {
    return getClassesWithAnyAnnotation(A::class.java, TabooLib.callerContext())
}

/** 查询当前插件中直接或间接继承/实现 [T] 的子类型（走编译期 [ClassIndex] 继承图）。 */
inline fun <reified T> findSubClasses(): List<ReflexClass> {
    return getSubClasses(T::class.java, TabooLib.callerContext())
}

/** 按共享模块的编译期索引读取候选类，按 JAR 文件戳缓存解析结果。 */
fun sharedCoreIndexedClasses(): Map<String, ReflexClass> {
    return PluginClassIndex.sharedCoreClasses()
}

/** 在交给 ASM 前报告具体的损坏条目，避免只得到 ClassReader 数组越界。 */
fun JarFile.openClassEntry(entry: JarEntry): InputStream {
    return PluginClassIndex.openClassEntry(this, entry)
}
