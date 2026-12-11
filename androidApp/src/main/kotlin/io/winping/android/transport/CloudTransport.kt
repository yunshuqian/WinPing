package io.winping.android.transport

import io.winping.core.Envelope
import io.winping.core.SendResult
import io.winping.core.Transport

/**
 * 出站适配器之二（预留）：云端中转，只留契约与接入点，方案见 README「架构设计」/ ADR-002。
 * 加密不在这里做：实现 [Transport] 即可，组装根会用 core 的 `EncryptedTransport` 统一封装，
 * 中转侧只能看到 `sealed` 密文（README「架构设计」§3.2）。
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
        /** 预留 scheme 标识：组装根（TransportFactory）现阶段不路由该 scheme（保存时亦拒绝），云端适配器接入后按此分派。 */
        const val SCHEME = "winping-cloud://"
    }
}
