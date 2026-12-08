package taboolib.platform.util

import net.md_5.bungee.api.plugin.Plugin
import taboolib.common.TabooLib
import taboolib.platform.BungeeRuntime

inline val bungeePlugin: Plugin
    get() = BungeeRuntime.nativePlugin(TabooLib.callerContext())
