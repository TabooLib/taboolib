package com.probe.shared

/** 与 ProbeBukkit 同名不同内容的业务类，用于验证同服多插件业务类严格隔离。 */
object Box {
    @JvmStatic
    fun tag(): String = "peer-box"
}
