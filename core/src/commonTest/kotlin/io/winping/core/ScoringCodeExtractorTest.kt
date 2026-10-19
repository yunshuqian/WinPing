package io.winping.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * 打分规则的可测性是选"候选打分"而非单条正则的主要原因 ——
 * 每条规则都能单独断言，新增规则时回归风险可控。
 *
 * 这份测试跑在 `commonTest`，意味着 Android 与桌面共用的那份实现在两端都被验证。
 */
class ScoringCodeExtractorTest {

    private val extractor = ScoringCodeExtractor()

    @Test
    fun 提取中文关键词后的验证码() {
        assertEquals("123456", extractor.extract("【某平台】您的验证码是 123456，5 分钟内有效"))
    }

    @Test
    fun 关键词在数字之后也能识别() {
        assertEquals("889910", extractor.extract("889910 是您本次的动态码，请勿泄露"))
    }

    @Test
    fun 英文关键词() {
        assertEquals("4471", extractor.extract("Your verification code is 4471"))
    }

    @Test
    fun 日文关键词() {
        assertEquals("593201", extractor.extract("認証コードは 593201 です"))
    }

    @Test
    fun 全角数字归一化() {
        assertEquals("204815", extractor.extract("验证码：２０４８１５"))
    }

    @Test
    fun 去掉数字之间的分隔符() {
        assertEquals("123456", extractor.extract("Your code is 123-456"))
    }

    @Test
    fun 无关键词的短文本兜底() {
        assertEquals("7391", extractor.extract("7391"))
    }

    @Test
    fun 订单号噪声不会被误判() {
        assertNull(extractor.extract("您的订单 2024031812345 已发货，运单号 987654321012"))
    }

    @Test
    fun 年份开头的数字不是验证码() {
        assertNull(extractor.extract("2024 年度报告"))
    }

    @Test
    fun 空正文() {
        assertNull(extractor.extract(""))
        assertNull(extractor.extract("   "))
    }

    @Test
    fun 长文本且无关键词时不猜() {
        assertNull(
            extractor.extract(
                "尊敬的会员，您于 2024 年 3 月 18 日在上海市浦东新区世纪大道 100 号完成消费，" +
                    "金额 268 元，感谢您的支持，欢迎再次光临。"
            )
        )
    }
}
