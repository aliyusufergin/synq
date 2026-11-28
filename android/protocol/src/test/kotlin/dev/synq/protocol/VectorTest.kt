package dev.synq.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Runs every case in protocol/vectors against this implementation. */
class VectorTest {
    private val dir = File(System.getProperty("synq.vectors") ?: error("synq.vectors not set"))

    private fun load(name: String): JsonObject = Json.parseToJsonElement(File(dir, name).readText()).jsonObject
    private fun JsonObject.str(k: String) = getValue(k).jsonPrimitive.content
    private fun JsonObject.list(k: String) = getValue(k).jsonArray.map { it.jsonObject }
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun decodeAll(bytes: ByteArray): List<Frame> {
        val d = FrameDecoder()
        d.append(bytes)
        val out = mutableListOf<Frame>()
        while (true) out += d.next() ?: break
        d.finish()
        return out
    }

    // ---- frames ----

    @Test fun framesValid() {
        val v = load("frames.json")
        assertEquals(Frame.MAX_LENGTH, v.getValue("max_length").jsonPrimitive.int)
        for (c in v.list("valid")) {
            val frames = decodeAll(hex(c.str("hex")))
            assertEquals(1, frames.size, c.str("name"))
            val f = frames[0]
            assertEquals(c.getValue("type").jsonPrimitive.int, f.type)
            val expected = c["payload"]?.jsonPrimitive?.content?.toByteArray() ?: hex(c.str("payload_hex"))
            assertContentEquals(expected, f.payload, c.str("name"))
            assertContentEquals(hex(c.str("hex")), f.encoded(), "re-encode ${c.str("name")}")
            if (f.type == Frame.JSON_TYPE) Message.objectFromPayload(f.payload)
        }
    }

    @Test fun framesStream() {
        val s = load("frames.json").getValue("stream").jsonObject
        val payloads = decodeAll(hex(s.str("hex"))).filter { it.type == Frame.JSON_TYPE }.map { String(it.payload) }
        assertEquals(s.getValue("expect").jsonArray.map { it.jsonPrimitive.content }, payloads)
    }

    @Test fun framesStreamByteByByte() {
        val s = load("frames.json").getValue("stream").jsonObject
        val d = FrameDecoder()
        var n = 0
        for (b in hex(s.str("hex"))) {
            d.append(byteArrayOf(b))
            while (d.next() != null) n++
        }
        d.finish()
        assertEquals(3, n)
    }

    @Test fun framesMaxLength() {
        val m = load("frames.json").getValue("max_length_frame").jsonObject
        val d = FrameDecoder()
        d.append(hex(m.str("header_hex")))
        assertNull(d.next())
        d.append(ByteArray(m.getValue("payload_length").jsonPrimitive.int))
        assertEquals(m.getValue("type").jsonPrimitive.int, assertNotNull(d.next()).type)
    }

    @Test fun framesInvalid() {
        for (c in load("frames.json").list("invalid")) {
            val name = c.str("name")
            val bytes = hex(c.str("hex"))
            when (c.str("error")) {
                "invalid_length" -> assertEquals(
                    FrameException.Kind.INVALID_LENGTH, assertFailsWith<FrameException>(name) { decodeAll(bytes) }.kind,
                )
                "truncated" -> assertEquals(
                    FrameException.Kind.TRUNCATED, assertFailsWith<FrameException>(name) { decodeAll(bytes) }.kind,
                )
                "invalid_payload" -> {
                    val f = decodeAll(bytes)[0]
                    assertFailsWith<Message.InvalidPayloadException>(name) { Message.objectFromPayload(f.payload) }
                    assertNull(Message.decode(f.payload))
                }
                else -> error("unknown error kind in $name")
            }
        }
    }

    // ---- messages ----

    @Test fun messagesValid() {
        for (c in load("messages.json").list("valid")) {
            val name = c.str("name")
            val msg = assertNotNull(Message.decode(c.str("json").toByteArray()), name)
            val expect = JsonObject(c.getValue("expect").jsonObject.filterValues { it !is JsonNull })
            assertEquals(expect, msg.toJson(), name)
            assertEquals(msg, Message.decode(msg.frame().payload), "round trip $name")
        }
    }

    @Test fun messagesIgnored() {
        for (c in load("messages.json").list("ignored")) {
            assertNull(Message.decode(c.str("json").toByteArray()), c.str("name"))
        }
    }

    // ---- identity ----

