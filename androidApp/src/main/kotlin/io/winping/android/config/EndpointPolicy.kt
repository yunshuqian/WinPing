package io.winping.android.config

import java.net.URI

/** 端点校验策略：scheme 白名单、回环拦截、明文只放行私有网段（审查 R-40 / R-42）。 */
internal object EndpointPolicy {

    enum class Check { OK, BLANK, LOOPBACK, NOT_PRIVATE, CLOUD_NOT_READY, UNSUPPORTED }

    /** 保存前校验：只接受 ws:// / wss://；`winping-cloud://` 尚未实现时明确拒绝，未知 scheme 一律不落盘。 */
    fun check(endpoint: String): Check {
        if (endpoint.isBlank()) return Check.BLANK
        val host = runCatching { URI(endpoint).host }.getOrNull()
        return when {
            endpoint.startsWith("ws://") -> when {
                host.isNullOrBlank() -> Check.UNSUPPORTED
                isLoopbackHost(host) -> Check.LOOPBACK
                !cleartextTargetAllowed(endpoint) -> Check.NOT_PRIVATE
                else -> Check.OK
            }

            endpoint.startsWith("wss://") ->
                if (host.isNullOrBlank()) Check.UNSUPPORTED else Check.OK

            endpoint.startsWith("winping-cloud://") -> Check.CLOUD_NOT_READY
            else -> Check.UNSUPPORTED
        }
    }

    /** 手机上 `127.0.0.1` / `localhost` 指向手机自身，不是桌面端。 */
    fun isLoopbackHost(host: String): Boolean {
        if (host.equals("localhost", ignoreCase = true)) return true
        if (host == "::1" || host == "[::1]") return true
        return host.substringBefore('.').toIntOrNull() == 127
    }

    /**
     * 明文目标校验：只在 scheme 为 `ws://` 时调用。`network-security-config` 不支持 CIDR，只能代码把关；
     * 回环已在外层拒绝，这里放行 RFC 1918 私有网段与 `.local`。
     */
    fun cleartextTargetAllowed(endpoint: String): Boolean {
        val host = runCatching { URI(endpoint).host }.getOrNull() ?: return false
        if (host.endsWith(".local", ignoreCase = true)) return true

        val octets = host.split('.')
        if (octets.size != 4) return false
        val nums = octets.map { it.toIntOrNull() ?: return false }
        if (nums.any { it !in 0..255 }) return false
        val (a, b) = nums
        return a == 10 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168)
    }
}
