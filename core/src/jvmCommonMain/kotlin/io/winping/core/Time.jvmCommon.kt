package io.winping.core

/**
 * Android 与桌面两个目标共用的实现（两者都是 JVM）。
 * 一个 `actual` 服务两个 target，等同于 iOS 端 `iosMain` 共享 actual 的写法。
 */
actual fun systemTimeMillis(): Long = System.currentTimeMillis()
