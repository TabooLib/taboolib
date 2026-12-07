package com.probe.light.eco

import taboolib.module.nms.MinecraftVersion
import taboolib.module.nms.nmsProxy
import taboolib.module.nms.obcClass

abstract class LightEcoNmsProxy {

    abstract fun eval(): String

    companion object {
        fun call(): String {
            return nmsProxy<LightEcoNmsProxy>().eval()
        }
    }
}

class LightEcoNmsProxyImpl : LightEcoNmsProxy() {

    override fun eval(): String {
        val cbName = obcClass("CraftServer").simpleName
        val loader = javaClass.classLoader.javaClass.name
        return "light-eco-nms:$cbName:${MinecraftVersion.runningVersion}:$loader@${System.identityHashCode(javaClass.classLoader)}"
    }
}
