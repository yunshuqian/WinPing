package io.winping.core

/**
 * 验证码提取：候选打分，而非单条正则。流程：归一化 → 枚举数字/字母候选 → 按上下文打分 → 取过阈值的最高分。
 * 数字码沿用原规则；字母码只在关键词附近出现时参与，避免把正文里的英文单词当验证码。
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
            val token = match.value
            val kind = kindOf(token)
            if (kind != Kind.DIGITS && token.length < 4) continue
            if (kind == Kind.DIGITS && token.length == 3 &&
                !isThreeDigitCandidate(match.range, contextRanges, noiseRanges)
            ) {
                continue
            }
            if (kind == Kind.LETTERS && !isLetterCandidate(token, match.range, text, contextRanges)) continue
            if (kind == Kind.MIXED && !isMixedCandidate(token, match.range, text, contextRanges)) continue

            var score = 0.0

            // 位置：越靠前越像验证码（验证码短信通常开门见山）
            val relative = match.range.first.toDouble() / text.length.coerceAtLeast(1)
            score += (1.0 - relative) * WEIGHT_POSITION

            score += lengthScore(kind, token.length)

            // 全文语境
            if (hasContext) score += WEIGHT_GLOBAL_CONTEXT
            if (hasNoise) score -= PENALTY_NOISE

            val noiseDist = nearestDistance(match.range, noiseRanges)
            if (kind == Kind.DIGITS) {
                // 数字码沿用原来的「最近信号」，保证已有排序不变。
                val contextDist = nearestDistance(match.range, contextRanges)
                when {
                    contextDist <= NEARBY_WINDOW && contextDist < noiseDist -> score += WEIGHT_NEARBY_CONTEXT
                    noiseDist <= NEARBY_WINDOW && noiseDist < contextDist -> score -= PENALTY_NOISE_NEARBY
                }
            } else {
                // 字母码区分方向：关键词在左是强信号，在右只认「ABCDEF is your code」这类句式。
                val before = nearestDistanceBefore(match.range, contextRanges)
                val after = nearestDistanceAfter(match.range, contextRanges)
                when {
                    before <= NEARBY_WINDOW && before <= noiseDist -> score += WEIGHT_NEARBY_CONTEXT
                    after <= NEARBY_WINDOW && after <= noiseDist -> score += WEIGHT_NEARBY_CONTEXT_AFTER
                    noiseDist <= NEARBY_WINDOW -> score -= PENALTY_NOISE_NEARBY
                }
            }

            // 年份 / 世纪开头的数字基本不是验证码
            if (kind == Kind.DIGITS && (token.startsWith("19") || token.startsWith("20"))) {
                score -= PENALTY_YEAR_LIKE
            }

            if (score > bestScore) {
                bestScore = score
                best = token
            }
        }

        if (best == null) return null
        // 无任何验证码关键词时，只认「整条正文就是一个码」；长正文里的数字多是单号/CVE，不能当验证码收。
        if (!hasContext && text.trim() != best) return null
        return if (bestScore >= threshold) best else null
    }

    private fun kindOf(token: String): Kind {
        var digit = false
        var letter = false
        for (ch in token) {
            if (ch in '0'..'9') digit = true
            if (ch in 'A'..'Z' || ch in 'a'..'z') letter = true
        }
        return when {
            digit && !letter -> Kind.DIGITS
            letter && !digit -> Kind.LETTERS
            else -> Kind.MIXED
        }
    }

    private fun lengthScore(kind: Kind, length: Int): Double = when (kind) {
        Kind.DIGITS -> when (length) {
            6 -> WEIGHT_SIX_DIGIT
            4 -> WEIGHT_FOUR_DIGIT
            5, 8 -> WEIGHT_OTHER_LENGTH
            else -> 0.0
        }

        Kind.MIXED -> if (length == 5 || length == 6) WEIGHT_MIXED_CODE else WEIGHT_MIXED_OTHER
        Kind.LETTERS -> if (length == 5 || length == 6) WEIGHT_LETTER_CODE else WEIGHT_LETTER_OTHER
    }

    /** 混合码必须离关键词足够近；关键词在右时只认全大写码 + `is/是/为/冒号`，避免产品名误报。 */
    private fun isMixedCandidate(
        token: String,
        range: IntRange,
        text: String,
        contexts: List<IntRange>,
    ): Boolean {
        if (isAddressLike(range, text)) return false
        if (nearestDistanceBefore(range, contexts) <= MIXED_BEFORE_WINDOW) return true
        val allUpper = token.none { it in 'a'..'z' }
        return allUpper &&
            token.length >= 5 &&
            nearestDistanceAfter(range, contexts) <= MIXED_AFTER_WINDOW &&
            followedByCopula(range, text)
    }

    /** 3 位数字只在关键词前 4 字符内、且不在噪声词附近时才算候选；否则金额、电话、尾号会大量误报。 */
    private fun isThreeDigitCandidate(
        range: IntRange,
        contexts: List<IntRange>,
        noises: List<IntRange>,
    ): Boolean {
        val before = nearestDistanceBefore(range, contexts)
        if (before > THREE_DIGIT_WINDOW) return false
        return before <= nearestDistanceBefore(range, noises)
    }

    /** 纯字母码只在关键词附近认；大写靠位置，小写还要求关键词后紧跟分隔符。 */
    private fun isLetterCandidate(
        token: String,
        range: IntRange,
        text: String,
        contexts: List<IntRange>,
    ): Boolean {
        if (contexts.any { it.first <= range.last && range.first <= it.last }) return false
        if (token.uppercase() in LETTER_STOPWORDS) return false
        if (isAddressLike(range, text)) return false

        val before = nearestDistanceBefore(range, contexts)
        val after = nearestDistanceAfter(range, contexts)
        val allUpper = token.all { it in 'A'..'Z' }
        if (allUpper) {
            return before <= LETTER_BEFORE_WINDOW ||
                (after <= LETTER_AFTER_WINDOW && followedByCopula(range, text))
        }
        // 小写纯字母在英文正文里太容易撞词，只认「code: abcdef」这种带分隔符的写法。
        return before <= LETTER_BEFORE_WINDOW && hasDelimiterBefore(range, text)
    }

    /** 关键词在右时，码后必须紧跟 `is / 是 / 为 / 冒号`，排除 "AMAZON VERIFICATION CODE: ABCD" 里的品牌名。 */
    private fun followedByCopula(candidate: IntRange, text: String): Boolean {
        var i = candidate.last + 1
        while (i < text.length && text[i].isWhitespace()) i++
        if (i >= text.length) return false
        if (text[i] in COPULA_CHARS) return true
        val next = text.substring(i, minOf(i + 2, text.length))
        return next.equals("is", ignoreCase = true) &&
            (i + 2 >= text.length || !text[i + 2].isLetterOrDigit())
    }

    private fun hasDelimiterBefore(candidate: IntRange, text: String): Boolean {
        var i = candidate.first - 1
        while (i >= 0 && text[i].isWhitespace()) i--
        return i >= 0 && text[i] in DELIMITER_CHARS
    }

    /** 排除邮箱、URL 里的局部字符串，避免把 "example" 这类域名片段当纯字母码。 */
    private fun isAddressLike(candidate: IntRange, text: String): Boolean {
        val before = text.getOrNull(candidate.first - 1)
        if (before == '@' || before == '/' || before == '\\') return true

        val after = text.getOrNull(candidate.last + 1)
        if (after == '@' || after == '/' || after == '\\') return true
        if (after == '.') {
            val next = text.getOrNull(candidate.last + 2)
            return next != null && next.isLetterOrDigit()
        }
        return false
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

    /** 只统计位于候选左侧的关键词距离；没有则返回 [Int.MAX_VALUE]。 */
    private fun nearestDistanceBefore(candidate: IntRange, keywords: List<IntRange>): Int {
        var best = Int.MAX_VALUE
        for (keyword in keywords) {
            if (keyword.last < candidate.first) {
                val distance = candidate.first - keyword.last - 1
                if (distance < best) best = distance
            }
        }
        return best
    }

    /** 只统计位于候选右侧的关键词距离；没有则返回 [Int.MAX_VALUE]。 */
    private fun nearestDistanceAfter(candidate: IntRange, keywords: List<IntRange>): Int {
        var best = Int.MAX_VALUE
        for (keyword in keywords) {
            if (keyword.first > candidate.last) {
                val distance = keyword.first - candidate.last - 1
                if (distance < best) best = distance
            }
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

    private enum class Kind { DIGITS, MIXED, LETTERS }

    private companion object {
        const val DEFAULT_THRESHOLD = 4.0
        const val NEARBY_WINDOW = 12

        /** 3 位数字允许的左侧关键词距离；没有关键词一律不算。 */
        const val THREE_DIGIT_WINDOW = 4

        /** 混合码允许的上下文距离：左侧更严（"code is X"），右侧只配合 `is/是` 句式。 */
        const val MIXED_BEFORE_WINDOW = 4
        const val MIXED_AFTER_WINDOW = 12

        /** 纯字母码的上下文距离；右侧同样要求 `is/是` 句式。 */
        const val LETTER_BEFORE_WINDOW = 5
        const val LETTER_AFTER_WINDOW = 12

        const val WEIGHT_POSITION = 2.0
        const val WEIGHT_SIX_DIGIT = 3.0
        const val WEIGHT_FOUR_DIGIT = 2.0
        const val WEIGHT_OTHER_LENGTH = 1.0
        const val WEIGHT_MIXED_CODE = 3.0
        const val WEIGHT_MIXED_OTHER = 2.0
        const val WEIGHT_LETTER_CODE = 2.5
        const val WEIGHT_LETTER_OTHER = 1.5
        const val WEIGHT_GLOBAL_CONTEXT = 3.0
        const val WEIGHT_NEARBY_CONTEXT = 4.0
        const val WEIGHT_NEARBY_CONTEXT_AFTER = 1.0
        const val PENALTY_NOISE = 2.0
        const val PENALTY_NOISE_NEARBY = 3.0
        const val PENALTY_YEAR_LIKE = 4.0

        val FULL_WIDTH_ZERO = '０'
        val FULL_WIDTH_NINE = '９'

        /** 关键词后允许出现的连接词：`ABCDEF is your code` / `ABCDEF 是您的验证码`。 */
        const val COPULA_CHARS = "是:：为"
        const val DELIMITER_CHARS = ":：=＝"

        /** 3-8 位数字、字母或混合 token；字母/混合码在代码里再卡到 4 位以上。 */
        val CANDIDATE = Regex("(?<![A-Za-z0-9])[A-Za-z0-9]{3,8}(?![A-Za-z0-9])")

        /** 3-3 分组拼接；后缀不能再是「数字或分隔符+数字」，否则 400-800-1234 这类电话会被拼成 400800。 */
        val SEPARATED_TRIPLET = Regex("(?<!\\d)(\\d{3})[ \\-_－‑](\\d{3})(?![ \\-_－‑]?\\d)")

        /** 4-4 分组拼接（4471 2288 这类 8 位验证码）。 */
        val SEPARATED_QUARTET = Regex("(?<!\\d)(\\d{4})[ \\-_－‑](\\d{4})(?!\\d)")

        val CONTEXT = Regex(
            "验证码|校验码|动态码|确认码|激活码|安全码|提取码|登录码|授权码|口令|密码|" +
                "認証番号|確認コード|認証コード|" +
                "\\bcode\\b|\\botp\\b|\\bpin\\b|passcode|password|verification|verify|2fa",
            RegexOption.IGNORE_CASE,
        )

        val NOISE = Regex(
            "订单|运单|快递|发票|金额|价格|元|¥|CNY|USD|电话|手机|地址|房间|车牌|账号|卡号|流水|有效期至",
            RegexOption.IGNORE_CASE,
        )

        /** 贴着关键词出现的常用英文词：它们是正文，不是验证码。 */
        val LETTER_STOPWORDS = setOf(
            "CODE", "PASSCODE", "PASSWORD", "OTP", "PIN", "SMS", "MFA", "TFA",
            "YOUR", "YOU", "THE", "THIS", "THAT", "WITH", "FROM", "FOR", "AND", "ARE", "NOT",
            "PLEASE", "IGNORE", "VALID", "MINUTE", "MINUTES", "ACCOUNT", "SECURITY", "LOGIN",
            "SIGN", "SHARE", "ANYONE", "ENTER", "USING", "CLICK", "HERE", "LINK", "BELOW", "ABOVE",
            "MESSAGE", "NOTICE", "ALERT", "ORDER", "DEVICE", "ACCESS", "BACKUP", "RECOVERY",
            "CONFIRM", "AUTH", "VERIFY", "GOOGLE", "APPLE", "GITHUB", "STEAM", "GUARD", "AMAZON",
            "FACEBOOK", "BANK", "CARD", "PAYMENT", "ONLY", "JUST", "HAVE", "BEEN", "WILL", "THAN",
            "THEN", "WHEN", "WHAT", "USER", "NAME", "TIME", "PAGE", "NEXT", "SENT", "SEND",
            "RECEIVED", "EXPIRED", "WRONG", "CORRECT", "INVALID", "REQUIRED", "EXAMPLE", "SAMPLE",
            "UNIQUE", "SECRET", "SECURE", "RANDOM", "NUMERIC", "SINGLE", "FACTOR", "UNLOCK",
            "RESET", "SIGNUP", "REGISTER", "CHECK", "CHECKOUT",
        )
    }
}
