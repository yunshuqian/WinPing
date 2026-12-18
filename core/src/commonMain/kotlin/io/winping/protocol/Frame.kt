package io.winping.protocol

import io.winping.core.Envelope
import io.winping.core.WIRE_JSON
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 控制帧 —— 手机与桌面之间除业务信封外的所有交互。与 [Envelope] 分开，避免业务结构被连接管理细节污染。
 * wire 格式 `{"type":"…", …}`，`type` 由 [SerialName] 固定，两端共用（commonMain）。
 */
@Serializable
sealed class Frame {

    @Serializable
    @SerialName("auth")
    data class Auth(
        val key: String,
        val deviceId: String,
    ) : Frame()

    @Serializable
    @SerialName("auth_ok")
    data class AuthOk(val session: String) : Frame()

    @Serializable
    @SerialName("auth_err")
    data class AuthErr(val reason: String) : Frame()

    @Serializable
    @SerialName("sms")
    data class Sms(val envelope: Envelope) : Frame()

    @Serializable
    @SerialName("ack")
    data class Ack(
        val id: String,
        val stored: Boolean,
        /** 桌面端实际复制的内容类型（CODE / MESSAGE），仅作可观测性回传。 */
        val mode: String = "",
        /** 缺省 true 兼容旧桌面；false 表示当前配置下重试无意义，手机应保留并暂停自动发送。 */
        val retryable: Boolean = true,
        /** 固定机器可读原因，不含短信内容、验证码或完整号码。 */
        val reason: String = "",
    ) : Frame()

    // 刻意不设 ping / pong 帧：两端都不发起，属死协议面。保活由 OkHttp pingInterval 与 TCP keepalive 承担。
}

object Protocol {
    fun encode(frame: Frame): String = WIRE_JSON.encodeToString(Frame.serializer(), frame)

    fun decode(raw: String): Frame = WIRE_JSON.decodeFromString(Frame.serializer(), raw)
}
