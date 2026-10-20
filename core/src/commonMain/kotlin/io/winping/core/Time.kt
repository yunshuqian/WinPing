package io.winping.core

/**
 * 当前时间（Unix 毫秒）的平台实现。
 * 业务代码一律通过 [Clock] 端口取时间，不直接调这个函数。
 */
expect fun systemTimeMillis(): Long

/** 默认时钟实现。 */
object SystemClock : Clock {
    override fun now(): Long = systemTimeMillis()
}
