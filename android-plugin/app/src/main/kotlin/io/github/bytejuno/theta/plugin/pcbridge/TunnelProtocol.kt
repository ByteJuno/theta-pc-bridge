package io.github.bytejuno.theta.plugin.pcbridge

import java.io.DataInputStream
import java.io.EOFException
import java.io.OutputStream
import java.nio.ByteBuffer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

internal object TunnelProtocol {
    const val HEADER_SIZE = 9
    const val MAX_PAYLOAD_LEN = 65536
    const val VERSION = 1

    const val FRAME_HELLO: Int = 0x01
    const val FRAME_HELLO_OK: Int = 0x02
    const val FRAME_HELLO_ERR: Int = 0x03
    const val FRAME_OPEN: Int = 0x04
    const val FRAME_OPEN_OK: Int = 0x05
    const val FRAME_OPEN_ERR: Int = 0x06
    const val FRAME_DATA: Int = 0x07
    const val FRAME_CLOSE: Int = 0x08
    const val FRAME_PING: Int = 0x09
    const val FRAME_PONG: Int = 0x0A
    const val FRAME_CTRL_REQ: Int = 0x0B
    const val FRAME_CTRL_RES: Int = 0x0C

    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    data class Frame(
        val type: Int,
        val streamId: Int,
        val payload: ByteArray = ByteArray(0),
    ) {
        fun encode(): ByteArray {
            require(payload.size <= MAX_PAYLOAD_LEN) {
                "Frame payload too large: ${payload.size} > $MAX_PAYLOAD_LEN"
            }
            val buf = ByteBuffer.allocate(HEADER_SIZE + payload.size)
            buf.put((type and 0xFF).toByte())
            buf.putInt(streamId)
            buf.putInt(payload.size)
            buf.put(payload)
            return buf.array()
        }

        fun jsonObject(): JsonObject {
            if (payload.isEmpty()) return JsonObject(emptyMap())
            return json.parseToJsonElement(payload.decodeToString()).jsonObject
        }
    }

    fun writeFrame(out: OutputStream, frame: Frame) {
        out.write(frame.encode())
        out.flush()
    }

    fun readFrame(input: DataInputStream): Frame? {
        val header = ByteArray(HEADER_SIZE)
        try {
            input.readFully(header)
        } catch (_: EOFException) {
            return null
        }
        val buf = ByteBuffer.wrap(header)
        val type = buf.get().toInt() and 0xFF
        val streamId = buf.int
        val length = buf.int
        if (length < 0 || length > MAX_PAYLOAD_LEN) {
            throw IllegalStateException("Invalid frame length: $length")
        }
        val payload = if (length == 0) {
            ByteArray(0)
        } else {
            ByteArray(length).also { input.readFully(it) }
        }
        return Frame(type = type, streamId = streamId, payload = payload)
    }

    fun makeJsonFrame(type: Int, body: JsonObject, streamId: Int = 0): Frame =
        Frame(type = type, streamId = streamId, payload = body.toString().encodeToByteArray())

    fun makePingFrame(timestampMs: Long, rttMs: Int? = null): Frame {
        val extraBytes = if (rttMs != null) {
            """{"rttMs":$rttMs}""".encodeToByteArray()
        } else {
            ByteArray(0)
        }
        val buf = ByteBuffer.allocate(8 + extraBytes.size)
        buf.putLong(timestampMs)
        buf.put(extraBytes)
        return Frame(type = FRAME_PING, streamId = 0, payload = buf.array())
    }

    fun parsePingPong(payload: ByteArray): Pair<Long, JsonObject> {
        if (payload.size < 8) {
            throw IllegalStateException("PING/PONG payload shorter than 8 bytes")
        }
        val buf = ByteBuffer.wrap(payload, 0, 8)
        val ts = buf.long
        val extra = if (payload.size > 8) {
            val text = payload.copyOfRange(8, payload.size).decodeToString()
            runCatching { json.parseToJsonElement(text).jsonObject }.getOrDefault(JsonObject(emptyMap()))
        } else {
            JsonObject(emptyMap())
        }
        return ts to extra
    }
}
