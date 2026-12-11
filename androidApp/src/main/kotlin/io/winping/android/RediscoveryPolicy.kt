package io.winping.android

/** 自动重发现的触发条件与监听上限：连续失败、限频、仅局域网 ws:// 才自愈。 */
internal object RediscoveryPolicy {

    /** 连续失败这么多轮才考虑自动重发现；单轮偶发断连不值得折腾。 */
    private const val REDISCOVER_AFTER_FAILURES = 3

    /** 限频：桌面端没开的夜里最多每两分钟听一次信标。 */
    private const val REDISCOVER_MIN_INTERVAL_MS = 120_000L

    /** 单次监听上限；桌面端无对端时 10s 一发信标，12s 窗口可保证至少听到一次。 */
    const val REDISCOVER_TIMEOUT_MS = 12_000L

    /** 只有 ws:// 才配用信标自愈；wss:// / 云端地址不能被局域网信标覆盖。 */
    fun shouldRediscover(failures: Int, lastRediscoverAt: Long, endpoint: String?, now: Long): Boolean {
        if (failures < REDISCOVER_AFTER_FAILURES) return false
        if (endpoint?.startsWith("ws://") != true) return false
        return now - lastRediscoverAt >= REDISCOVER_MIN_INTERVAL_MS
    }
}
