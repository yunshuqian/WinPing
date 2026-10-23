package io.winping.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** 候选打分的各条规则可单独断言。跑在 commonTest，两端共用的实现都被验证。 */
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
    fun 金额紧贴元字时不会冒充验证码() {
        // 「最近信号」判定：金额紧贴「元」、真码紧贴「验证码」，谁离得近听谁的。
        // 只按「窗口里有关键词就加分」时 2888 与 938475 同分，先到先得会取错（探针 2026-10-21）。
        assertEquals("938475", extractor.extract("您消费了 2888 元，验证码 938475"))
    }

    @Test
    fun 流水号不因邻近关键词冒充验证码() {
        assertEquals("123456", extractor.extract("流水号 654321，您的验证码 123456 请勿泄露"))
    }

    @Test
    fun 电话号码的分段不会被拼成伪候选() {
        // 400-800-1234 前两段会被 3-3 拼接拼成 400800（伪 6 位），拼接后缀必须排除「分隔符+数字」。
        assertEquals("123456", extractor.extract("客服电话 400-800-1234，您的验证码 123456"))
    }

    @Test
    fun 四四分组的八位验证码会被拼接() {
        assertEquals("44712288", extractor.extract("您的验证码 4471 2288，五分钟内有效"))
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
                    "金额 268 元，感谢您的支持，欢迎再次光临。",
            ),
        )
    }

    @Test
    fun 通告里的编号不当验证码() {
        // 阿里云安全通告：6 位 CVE 编号位置靠前，仅靠位数就能过阈值；无关键词时不得采纳。
        assertNull(
            extractor.extract(
                "【阿里云】尊敬的用户：【安全风险通告】PHP 曝出远程代码执行漏洞" +
                    "（CVE-2026-109618、CVE-2026-109619），请尽快自查并升级。",
            ),
        )
    }

    @Test
    fun 字母数字混合码() {
        assertEquals("K4X9T", extractor.extract("Your Steam Guard code is K4X9T"))
        assertEquals("A1B2C3", extractor.extract("Your code is A1B2C3"))
        assertEquals("AB12CD", extractor.extract("Your code is AB12CD"))
        assertEquals("a1b2c3", extractor.extract("Your code is a1b2c3"))
        assertEquals("A123456", extractor.extract("【某平台】验证码：A123456"))
        assertEquals("1234AB", extractor.extract("【某平台】验证码：1234AB"))
    }

    @Test
    fun 纯字母码() {
        assertEquals("ABCD", extractor.extract("Your code is ABCD"))
        assertEquals("ABCDEF", extractor.extract("Your code is ABCDEF"))
        assertEquals("ABCDEF", extractor.extract("【某平台】验证码：ABCDEF"))
        assertEquals("ABCDEF", extractor.extract("ABCDEF is your verification code"))
        assertEquals("abcdef", extractor.extract("code: abcdef"))
    }

    @Test
    fun 英文正文不会被当成字母码() {
        assertNull(extractor.extract("Please verify your iPhone15 device"))
        assertNull(extractor.extract("Your order A123456 has shipped"))
        assertNull(extractor.extract("Visit example.com/verify/abcd for help"))
        assertEquals("123456", extractor.extract("Please use the code below to verify your account: 123456"))
        assertEquals("123456", extractor.extract("Your Google verification code is 123456"))
        assertEquals("ABCD", extractor.extract("AMAZON VERIFICATION CODE: ABCD"))
        assertEquals("ABCDEF", extractor.extract("YOUR VERIFICATION CODE IS ABCDEF"))
    }

    @Test
    fun 动态密码与一次性密码() {
        assertEquals("123456", extractor.extract("【工商银行】您正在办理业务，动态密码：123456"))
        assertEquals("8899", extractor.extract("您的动态密码为8899，请勿泄露"))
        assertEquals("123456", extractor.extract("Your one-time password is 123456"))
    }

    @Test
    fun 三位码() {
        assertEquals("123", extractor.extract("验证码：123"))
        assertEquals("123", extractor.extract("Your code is 123"))
        assertNull(extractor.extract("金额 100 元"))
        assertNull(extractor.extract("流水号 123"))
        assertNull(extractor.extract("客服电话 400-800-1234"))
    }
}
