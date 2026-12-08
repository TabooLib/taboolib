package taboolib.platform.util

import net.afyer.afybroker.server.plugin.Plugin
import taboolib.common.TabooLib
import taboolib.platform.AfyBrokerRuntime

inline val afyBrokerPlugin: Plugin
    get() = AfyBrokerRuntime.nativePlugin(TabooLib.callerContext())
