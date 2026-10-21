package io.winping.core

/**
 * 传输装饰器：所有 [Transport] 的出站信封都在这里统一加密，与具体通道无关。
 * LAN 与云端共用同一层，适配器只负责搬运密文，不感知明文字段（见 ARCHITECTURE §4.1.1）。
 */
class EncryptedTransport(
    private val delegate: Transport,
    private val sealer: Sealer,
) : Transport {

    override val name: String = "${delegate.name}+e2e"

    override val route: String get() = delegate.route

    override suspend fun connect() = delegate.connect()

    override suspend fun send(envelope: Envelope): SendResult =
        delegate.send(sealer.seal(envelope))

    override fun isOpen(): Boolean = delegate.isOpen()

    override fun close() = delegate.close()
}
