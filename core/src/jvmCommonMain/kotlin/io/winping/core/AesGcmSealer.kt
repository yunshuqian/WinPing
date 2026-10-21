package io.winping.core

import kotlinx.serialization.Serializable
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 端到端加密实现：HKDF-SHA256 把配对密钥派生为 256-bit 密钥，再由 AES-256-GCM 封装信封的 body/code。
 * 密钥派生与加解密都在本类内完成，两端用同一把配对密钥构造，天然一致。
 */
class AesGcmSealer(pairingKey: String) : Sealer {

    private val key: SecretKeySpec = SecretKeySpec(
        Hkdf.derive(pairingKey.encodeToByteArray(), SALT, INFO, KEY_BYTES),
        KEY_ALGORITHM,
    )

    private val random = SecureRandom()

    override fun seal(envelope: Envelope): Envelope {
        if (envelope.sealed != null) return envelope // 已封装的信封不再二次封装，幂等。
        val plain = WIRE_JSON.encodeToString(SealedContent.serializer(), SealedContent(envelope.code, envelope.body))
        return envelope.copy(body = "", code = null, sealed = encrypt(plain))
    }

    override fun open(envelope: Envelope): Envelope {
        val cipher = envelope.sealed ?: return envelope
        val content = WIRE_JSON.decodeFromString(SealedContent.serializer(), decrypt(cipher))
        // sealed 置空：下游（历史落盘、sink 复制）只该看到明文 body/code，不碰密文。
        return envelope.copy(body = content.body, code = content.code, sealed = null)
    }

    private fun encrypt(plain: String): String {
        // nonce 每次新随机：GCM 的 nonce 复用会直接泄露密钥，绝不能用计数器或固定值。
        val nonce = ByteArray(NONCE_BYTES).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce))
        val wrapped = cipher.doFinal(plain.encodeToByteArray())
        return Base64.getEncoder().encodeToString(nonce + wrapped)
    }

    private fun decrypt(encoded: String): String {
        val raw = Base64.getDecoder().decode(encoded)
        require(raw.size > NONCE_BYTES) { "cipher too short" }
        val nonce = raw.copyOfRange(0, NONCE_BYTES)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce))
        // AEADBadTag 说明密钥错或密文被篡改，异常交给传输层回「解不开→stored=false」。
        return cipher.doFinal(raw, NONCE_BYTES, raw.size - NONCE_BYTES).decodeToString()
    }

    /** 密文里封的两个敏感字段；用 JSON 序列化，避免手工分隔符与正文撞车。 */
    @Serializable
    private data class SealedContent(val code: String?, val body: String)

    private companion object {
        const val KEY_ALGORITHM = "AES"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_BYTES = 32
        const val NONCE_BYTES = 12
        const val TAG_BITS = 128

        // 派生域隔离：不同用途/版本用不同 salt+info，不共用一把「万能密钥」。
        val SALT = "winping-e2e-salt".encodeToByteArray()
        val INFO = "winping/envelope/message-key/v1".encodeToByteArray()
    }
}

/**
 * HKDF-SHA256（RFC 5869）：把低熵的配对密钥扩成固定长度的高强度密钥。
 * 聚合成纯函数便于测向量；密钥派生逻辑只此一份，禁止另写。
 */
internal object Hkdf {
    fun derive(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val prk = hmac(salt, ikm)
        val okm = ByteArray(length)
        var t = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            val block = ByteArray(t.size + info.size + 1)
            System.arraycopy(t, 0, block, 0, t.size)
            System.arraycopy(info, 0, block, t.size, info.size)
            block[block.size - 1] = counter.toByte()
            t = hmac(prk, block)
            val copied = minOf(t.size, length - offset)
            System.arraycopy(t, 0, okm, offset, copied)
            offset += copied
            counter++
        }
        return okm
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(key, HMAC_ALGORITHM))
        return mac.doFinal(data)
    }

    private const val HMAC_ALGORITHM = "HmacSHA256"
}
