package taboolib.platform.util

import org.bukkit.metadata.FixedMetadataValue
import org.bukkit.metadata.MetadataValue
import org.bukkit.metadata.Metadatable
import taboolib.common.TabooLib
import taboolib.common.runtime.PluginContext
import taboolib.platform.BukkitPlatform
import java.lang.invoke.MethodHandles

/** 以标记执行 */
@Suppress("NOTHING_TO_INLINE")
inline fun Metadatable.runMeta(key: String, value: Any = true, noinline func: () -> Unit) {
    val ctx = TabooLib.contextOf(MethodHandles.lookup().lookupClass())
    setMeta(key, value, ctx)
    try {
        func()
    } finally {
        removeMeta(key, ctx)
    }
}

/** 以标记执行 */
@Suppress("NOTHING_TO_INLINE")
inline fun Metadatable.runMetaIf(key: String, value: Any = true, noinline func: () -> Boolean): Boolean {
    if (!hasMeta(key)) {
        val ctx = TabooLib.contextOf(MethodHandles.lookup().lookupClass())
        setMeta(key, value, ctx)
        try {
            return func()
        } finally {
            removeMeta(key, ctx)
        }
    }
    return false
}

@Suppress("NOTHING_TO_INLINE")
inline fun Metadatable.setMeta(key: String, value: Any) {
    setMeta(key, value, TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
}

fun Metadatable.setMeta(key: String, value: Any, ctx: PluginContext) {
    setMetadata(key, FixedMetadataValue(BukkitPlatform.getNativePlugin(ctx), value))
}

fun Metadatable.hasMeta(key: String): Boolean {
    return getMetaFirstOrNull(key) != null
}

fun Metadatable.getMeta(key: String): List<MetadataValue> {
    return getMetadata(key)
}

fun Metadatable.getMetaFirst(key: String): MetadataValue {
    return getMetadata(key).first()
}

fun Metadatable.getMetaFirstOrNull(key: String): MetadataValue? {
    return getMetadata(key).firstOrNull()
}

@Suppress("NOTHING_TO_INLINE")
inline fun Metadatable.removeMeta(key: String) {
    removeMeta(key, TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
}

fun Metadatable.removeMeta(key: String, ctx: PluginContext) {
    removeMetadata(key, BukkitPlatform.getNativePlugin(ctx))
}

inline fun <reified T> MetadataValue.cast(): T {
    return value() as T
}

inline fun <reified T> MetadataValue.castOrNull(): T? {
    return value() as? T
}
