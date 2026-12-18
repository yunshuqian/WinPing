package io.winping.android.discovery

import kotlin.test.Test
import kotlin.test.assertEquals

class BeaconEndpointTest {
    @Test
    fun `IPv6 来源地址带方括号并保留 Zone ID`() {
        assertEquals("ws://[fd00::2]:8870/sms", endpointForHost("fd00::2", 8870, "/sms"))
        assertEquals(
            "ws://[fe80::2%wlan0]:8870/sms",
            endpointForHost("fe80::2%wlan0", 8870, "/sms"),
        )
    }

    @Test
    fun `IPv4 地址保持原格式`() {
        assertEquals("ws://192.168.31.5:8870/sms", endpointForHost("192.168.31.5", 8870, "/sms"))
    }
}
