package io.winping.core

/**
 * 验证码提取：候选打分，而不是「关键词后紧跟数字」的单条正则。
 *
 * 流程：
 *  1. 归一化（全角数字、夹在数字中间的分隔符）；
 *  2. 枚举所有 4-8 位数字候选；
 *  3. 对每个候选按上下文打分（位数、位置、是否紧邻关键词、是否像订单号/年份）；
 *  4. 取最高分且超过阈值者。
 *
 * 相比单条正则，这种方式对「验证码：123456」「code 123456」「您的动态码为 8899」
 * 等不同语序都稳定，也更容易用单元测试覆盖各条打分规则。
 */
class ScoringCodeExtractor(
    private val threshold: Double = DEFAULT_THRESHOLD,
) : CodeExtractor {

    override fun extract(body: String): String? {
        if (body.isBlank()) return null
        val text = normalize(body)

        val candidates = CANDIDATE.findAll(text).toList()
        if (candidates.isEmpty()) return null

        val hasContext = CONTEXT.containsMatchIn(text)
        val hasNoise = NOISE.containsMatchIn(text)

        var best: String? = null
        var bestScore = Double.NEGATIVE_INFINITY

        for (match in candidates) {
            val digits = match.groupValues[1]
            var score = 0.0

            // 位置：越靠前越像验证码（验证码短信通常开门见山）
            val relative = match.range.first.toDouble() / text.length.coerceAtLeast(1)
            score += (1.0 - relative) * WEIGHT_POSITION

            // 位数：6 位最常见，其次 4 / 5 / 8
            score += when (digits.length) {
                6 -> WEIGHT_SIX_DIGIT
                4 -> WEIGHT_FOUR_DIGIT
                5, 8 -> WEIGHT_OTHER_LENGTH
                else -> 0.0
            }

            // 全文语境
            if (hasContext) score += WEIGHT_GLOBAL_CONTEXT
            if (hasNoise) score -= PENALTY_NOISE

            // 紧邻上下文：候选前后 12 个字符内出现关键词是强信号
            val from = (match.range.first - NEARBY_WINDOW).coerceAtLeast(0)
            val to = (match.range.last + NEARBY_WINDOW).coerceAtMost(text.lastIndex)
            if (CONTEXT.containsMatchIn(text.substring(from, to + 1))) {
                score += WEIGHT_NEARBY_CONTEXT
            }

            // 年份 / 世纪开头的数字基本不是验证码
            if (digits.startsWith("19") || digits.startsWith("20")) {
                score -= PENALTY_YEAR_LIKE
            }

            if (score > bestScore) {
                bestScore = score
                best = digits
            }
        }

        return if (bestScore >= threshold) best else null
    }

    private fun normalize(body: String): String {
        val fullWidth = buildString(body.length) {
            for (ch in body) {
                append(if (ch in FULL_WIDTH_ZERO..FULL_WIDTH_NINE) '0' + (ch - FULL_WIDTH_ZERO) else ch)
            }
        }
        // 拆掉夹在数字之间的分隔符，兼容 WhatsApp 的 123-456
        var current = fullWidth
        while (true) {
            val next = SEPARATOR_BETWEEN_DIGITS.replace(current, "")
            if (next == current) return current
            current = next
        }
    }

    private companion object {
        const val DEFAULT_THRESHOLD = 4.0
        const val NEARBY_WINDOW = 12

        const val WEIGHT_POSITION = 2.0
        const val WEIGHT_SIX_DIGIT = 3.0
        const val WEIGHT_FOUR_DIGIT = 2.0
        const val WEIGHT_OTHER_LENGTH = 1.0
        const val WEIGHT_GLOBAL_CONTEXT = 3.0
        const val WEIGHT_NEARBY_CONTEXT = 4.0
        const val PENALTY_NOISE = 2.0
        const val PENALTY_YEAR_LIKE = 4.0

        val FULL_WIDTH_ZERO = '０'
        val FULL_WIDTH_NINE = '９'

        val CANDIDATE = Regex("(?<!\\d)(\\d{4,8})(?!\\d)")

        val SEPARATOR_BETWEEN_DIGITS = Regex("(?<=\\d)[ \\-_－‑](?=\\d)")

        val CONTEXT = Regex(
            "验证码|校验码|动态码|确认码|激活码|安全码|提取码|登录码|口令|" +
                "認証番号|確認コード|認証コード|" +
                "\\bcode\\b|\\botp\\b|passcode|verification|verify|2fa",
            RegexOption.IGNORE_CASE,
        )

        val NOISE = Regex(
            "订单|运单|快递|发票|金额|价格|元|¥|CNY|USD|电话|手机|地址|房间|车牌|账号|卡号|流水|有效期至",
            RegexOption.IGNORE_CASE,
        )
    }
}