    @Test fun fingerprint() {
        val v = load("fingerprint.json")
        val der = Base64.getDecoder().decode(v.str("cert_der_base64"))
        assertEquals(v.str("fingerprint"), Fingerprint.ofCertificateDer(der))
        assertEquals(v.str("fingerprint"), Fingerprint.ofSpki(Base64.getDecoder().decode(v.str("spki_der_base64"))))
        for (r in v.list("rejected")) {
            assertFailsWith<IllegalArgumentException>(r.str("name")) {
                Fingerprint.ofCertificateDer(Base64.getDecoder().decode(r.str("cert_der_base64")))
            }
        }
    }

    @Test fun tooLargeToSend() {
        val e = assertFailsWith<FrameException> { Message.Clip("a".repeat(Frame.MAX_LENGTH)).frame() }
        assertEquals(FrameException.Kind.PAYLOAD_TOO_LARGE, e.kind)
        assertTrue(Message.Clip("a".repeat(Frame.MAX_LENGTH - 1 - 30)).frame().encoded().size <= 4 + Frame.MAX_LENGTH)
    }

    @Test fun decoderAppendWithOffset() {
        val bytes = byteArrayOf(9, 9) + Message.Ping(1).frame().encoded()
        val d = FrameDecoder()
        d.append(bytes, offset = 2)
        assertEquals(Message.Ping(1), Message.decode(assertNotNull(d.next()).payload))
    }

    // ---- pairing URI ----

    @Test fun pairingValid() {
        for (c in load("pairing_uri.json").list("valid")) {
            val e = c.getValue("expect").jsonObject
            val p = PairingUri.parse(c.str("uri"))
            assertEquals(e.str("fp"), p.fingerprint)
            assertEquals(e.str("token"), p.token)
            assertEquals(e.getValue("port").jsonPrimitive.int, p.port)
            assertEquals((e.getValue("hosts") as JsonArray).map { it.jsonPrimitive.content }, p.hosts)
            assertEquals(e["name"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content, p.name)
            assertEquals(p, PairingUri.parse(p.toString()), "round trip")
        }
    }

    @Test fun pairingInvalid() {
        for (c in load("pairing_uri.json").list("invalid")) {
            val expected = if (c.str("error") == "unsupported") PairingUri.ParseException.Kind.UNSUPPORTED
            else PairingUri.ParseException.Kind.INVALID
            val e = assertFailsWith<PairingUri.ParseException>(c.str("name")) { PairingUri.parse(c.str("uri")) }
            assertEquals(expected, e.kind, c.str("name"))
        }
    }

    // ---- files ----

    @Test fun fileNames() {
        for (c in load("filenames.json").list("cases")) {
            assertEquals(c.str("out"), FileName.sanitize(c.str("in")), c.str("in"))
        }
    }

    private fun receive(streamHex: String, chunk: Int): ByteArray {
        val v = load("filestream.json")
        val stream = hex(streamHex)
        val d = FrameDecoder()
        val rx = FileStreamReceiver(v.getValue("size").jsonPrimitive.content.toLong())
        var header: Message? = null
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < stream.size) {
            val end = minOf(i + chunk, stream.size)
            if (header == null) {
                d.append(stream, i, end - i)
                val f = d.next()
                if (f != null) {
                    header = Message.decode(f.payload)
                    out.write(rx.consume(d.takeRemaining()))
                }
            } else {
                out.write(rx.consume(stream, i, end - i))
            }
            i = end
        }
        rx.finish()
        assertEquals(Message.FileOpen(v.str("id"), Message.FileDirection.PUSH), header)
        return out.toByteArray()
    }

    @Test fun fileStream() {
        val v = load("filestream.json")
        for (chunk in listOf(1, 7, 4096, 1 shl 20)) {
            assertContentEquals(hex(v.str("data_hex")), receive(v.str("stream_hex"), chunk), "chunk $chunk")
        }
        val s = FileStreamSender()
        s.update(hex(v.str("data_hex")))
        assertContentEquals(hex(v.str("sha256_hex")), s.trailer())
    }

    @Test fun fileStreamTampered() {
        val v = load("filestream.json")
        val e = assertFailsWith<FileStreamReceiver.StreamException> { receive(v.str("tampered_hex"), 100) }
        assertEquals(FileStreamReceiver.StreamException.Kind.HASH_MISMATCH, e.kind)
    }

    @Test fun vectorsArePresent() {
        assertTrue(load("messages.json").list("valid").size > 10)
    }
}
