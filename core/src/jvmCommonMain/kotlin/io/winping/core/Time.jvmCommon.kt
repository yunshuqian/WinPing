package io.winping.core

/** Android 与桌面两个 target（都是 JVM）共用的 actual 实现。 */
actual fun systemTimeMillis(): Long = System.currentTimeMillis()
