package com.probe.shared

import taboolib.module.nms.MinecraftVersion
import taboolib.module.nms.nmsProxy
import taboolib.module.nms.obcClass

abstract class SharedNmsProxy {

    abstract fun eval(): String

    companion object {
        fun call(): String {
            return nmsProxy<SharedNmsProxy>().eval()
        }
    }
}

class SharedNmsProxyImpl : SharedNmsProxy() {

    override fun eval(): String {
        val cbName = obcClass("CraftServer").simpleName
        val loader = javaClass.classLoader.javaClass.name
        return "bukkit-nms:$cbName:${MinecraftVersion.runningVersion}:$loader@${System.identityHashCode(javaClass.classLoader)}"
    }
}
