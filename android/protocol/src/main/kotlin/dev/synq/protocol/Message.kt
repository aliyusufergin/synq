package dev.synq.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** Messages from PROTOCOL.md section 7. */
sealed interface Message {
    enum class FileDirection(val wire: String) { PUSH("push"), PULL("pull") }

    data class Hello(val v: Long, val name: String, val platform: String) : Message
    data class Ping(val n: Long) : Message
    data class Pong(val n: Long) : Message
    data class Error(val code: String, val msg: String? = null) : Message
    data object Unpair : Message
    data class PairRequest(val token: String, val name: String, val platform: String) : Message
    data class PairOk(val name: String) : Message
    data class PairFail(val reason: String? = null) : Message
    data class Battery(val level: Int, val charging: Boolean) : Message
    data class Ring(val on: Boolean) : Message
    data class Clip(val text: String) : Message
    data class Url(val url: String) : Message
    data class Notif(
        val key: String, val pkg: String, val app: String,
        val title: String?, val text: String?, val time: Long,
    ) : Message
    data class NotifGone(val key: String) : Message
    data class NotifDismiss(val key: String) : Message
    data class FileOffer(val id: String, val name: String, val size: Long) : Message
    data class FileResult(val id: String, val ok: Boolean, val reason: String? = null) : Message
    data class FileCancel(val id: String) : Message
    data class FileOpen(val id: String, val dir: FileDirection) : Message

    class InvalidPayloadException : Exception("invalid payload")

    companion object {
        /** Parses a type 0x01 frame payload. Throws when it is not UTF-8 JSON whose top level is an object. */
        fun objectFromPayload(payload: ByteArray): JsonObject {
            val text = try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(payload)).toString()
            } catch (e: CharacterCodingException) {
                throw InvalidPayloadException()
            }
            val element = try { Json.parseToJsonElement(text) } catch (e: Exception) { throw InvalidPayloadException() }
            return element as? JsonObject ?: throw InvalidPayloadException()
        }

        /**
         * Decodes a frame payload. Returns null when the message must be ignored
         * (invalid payload, unknown type, missing or wrongly typed field).
         */
        fun decode(payload: ByteArray): Message? =
            try { decode(objectFromPayload(payload)) } catch (e: InvalidPayloadException) { null }

        fun decode(o: JsonObject): Message? {
            val f = Fields(o)
            return when (f.string("t")) {
                "hello" -> Hello(f.long("v") ?: return null, f.string("name") ?: return null, f.string("platform") ?: return null)
                "ping" -> Ping(f.long("n") ?: return null)
                "pong" -> Pong(f.long("n") ?: return null)
                "error" -> Error(f.string("code") ?: return null, (f.optString("msg") ?: return null).value)
                "pair.request" -> PairRequest(
                    f.string("token") ?: return null, f.string("name") ?: return null, f.string("platform") ?: return null,
                )
                "pair.ok" -> PairOk(f.string("name") ?: return null)
                "pair.fail" -> PairFail((f.optString("reason") ?: return null).value)
                "battery" -> {
                    val level = f.long("level") ?: return null
                    if (level !in 0..100) return null
                    Battery(level.toInt(), f.bool("charging") ?: return null)
                }
                "ring" -> Ring(f.bool("on") ?: return null)
                "clip" -> Clip(f.string("text") ?: return null)
                "url" -> Url(f.string("url") ?: return null)
                "notif" -> Notif(
                    key = f.string("key") ?: return null,
                    pkg = f.string("pkg") ?: return null,
                    app = f.string("app") ?: return null,
                    title = (f.optString("title") ?: return null).value,
                    text = (f.optString("text") ?: return null).value,
                    time = f.long("time") ?: return null,
                )
                "notif.gone" -> NotifGone(f.string("key") ?: return null)
                "unpair" -> Unpair
                "notif.dismiss" -> NotifDismiss(f.string("key") ?: return null)
                "file.offer" -> {
                    val size = f.long("size") ?: return null
                    if (size < 0) return null
                    FileOffer(f.string("id") ?: return null, f.string("name") ?: return null, size)
                }
                "file.result" -> FileResult(
                    f.string("id") ?: return null, f.bool("ok") ?: return null, (f.optString("reason") ?: return null).value,
                )
                "file.cancel" -> FileCancel(f.string("id") ?: return null)
                "file.open" -> {
                    val dir = FileDirection.entries.firstOrNull { it.wire == f.string("dir") } ?: return null
                    FileOpen(f.string("id") ?: return null, dir)
                }
                else -> null
            }
        }
    }
}

