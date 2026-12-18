package io.winping.android.transport

import io.winping.android.config.EndpointPolicy
import io.winping.core.AesGcmSealer
import io.winping.core.EncryptedTransport
import io.winping.core.Transport

/** 按 endpoint scheme 选传输适配器；未知 scheme 返回 null，由调用方拒绝。 */
internal object TransportFactory {

    fun create(endpoint: String, deviceId: String, pairingKey: String): Transport? {
        if (!EndpointPolicy.localTargetAllowed(endpoint)) return null
        val base = when {
            endpoint.startsWith("ws://") || endpoint.startsWith("wss://") ->
                WebSocketTransport(endpoint, pairingKey, deviceId)

            else -> return null
        }
        return EncryptedTransport(base, AesGcmSealer(pairingKey))
    }
}
