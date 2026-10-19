package io.winping.protocol

import io.winping.core.Envelope
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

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

    @Serializable
    @SerialName("ping")
    data class Ping(val at: Long) : Frame()

    @Serializable
    @SerialName("pong")
    data class Pong(val at: Long) : Frame()
}

object Protocol {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(frame: Frame): String = json.encodeToString(Frame.serializer(), frame)

    fun decode(raw: String): Frame = json.decodeFromString(Frame.serializer(), raw)
}