/** The message as a JSON object; absent optionals are left out. */
fun Message.toJson(): JsonObject = buildJsonObject {
    fun opt(k: String, v: String?) { if (v != null) put(k, v) }
    when (val m = this@toJson) {
        is Message.Hello -> { put("t", "hello"); put("v", m.v); put("name", m.name); put("platform", m.platform) }
        is Message.Ping -> { put("t", "ping"); put("n", m.n) }
        is Message.Pong -> { put("t", "pong"); put("n", m.n) }
        is Message.Error -> { put("t", "error"); put("code", m.code); opt("msg", m.msg) }
        is Message.PairRequest -> { put("t", "pair.request"); put("token", m.token); put("name", m.name); put("platform", m.platform) }
        is Message.PairOk -> { put("t", "pair.ok"); put("name", m.name) }
        is Message.PairFail -> { put("t", "pair.fail"); opt("reason", m.reason) }
        is Message.Battery -> { put("t", "battery"); put("level", m.level); put("charging", m.charging) }
        is Message.Ring -> { put("t", "ring"); put("on", m.on) }
        is Message.Clip -> { put("t", "clip"); put("text", m.text) }
        is Message.Url -> { put("t", "url"); put("url", m.url) }
        is Message.Notif -> {
            put("t", "notif"); put("key", m.key); put("pkg", m.pkg); put("app", m.app)
            opt("title", m.title); opt("text", m.text); put("time", m.time)
        }
        is Message.NotifGone -> { put("t", "notif.gone"); put("key", m.key) }
        is Message.NotifDismiss -> { put("t", "notif.dismiss"); put("key", m.key) }
        Message.Unpair -> put("t", "unpair")
        is Message.FileOffer -> { put("t", "file.offer"); put("id", m.id); put("name", m.name); put("size", m.size) }
        is Message.FileResult -> { put("t", "file.result"); put("id", m.id); put("ok", m.ok); opt("reason", m.reason) }
        is Message.FileCancel -> { put("t", "file.cancel"); put("id", m.id) }
        is Message.FileOpen -> { put("t", "file.open"); put("id", m.id); put("dir", m.dir.wire) }
    }
}

/** UTF-8 JSON payload for a type 0x01 frame. */
fun Message.payload(): ByteArray = toJson().toString().toByteArray(Charsets.UTF_8)

/** Throws [FrameException] PAYLOAD_TOO_LARGE when the message does not fit in one frame. */
fun Message.frame(): Frame {
    val p = payload()
    if (p.size + 1 > Frame.MAX_LENGTH) throw FrameException(FrameException.Kind.PAYLOAD_TOO_LARGE)
    return Frame(Frame.JSON_TYPE, p)
}

/** Strict field access. */
private class Fields(private val o: JsonObject) {
    /** Wrapper so "present and valid (maybe null)" differs from "wrongly typed". */
    class Opt<T>(val value: T?)

    private fun prim(k: String): JsonPrimitive? = o[k] as? JsonPrimitive

    fun string(k: String): String? = prim(k)?.takeIf { it.isString }?.content?.takeIf { wellFormed(it) }

    fun optString(k: String): Opt<String>? {
        val v: JsonElement? = o[k]
        if (v == null || v is JsonNull) return Opt(null)
        val p = v as? JsonPrimitive ?: return null
        return if (p.isString && wellFormed(p.content)) Opt(p.content) else null
    }

    /** False when the string has an unpaired surrogate (possible via "\\ud800" escapes). */
    private fun wellFormed(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c.isHighSurrogate()) {
                if (i + 1 >= s.length || !s[i + 1].isLowSurrogate()) return false
                i += 2
                continue
            }
            if (c.isLowSurrogate()) return false
            i++
        }
        return true
    }

    fun bool(k: String): Boolean? {
        val p = prim(k) ?: return null
        if (p.isString || p is JsonNull) return null
        return p.booleanOrNull
    }

    fun long(k: String): Long? {
        val p = prim(k) ?: return null
        if (p.isString || p is JsonNull) return null
        val c = p.content
        // Integers only: no fraction or exponent.
        if (c.any { it == '.' || it == 'e' || it == 'E' }) return null
        return p.longOrNull
    }
}
