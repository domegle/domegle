package net.domegle.android.net

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.domegle.android.core.Wire

/**
 * Message constructors and accessors for the Domegle wire protocol.
 *
 * Frames stay schemaless on purpose: SDP blobs and ICE candidates are passed
 * through opaquely, exactly as WebRTC produced them, so nothing is lost in
 * translation between the phone, the desktop node and the browser front end.
 */
object Msg {

    const val T = "t"

    fun matchRequest(nodeId: String, nickname: String) = buildJsonObject {
        put(T, JsonPrimitive("match_req"))
        put("v", JsonPrimitive(Wire.PROTOCOL_VERSION))
        put("node_id", JsonPrimitive(nodeId))
        put("nick", JsonPrimitive(nickname))
    }

    fun matchOk(nickname: String) = buildJsonObject {
        put(T, JsonPrimitive("match_ok"))
        put("nick", JsonPrimitive(nickname))
    }

    fun matchBusy(reason: String) = buildJsonObject {
        put(T, JsonPrimitive("match_busy"))
        put("reason", JsonPrimitive(reason))
    }

    fun sdp(description: JsonObject) = buildJsonObject {
        put(T, JsonPrimitive("sdp"))
        put("sdp", description)
    }

    fun ice(candidate: JsonObject) = buildJsonObject {
        put(T, JsonPrimitive("ice"))
        put("candidate", candidate)
    }

    fun chat(text: String) = buildJsonObject {
        put(T, JsonPrimitive("chat"))
        put("text", JsonPrimitive(text))
    }

    fun typing(active: Boolean) = buildJsonObject {
        put(T, JsonPrimitive("typing"))
        put("on", JsonPrimitive(active))
    }

    fun bye(reason: String) = buildJsonObject {
        put(T, JsonPrimitive("bye"))
        put("reason", JsonPrimitive(reason))
    }

    fun announce(nodeId: String, ticket: String, peers: List<JsonObject>) = buildJsonObject {
        put(T, JsonPrimitive("announce"))
        put("v", JsonPrimitive(Wire.PROTOCOL_VERSION))
        put("node_id", JsonPrimitive(nodeId))
        put("ticket", JsonPrimitive(ticket))
        put("peers", JsonArray(peers))
    }

    fun roster(nodeId: String, ticket: String, peers: List<JsonObject>) = buildJsonObject {
        put(T, JsonPrimitive("roster"))
        put("v", JsonPrimitive(Wire.PROTOCOL_VERSION))
        put("node_id", JsonPrimitive(nodeId))
        put("ticket", JsonPrimitive(ticket))
        put("peers", JsonArray(peers))
    }

    fun peerEntry(nodeId: String, ticket: String) = buildJsonObject {
        put("node_id", JsonPrimitive(nodeId))
        put("ticket", JsonPrimitive(ticket))
    }
}

// --- reading -----------------------------------------------------------------

val JsonObject.type: String?
    get() = this[Msg.T]?.jsonPrimitive?.contentOrNullSafe

fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNullSafe

fun JsonObject.bool(key: String, default: Boolean = false): Boolean =
    runCatching { this[key]?.jsonPrimitive?.booleanOrNull ?: default }.getOrDefault(default)

fun JsonObject.obj(key: String): JsonObject? = runCatching { this[key]?.jsonObject }.getOrNull()

fun JsonObject.peerList(key: String): List<JsonObject> = runCatching {
    (this[key] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
}.getOrDefault(emptyList())

private val JsonPrimitive.contentOrNullSafe: String?
    get() = runCatching { if (isString || content.isNotEmpty()) content else null }.getOrNull()

@Suppress("unused")
private fun JsonPrimitive.asBoolean(): Boolean = runCatching { boolean }.getOrDefault(false)
