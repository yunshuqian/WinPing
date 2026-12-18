package io.winping.android.config

import io.winping.android.config.EndpointPolicy.Check
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 端点校验回归网：scheme 白名单、回环拦截、明文私有网段。 */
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
        assertEquals(Check.OK, EndpointPolicy.check("ws://[fd12:3456:789a::5]:8870"))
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
    fun `wss 同样只允许局域网`() {
        assertEquals(Check.NOT_PRIVATE, EndpointPolicy.check("wss://example.com:8870"))
        assertEquals(Check.OK, EndpointPolicy.check("wss://[fd12:3456:789a::5]:8870"))
        assertEquals(Check.OK, EndpointPolicy.check("wss://[fe80::1%25wlan0]:8870"))
        assertEquals(Check.UNSUPPORTED, EndpointPolicy.check("wss://"))
    }

    fun `IPv6 局域网地址按字节判定`() {
        assertEquals(Check.OK, EndpointPolicy.check("ws://[fc00::1]:8870"))
        assertEquals(Check.OK, EndpointPolicy.check("ws://[fdff:ffff:ffff:ffff:ffff:ffff:ffff:ffff]:8870"))
        assertEquals(Check.NOT_PRIVATE, EndpointPolicy.check("ws://[fe00::1]:8870"))
        assertEquals(Check.NOT_PRIVATE, EndpointPolicy.check("ws://[2001:4860:4860::8888]:8870"))
        assertEquals(Check.NOT_PRIVATE, EndpointPolicy.check("ws://[fe80::1]:8870"))
        assertEquals(Check.OK, EndpointPolicy.check("ws://[fe80::1%25wlan0]:8870"))
        assertEquals(Check.NOT_PRIVATE, EndpointPolicy.check("ws://[::ffff:8.8.8.8]:8870"))
        assertEquals(Check.OK, EndpointPolicy.check("ws://[::ffff:192.168.1.2]:8870"))
    }

    @Test
    fun `云端与未知 scheme`() {
        assertEquals(Check.UNSUPPORTED, EndpointPolicy.check("winping-cloud://abc"))
        assertEquals(Check.UNSUPPORTED, EndpointPolicy.check("http://192.168.1.2:8870"))
        assertEquals(Check.UNSUPPORTED, EndpointPolicy.check("192.168.1.2:8870"))
    }

    @Test
    fun `无 host 的 ws 地址拒绝`() {
        assertEquals(Check.UNSUPPORTED, EndpointPolicy.check("ws://"))
        assertEquals(Check.UNSUPPORTED, EndpointPolicy.check("ws://:8870"))
    }

    @Test
    fun `目标只认局域网与可解析的 local 域名`() {
        assertTrue(EndpointPolicy.localTargetAllowed("ws://192.168.0.1:8870"))
        assertTrue(EndpointPolicy.localTargetAllowed("ws://[fd00::1]:8870"))
        assertTrue(EndpointPolicy.localTargetAllowed("ws://nas.local:8870") { listOf(java.net.InetAddress.getByName("fd00::2")) })
        assertFalse(EndpointPolicy.localTargetAllowed("ws://nas.local:8870") { listOf(java.net.InetAddress.getByName("8.8.8.8")) })
        assertFalse(
            EndpointPolicy.localTargetAllowed("ws://nas.local:8870") {
                listOf(java.net.InetAddress.getByName("fd00::2"), java.net.InetAddress.getByName("2001:db8::2"))
            },
        )
        assertFalse(EndpointPolicy.localTargetAllowed("ws://192.168.0.256:8870"))
        assertFalse(EndpointPolicy.localTargetAllowed("ws://192.168.0:8870"))
        assertFalse(EndpointPolicy.localTargetAllowed("ws://router.lan:8870"))
        assertFalse(EndpointPolicy.localTargetAllowed("ws://nonexistent-winping-host.local:8870"))
    }
}
