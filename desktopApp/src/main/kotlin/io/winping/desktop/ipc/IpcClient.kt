package io.winping.desktop.ipc

import io.winping.core.Envelope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.Socket

/** 守护进程状态快照，字段与 Go 侧 ipc.Snapshot 一致。 */
@Serializable
data class IpcSnapshot(
    val listen: String,
    val port: Int,
    val maxConnections: Int,
    val pairingKey: String,
    val autoStart: Boolean,
    val trayResident: Boolean,
    val online: Boolean,
    val uptimeSeconds: Long,
    val entries: List<Envelope>,
)

/** IPC 响应：ok=false 时 error 有内容；data 视命令而定（snapshot / refresh_key / 空）。 */
@Serializable
data class IpcResponse(
    val ok: Boolean,
    val error: String = "",
    val data: JsonElement? = null,
)

/**
 * UI ↔ 守护进程的短连接客户端：每次请求建连、写一行、读一行即断开。
 * UI 自身不碰剪贴板/历史/密钥/端口，所有副作用都经此回到 daemon。
 */
object Ipc {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = false
    }

    private fun request(cmd: String, params: Map<String, JsonElement> = emptyMap()): IpcResponse? {
        val target = readTarget() ?: return null
        val (port, token) = target
        return runCatching {
            Socket("127.0.0.1", port).use { socket ->
                val body = buildJsonObject {
                    put("token", token)
                    put("cmd", cmd)
                    params.forEach { (k, v) -> put(k, v) }
                }
                PrintWriter(socket.getOutputStream(), true).use { out ->
                    out.println(json.encodeToString(JsonElement.serializer(), body))
                    BufferedReader(InputStreamReader(socket.getInputStream())).use { reader ->
                        json.decodeFromString<IpcResponse>(reader.readLine())
                    }
                }
            }
        }.getOrNull()
    }

    fun snapshot(): IpcSnapshot? {
        val resp = request("snapshot") ?: return null
        val data = resp.data ?: return null
        return runCatching { json.decodeFromJsonElement(IpcSnapshot.serializer(), data) }.getOrNull()
    }

    /** 返回新密钥，失败返回 null。 */
    fun refreshKey(): String? {
        val resp = request("refresh_key") ?: return null
        val data = resp.data ?: return null
        return runCatching { data.jsonObject.getValue("pairingKey").jsonPrimitive.content }.getOrNull()
    }

    /** 改端口：成功返回 null，失败返回原因。 */
    fun changePort(port: Int): String? {
        val resp = request("change_port", mapOf("port" to JsonPrimitive(port)))
            ?: return "守护进程未响应"
        return if (resp.ok) null else resp.error
    }

    /** 改连接上限：成功返回 null，失败返回原因（审查 R-53(10-21)）。 */
    fun changeMaxConnections(n: Int): String? {
        val resp = request("change_max_connections", mapOf("maxConnections" to JsonPrimitive(n)))
            ?: return "守护进程未响应"
        return if (resp.ok) null else resp.error
    }

    fun clearHistory(): Boolean = request("clear_history")?.ok == true

    fun recopy(id: String) {
        request("recopy", mapOf("id" to JsonPrimitive(id)))
    }

    fun setAutoStart(enabled: Boolean) {
        request("set_autostart", mapOf("enabled" to JsonPrimitive(enabled)))
    }

    fun setTrayResident(enabled: Boolean) {
        request("set_tray_resident", mapOf("enabled" to JsonPrimitive(enabled)))
    }

    fun shutdown() {
        request("shutdown")
    }

    /** 读取 daemon 落盘的 ipc.txt（端口 + token），daemon 未运行则返回 null。 */
    private fun readTarget(): Pair<Int, String>? {
        val path = File(
            System.getProperty("user.home") ?: ".",
        ).resolve(".winping").resolve("ipc.txt")
        val lines = runCatching { path.readLines() }.getOrNull() ?: return null
        if (lines.size < 2) return null
        val port = lines[0].trim().toIntOrNull() ?: return null
        val token = lines[1].trim()
        if (token.isEmpty()) return null
        return port to token
    }
}
