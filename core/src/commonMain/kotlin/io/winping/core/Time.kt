package io.winping.core

/**
 * 当前时间（Unix 毫秒）。
 *
 * Kotlin 共同标准库里没有挂钟时间，各平台自己实现一行即可。
 * 业务代码一律通过 [Clock] 端口取时间，不直接调这个函数。
 */
expect fun systemTimeMillis(): Long

/** 默认时钟实现。 */
object SystemClock : Clock {
    override fun now(): Long = systemTimeMillis()
}
