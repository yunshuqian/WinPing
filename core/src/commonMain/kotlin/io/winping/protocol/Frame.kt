package io.winping.protocol

import io.winping.core.Envelope
import io.winping.core.WIRE_JSON
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 控制帧 —— 手机与桌面之间除业务信封外的所有交互。
 *
 * 与 [Envelope] 分开，是为了让业务数据结构不被连接管理细节污染。
 * 帧的 wire 格式是 `{"type":"…", …}`，`type` 由 [SerialName] 固定。
 *
 * 两端共用这一个类（`commonMain`），wire 契约不会再漂移。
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
    ) : Frame()

    // 这里原本还有 ping / pong 两个控制帧。两端都只实现了「收到就回」，谁都不发起，
    // 是永不发生的死协议面；保活实际由 OkHttp 的 pingInterval 与 TCP keepalive 承担。
    // 于是按「要么真做、要么删掉」删掉，避免读者以为存在应用层心跳。
}

object Protocol {
    fun encode(frame: Frame): String = WIRE_JSON.encodeToString(Frame.serializer(), frame)

    fun decode(raw: String): Frame = WIRE_JSON.decodeFromString(Frame.serializer(), raw)
}
