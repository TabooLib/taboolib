package taboolib.platform.util

import net.afyer.afybroker.server.plugin.Plugin
import taboolib.common.TabooLib

val afyBrokerPlugin: Plugin
    get() = TabooLib.activeContext().nativePlugin as Plugin
