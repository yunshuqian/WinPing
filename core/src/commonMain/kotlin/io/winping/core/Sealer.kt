package io.winping.core

/**
 * 端到端加密端口：封/解信封的敏感字段（body、code）。实现见 jvmCommonMain 的 [AesGcmSealer]。
 * 两端各自用同一把配对密钥构造实现，密钥一致即密文互通；换密钥由组装根同步重建。
 */
interface Sealer {
    /** 把 body/code 封进 [Envelope.sealed]，返回 body/code 已置空的新信封；明文实现原样返回。 */
    fun seal(envelope: Envelope): Envelope

    /** 反向解开为明文字段；密文损坏或密钥不匹配时抛异常，由传输层回「解不开」。 */
    fun open(envelope: Envelope): Envelope
}

/** 明文直通实现：只用于测试或显式对照，生产端所有传输都由 [EncryptedTransport] 包装。 */
object PlainSealer : Sealer {
    override fun seal(envelope: Envelope): Envelope = envelope

    override fun open(envelope: Envelope): Envelope {
        // 明文实现却收到密文 = 两端加密配置不一致，交上层走「解不开→stored=false」，绝不静默产出空正文。
        require(envelope.sealed == null) { "sealed payload present but sealer is plain" }
        return envelope
    }
}
