package io.winping.android.transport

import io.winping.core.Envelope
import io.winping.core.SendResult
import io.winping.core.Transport

/**
 * 出站适配器之二（预留）：云端中转，只留契约与接入点，方案见 ARCHITECTURE.md / ADR-002。
 * 加密不在这里做：实现 [Transport] 即可，组装根会用 core 的 `EncryptedTransport` 统一封装，
 * 中转侧只能看到 `sealed` 密文（ARCHITECTURE §4.1.1）。
 */
class CloudTransport(
    private val endpoint: String,
    private val deviceId: String,
) : Transport {

    override val name: String = "cloud"

    override val route: String = Envelope.ROUTE_CLOUD

    override suspend fun connect() {
        throw UnsupportedOperationException(
            "cloud transport not implemented yet — implement $endpoint for device $deviceId; " +
                "see ADR-002 for the required changes",
        )
    }

    override suspend fun send(envelope: Envelope): SendResult = SendResult.Unavailable("cloud transport not implemented")

    override fun isOpen(): Boolean = false

    override fun close() = Unit

    companion object {
        /** 组装根按这个 scheme 把 endpoint 路由到本适配器。 */
        const val SCHEME = "winping-cloud://"
    }
}
