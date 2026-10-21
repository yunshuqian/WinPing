package io.winping.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** wire 契约守卫：schema 必须跟得上 `Envelope` 的字段与常量，防止再次漂移（审查 R-47）。 */
class EnvelopeSchemaTest {

    private val schema: JsonObject = Json.parseToJsonElement(schemaFile().readText()).jsonObject

    @Test
    fun schema覆盖Envelope的全部wire字段() {
        // encodeDefaults 打开后每个字段都会上线，schema 的 additionalProperties:false 必须放行它们
        val encoded = Json.parseToJsonElement(Envelope.encode(sample())).jsonObject.keys
        val declared = schema.getValue("properties").jsonObject.keys

        assertTrue(declared.containsAll(encoded), "schema 缺少字段: ${encoded - declared}")
    }

    @Test
    fun required只引用已声明字段且版本与代码一致() {
        val declared = schema.getValue("properties").jsonObject.keys
        val required = schema.getValue("required").jsonArray.map { it.jsonPrimitive.content }

        assertTrue(declared.containsAll(required), "required 引用了未声明字段: ${required - declared}")
        val version = schema.getValue("properties").jsonObject.getValue("v").jsonObject
            .getValue("const").jsonPrimitive.int
        assertEquals(Envelope.VERSION, version)
    }

    @Test
    fun 正文长度上限与代码一致() {
        val maxLength = schema.getValue("properties").jsonObject.getValue("body").jsonObject
            .getValue("maxLength").jsonPrimitive.int

        assertEquals(Envelope.MAX_BODY_LENGTH, maxLength)
    }

    private fun sample() = Envelope(
        id = "android-1-1",
        deviceId = "android-1",
        seq = 1,
        sentAt = 1_760_000_000_000L,
        from = "1069000",
        body = "",
        sealed = "AAAA",
    )

    private fun schemaFile(): File = generateSequence(File(".").absoluteFile) { it.parentFile }
        .map { File(it, "protocol/envelope.schema.json") }
        .first { it.isFile }
}
