package io.winping.android.config

import io.winping.android.config.EndpointPolicy.Check
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 端点校验回归网：scheme 白名单、回环拦截、明文私有网段（审查 R-40 / R-42）。 */
class EndpointPolicyTest {

    @Test
    fun `空地址不落盘`() {
        assertEquals(Check.BLANK, EndpointPolicy.check(""))
        assertEquals(Check.BLANK, EndpointPolicy.check("   "))
    }

    @Test
    fun `局域网明文地址放行`() {
        assertEquals(Check.OK, EndpointPolicy.check("ws://192.168.31.5:8870"))
        assertEquals(Check.OK, EndpointPolicy.check("ws://10.0.0.2:8870"))
        assertEquals(Check.OK, EndpointPolicy.check("ws://172.16.0.9:8870"))
        assertEquals(Check.OK, EndpointPolicy.check("ws://172.31.255.1:8870"))
        assertEquals(Check.OK, EndpointPolicy.check("ws://desktop.local:8870"))
    }

    @Test
    fun `非私有明文地址拒绝`() {
        assertEquals(Check.NOT_PRIVATE, EndpointPolicy.check("ws://8.8.8.8:8870"))
        assertEquals(Check.NOT_PRIVATE, EndpointPolicy.check("ws://172.32.0.1:8870"))
        assertEquals(Check.NOT_PRIVATE, EndpointPolicy.check("ws://192.169.1.1:8870"))
    }

    @Test
    fun `回环地址一律拦下`() {
        assertEquals(Check.LOOPBACK, EndpointPolicy.check("ws://127.0.0.1:8870"))
        assertEquals(Check.LOOPBACK, EndpointPolicy.check("ws://localhost:8870"))
        assertEquals(Check.LOOPBACK, EndpointPolicy.check("ws://[::1]:8870"))
        assertEquals(Check.LOOPBACK, EndpointPolicy.check("ws://127.1.2.3:8870"))
    }

    @Test
    fun `wss 不受私有网段限制`() {
        assertEquals(Check.OK, EndpointPolicy.check("wss://example.com:8870"))
        assertEquals(Check.UNSUPPORTED, EndpointPolicy.check("wss://"))
    }

    @Test
    fun `云端与未知 scheme`() {
        assertEquals(Check.CLOUD_NOT_READY, EndpointPolicy.check("winping-cloud://abc"))
        assertEquals(Check.UNSUPPORTED, EndpointPolicy.check("http://192.168.1.2:8870"))
        assertEquals(Check.UNSUPPORTED, EndpointPolicy.check("192.168.1.2:8870"))
    }

    @Test
    fun `无 host 的 ws 地址拒绝`() {
        assertEquals(Check.UNSUPPORTED, EndpointPolicy.check("ws://"))
        assertEquals(Check.UNSUPPORTED, EndpointPolicy.check("ws://:8870"))
    }

    @Test
    fun `明文目标只认 RFC1918 与 local 域名`() {
        assertTrue(EndpointPolicy.cleartextTargetAllowed("ws://192.168.0.1:8870"))
        assertTrue(EndpointPolicy.cleartextTargetAllowed("ws://nas.local:8870"))
        assertFalse(EndpointPolicy.cleartextTargetAllowed("ws://192.168.0.256:8870"))
        assertFalse(EndpointPolicy.cleartextTargetAllowed("ws://192.168.0:8870"))
        assertFalse(EndpointPolicy.cleartextTargetAllowed("ws://router.lan:8870"))
    }
}
