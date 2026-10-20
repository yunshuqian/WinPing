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
    fun 三位分组的分隔符会被拼接() {
        assertEquals("123456", extractor.extract("Your code is 123-456"))
    }

    @Test
    fun 空格分隔的三位分组也会被拼接() {
        // 空格分隔的 123 456 是真实存在的验证码排版，与「100 268」这种无关数字对无法区分，
        // 于是**刻意保留**：只在「两组各三位数字」之间拼接（见审查 R-32）。
        assertEquals("123456", extractor.extract("您的验证码是 123 456"))
    }

    @Test
    fun 日期不会被拼成伪候选() {
        // 老实现把「夹在数字之间的分隔符」一律删掉，2024-03-18 会被拼成 20240318 ——
        // 凭空造出一个 8 位候选去污染打分（见审查 R-32）。
        assertNull(extractor.extract("订单日期 2024-03-18，请注意查收"))
    }

    @Test
    fun 无关键词的短文本兜底() {
        // 6 位 + 开门见山：位置 2.0 + 位数 3.0 = 5.0，高于阈值 4.0，留出安全余量（见审查 R-33①）
        assertEquals("739153", extractor.extract("739153"))
    }

    @Test
    fun 恰好达到阈值的候选会被采纳() {
        // 显式锁定阈值语义：4 位无关键词短文本得分恰好 = 位置 2.0 + 位数 2.0 = 4.0 = 阈值。
        // 这条用例刻意贴着边界 —— 它锁的是「恰好达标就采纳」，改权重必须同时改这里。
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
