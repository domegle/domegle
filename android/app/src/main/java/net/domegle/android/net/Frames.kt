package net.domegle.android.net

import computer.iroh.BiStream
import computer.iroh.Connection
import computer.iroh.RecvStream
import computer.iroh.SendStream
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import net.domegle.android.core.Wire

/**
 * Newline-delimited JSON framing over an iroh bi-stream - the same wire format
 * the desktop node speaks, so a phone and a laptop can pair with each other.
 */

const val MAX_FRAME = 1 shl 20
private const val READ_CHUNK = 64 * 1024

val DomegleJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

class ProtocolException(message: String) : Exception(message)

/** Reads JSON objects off a [RecvStream]. */
class FrameReader(private val recv: RecvStream) {

    private val buffer = StringBuilder()
    private var pending = ByteArray(0)
    private var eof = false

    /** Next message, or null at end of stream. */
    suspend fun read(): JsonObject? {
        while (true) {
            val newline = pending.indexOf('\n'.code.toByte())
            if (newline >= 0) {
                val line = String(pending, 0, newline, Charsets.UTF_8).trim()
                pending = pending.copyOfRange(newline + 1, pending.size)
                if (line.isEmpty()) continue
                return try {
                    DomegleJson.parseToJsonElement(line) as? JsonObject
                        ?: throw ProtocolException("frame is not an object")
                } catch (e: ProtocolException) {
                    throw e
                } catch (e: Exception) {
                    throw ProtocolException("malformed frame: ${e.message}")
                }
            }

            if (eof) {
                if (pending.isNotEmpty()) throw ProtocolException("truncated frame at end of stream")
                return null
            }

            val chunk = try {
                recv.read(READ_CHUNK.toUInt())
            } catch (e: Exception) {
                // A closed connection surfaces as an FFI error; treat it as EOF.
                null
            }
            if (chunk == null || chunk.isEmpty()) {
                eof = true
                continue
            }
            if (pending.size + chunk.size > MAX_FRAME) throw ProtocolException("frame too large")
            pending += chunk
        }
    }
}

/** Writes JSON objects to a [SendStream]; sends are serialised by a mutex. */
class FrameWriter(private val send: SendStream) {

    private val mutex = Mutex()

    @Volatile
    var finished = false
        private set

    suspend fun write(message: JsonObject) {
        if (finished) return
        val payload = (DomegleJson.encodeToString(JsonObject.serializer(), message) + "\n")
            .toByteArray(Charsets.UTF_8)
        if (payload.size > MAX_FRAME) throw ProtocolException("frame too large")
        mutex.withLock { send.writeAll(payload) }
    }

    suspend fun finish() {
        if (finished) return
        finished = true
        runCatching { send.finish() }
    }
}

class Frames(val writer: FrameWriter, val reader: FrameReader)

fun BiStream.frames(): Frames = Frames(FrameWriter(send()), FrameReader(recv()))

/**
 * Close a connection without ever throwing at the call site.
 *
 * The Kotlin binding takes an application error code and a reason, unlike the
 * zero-argument close some other bindings expose.
 */
fun Connection.closeQuietly(code: Long = 0L, reason: String = "bye") {
    runCatching { close(code, reason.toByteArray()) }
}

/** Convenience for the protocol version stamped into every handshake frame. */
val PROTOCOL_VERSION: Int get() = Wire.PROTOCOL_VERSION
