package io.winping.core

/**
 * 验证码提取：候选打分，而非单条正则。流程：归一化 → 枚举 4-8 位数字候选 → 按上下文打分 → 取过阈值的最高分。
 * 对「验证码：123456 / code 123456 / 您的动态码为 8899」等不同语序稳定。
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
        val contextRanges = CONTEXT.findAll(text).map { it.range }.toList()
        val noiseRanges = NOISE.findAll(text).map { it.range }.toList()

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

            // 最近信号：关键词与噪声词谁离数字近听谁的，只看「窗口内有无关键词」会让金额与真码同分。
            val contextDist = nearestDistance(match.range, contextRanges)
            val noiseDist = nearestDistance(match.range, noiseRanges)
            when {
                contextDist <= NEARBY_WINDOW && contextDist < noiseDist -> score += WEIGHT_NEARBY_CONTEXT
                noiseDist <= NEARBY_WINDOW && noiseDist < contextDist -> score -= PENALTY_NOISE_NEARBY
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

    /** 候选与关键词之间的字符间隔（0 = 紧贴）；无任何关键词时返回 [Int.MAX_VALUE]。 */
    private fun nearestDistance(candidate: IntRange, keywords: List<IntRange>): Int {
        var best = Int.MAX_VALUE
        for (keyword in keywords) {
            val distance = when {
                keyword.first > candidate.last -> keyword.first - candidate.last - 1
                keyword.last < candidate.first -> candidate.first - keyword.last - 1
                else -> 0
            }
            if (distance < best) best = distance
        }
        return best
    }

    private fun normalize(body: String): String {
        val fullWidth = buildString(body.length) {
            for (ch in body) {
                append(if (ch in FULL_WIDTH_ZERO..FULL_WIDTH_NINE) '0' + (ch - FULL_WIDTH_ZERO) else ch)
            }
        }
        // 只拼等长分组（123-456 / 4471 2288）；拆所有分隔符会把日期、电话拼成伪候选（R-32）。
        return SEPARATED_QUARTET.replace(SEPARATED_TRIPLET.replace(fullWidth, "$1$2"), "$1$2")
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
        const val PENALTY_NOISE_NEARBY = 3.0
        const val PENALTY_YEAR_LIKE = 4.0

        val FULL_WIDTH_ZERO = '０'
        val FULL_WIDTH_NINE = '９'

        val CANDIDATE = Regex("(?<!\\d)(\\d{4,8})(?!\\d)")

        /** 3-3 分组拼接；后缀不能再是「数字或分隔符+数字」，否则 400-800-1234 这类电话会被拼成 400800。 */
        val SEPARATED_TRIPLET = Regex("(?<!\\d)(\\d{3})[ \\-_－‑](\\d{3})(?![ \\-_－‑]?\\d)")

        /** 4-4 分组拼接（4471 2288 这类 8 位验证码）。 */
        val SEPARATED_QUARTET = Regex("(?<!\\d)(\\d{4})[ \\-_－‑](\\d{4})(?!\\d)")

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
