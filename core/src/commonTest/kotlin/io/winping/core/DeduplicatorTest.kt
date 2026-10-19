package io.winping.core

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class DeduplicatorTest {

    private fun raw(
        from: String = "1069000",
        body: String = "code 123456",
        at: Long = 1_000L,
    ) = RawSms(from = from, body = body, receivedAt = at)

    @Test
    fun 同一内容在时间窗内只放行一次() = runTest {
        val dedup = Deduplicator(windowMs = 60_000)
        assertFalse(dedup.isDuplicate(raw(at = 1_000L)))
        assertTrue(dedup.isDuplicate(raw(at = 2_000L)))
    }

    @Test
    fun 超出时间窗后允许再次出现() = runTest {
        val dedup = Deduplicator(windowMs = 60_000)
        assertFalse(dedup.isDuplicate(raw(at = 1_000L)))
        assertFalse(dedup.isDuplicate(raw(at = 62_000L)))
    }

    @Test
    fun 发件人不同视为不同消息() = runTest {
        val dedup = Deduplicator()
        assertFalse(dedup.isDuplicate(raw(from = "A")))
        assertFalse(dedup.isDuplicate(raw(from = "B")))
    }

    @Test
    fun 正文不同视为不同消息() = runTest {
        val dedup = Deduplicator()
        assertFalse(dedup.isDuplicate(raw(body = "code 111111")))
        assertFalse(dedup.isDuplicate(raw(body = "code 222222")))
    }

    @Test
    fun 容量上限会淘汰最老的条目() = runTest {
        val dedup = Deduplicator(windowMs = Long.MAX_VALUE, capacity = 2)
        assertFalse(dedup.isDuplicate(raw(body = "1", at = 1)))
        assertFalse(dedup.isDuplicate(raw(body = "2", at = 2)))
        assertFalse(dedup.isDuplicate(raw(body = "3", at = 3)))
        // body=1 已被淘汰，可再次放行
        assertFalse(dedup.isDuplicate(raw(body = "1", at = 4)))
    }
}
