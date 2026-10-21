package io.winping.android.transport

import io.winping.core.AesGcmSealer
import io.winping.core.EncryptedTransport
import io.winping.core.Transport

/** 按 endpoint scheme 选传输适配器；未知 scheme 返回 null，由调用方拒绝（审查 R-40）。 */
internal object TransportFactory {

    fun create(endpoint: String, deviceId: String, pairingKey: String): Transport? {
        val base = when {
            endpoint.startsWith("ws://") || endpoint.startsWith("wss://") ->
                WebSocketTransport(endpoint, pairingKey, deviceId)

            else -> return null
        }
        // 加密守在端口边界：局域网与未来的云端共用这一层（ARCHITECTURE §3.2）。
        return EncryptedTransport(base, AesGcmSealer(pairingKey))
    }
}
