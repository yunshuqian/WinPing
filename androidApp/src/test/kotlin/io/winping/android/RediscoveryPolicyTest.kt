package io.winping.android

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 自动重发现回归网：连续失败阈值、限频、只有 ws:// 才自愈（审查 R-46）。 */
class RediscoveryPolicyTest {

    private val now = 10_000_000L

    @Test
    fun `连续失败不足三轮不重发现`() {
        assertFalse(RediscoveryPolicy.shouldRediscover(2, 0L, "ws://192.168.1.2:8870", now))
        assertTrue(RediscoveryPolicy.shouldRediscover(3, 0L, "ws://192.168.1.2:8870", now))
    }

    @Test
    fun `两分钟内只重发现一次`() {
        val last = now - 60_000L
        assertFalse(RediscoveryPolicy.shouldRediscover(5, last, "ws://192.168.1.2:8870", now))
        assertTrue(RediscoveryPolicy.shouldRediscover(5, now - 120_000L, "ws://192.168.1.2:8870", now))
    }

    @Test
    fun `wss 与云端地址不被局域网信标覆盖`() {
        assertFalse(RediscoveryPolicy.shouldRediscover(5, 0L, "wss://example.com:8870", now))
        assertFalse(RediscoveryPolicy.shouldRediscover(5, 0L, "winping-cloud://abc", now))
        assertFalse(RediscoveryPolicy.shouldRediscover(5, 0L, null, now))
    }
}
