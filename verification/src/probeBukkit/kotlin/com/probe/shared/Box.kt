package com.probe.shared

/** 与 ProbePeer 同名不同内容的业务类，用于验证同服多插件业务类严格隔离。 */
object Box {
    @JvmStatic
    fun tag(): String = "bukkit-box"
}
