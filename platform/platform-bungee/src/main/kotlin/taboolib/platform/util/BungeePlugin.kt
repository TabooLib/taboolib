package taboolib.platform.util

import net.md_5.bungee.api.plugin.Plugin
import taboolib.common.TabooLib

val bungeePlugin: Plugin
    get() = TabooLib.activeContext().nativePlugin as Plugin
