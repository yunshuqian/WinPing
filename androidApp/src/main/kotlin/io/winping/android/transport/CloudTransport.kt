package io.winping.android.transport

import io.winping.core.Envelope
import io.winping.core.SendResult
import io.winping.core.Transport

/**
 * 出站适配器之二（**预留**）：云端中转。
 *
 * 这里刻意只留契约与接入点，不写实现 —— 见 ARCHITECTURE.md / ADR-002。
 * 真正接云端时，只改这一个类，`core` 与其它适配器零改动。
 *
 * 需要补的东西，按顺序：
 *  1. **端到端加密**。当前信封是明文 JSON，局域网可以接受，跨公网不行。
 *  2. 鉴权从配对密钥换成设备令牌（`Envelope.deviceId` 已经预留）。
 *  3. 拓扑相反：桌面端是客户端，主动连出来订阅，而不是像局域网那样被连。
 *  4. 补发协议只需 `seq`：云端按 `(deviceId, seq)` 返回缺口，客户端补齐。
 */
class CloudTransport(
    private val endpoint: String,
    private val deviceId: String,
) : Transport {

    override val name: String = "cloud"

    /** 走的是云，不是局域网 —— 这个值直接写进 `Envelope.route`，不再由别处猜。 */
    override val route: String = Envelope.ROUTE_CLOUD

    override suspend fun connect() {
        throw UnsupportedOperationException(
            "cloud transport not implemented yet — implement $endpoint for device $deviceId; " +
                "see ADR-002 for the required changes"
        )
    }

    override suspend fun send(envelope: Envelope): SendResult =
        SendResult.Unavailable("cloud transport not implemented")

    override fun isOpen(): Boolean = false

    override fun close() = Unit

    companion object {
        /** 组装根按这个 scheme 把 endpoint 路由到本适配器。 */
        const val SCHEME = "winping-cloud://"
    }
}
