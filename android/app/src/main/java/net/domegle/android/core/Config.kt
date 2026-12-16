package net.domegle.android.core

import android.content.Context
import android.content.SharedPreferences
import java.security.SecureRandom

/** Wire identifiers and tuning, mirroring the desktop node so both interop. */
object Wire {
    const val PROTOCOL_VERSION = 1

    /** WebRTC handshake, typing state and fallback chat. */
    val SIGNAL_ALPN: ByteArray = "/domegle/signal/1".toByteArray()

    /** Peer-exchange rendezvous. */
    val LOBBY_ALPN: ByteArray = "/domegle/lobby/1".toByteArray()

    /**
     * Seed nodes. Any running Domegle node - desktop or phone - is a valid
     * seed: it answers [LOBBY_ALPN] and hands back the peers it knows, so the
     * roster spreads from a single live ticket.
     */
    val DEFAULT_BOOTSTRAP = listOf(
        "endpointabl7ipoeu3rvolszmxlo4rcylex6u2wdom3xhn2ery7uahznsoa2ubaaenuhi5dqom5c6l3fovrtcljrfzzgk3dbpexg4mbonfzg62bonruw42zof4aqacqkbill57icaeadgrgn4g7p2aqbaeqacqoqbaabnyiaaaaaaaaaaop7j7yc",
    )

    val DEFAULT_ICE_SERVERS = listOf(
        "stun:stun.l.google.com:19302",
        "stun:stun1.l.google.com:19302",
    )
}

/**
 * Persistent settings and the node's stable identity key.
 *
 * The secret key is what keeps our node id (and therefore our ticket) the same
 * across restarts; without it every launch would look like a brand new peer.
 */
class Config(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("domegle", Context.MODE_PRIVATE)

    var nickname: String
        get() = prefs.getString(KEY_NICK, null)?.takeIf { it.isNotBlank() } ?: "stranger"
        set(value) {
            prefs.edit().putString(KEY_NICK, value.trim().take(32).ifBlank { "stranger" }).apply()
        }

    var bootnodeEnabled: Boolean
        get() = prefs.getBoolean(KEY_BOOTNODE_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_BOOTNODE_ENABLED, value).apply()
        }

    /** Extra seeds the user pasted in, always merged with the built-ins. */
    var bootstrap: List<String>
        get() {
            val extra = prefs.getStringSet(KEY_SEEDS, emptySet()).orEmpty()
            return (Wire.DEFAULT_BOOTSTRAP + extra).distinct()
        }
        private set(value) {
            prefs.edit().putStringSet(KEY_SEEDS, value.toSet()).apply()
        }

    fun addBootstrap(ticket: String): Boolean {
        val cleaned = ticket.trim()
        if (cleaned.isEmpty() || cleaned in bootstrap) return false
        val extra = prefs.getStringSet(KEY_SEEDS, emptySet()).orEmpty().toMutableSet()
        extra += cleaned
        prefs.edit().putStringSet(KEY_SEEDS, extra).apply()
        return true
    }

    var iceServers: List<String>
        get() = prefs.getString(KEY_ICE, null)
            ?.split('\n')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.takeIf { it.isNotEmpty() }
            ?: Wire.DEFAULT_ICE_SERVERS
        set(value) {
            prefs.edit().putString(KEY_ICE, value.joinToString("\n")).apply()
        }

    /** 32-byte ed25519 seed, created once and reused forever after. */
    fun loadOrCreateSecret(): ByteArray {
        prefs.getString(KEY_SECRET, null)?.let { hex ->
            val bytes = hex.hexToBytesOrNull()
            if (bytes != null && bytes.size == 32) return bytes
        }
        val fresh = ByteArray(32).also { SecureRandom().nextBytes(it) }
        prefs.edit().putString(KEY_SECRET, fresh.toHex()).apply()
        return fresh
    }

    // Matchmaking / discovery tuning. Same defaults as the desktop node.
    val announceIntervalMs = 8_000L
    val peerTtlMs = 150_000L
    val fanout = 3
    val matchTimeoutMs = 12_000L
    val rematchCooldownMs = 90_000L
    val dialRetryCooldownMs = 20_000L
    val searchIntervalMs = 1_000L

    private companion object {
        const val KEY_NICK = "nickname"
        const val KEY_SEEDS = "bootstrap"
        const val KEY_ICE = "ice_servers"
        const val KEY_SECRET = "secret_key"
        const val KEY_BOOTNODE_ENABLED = "bootnode_enabled"
    }
}

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

private fun String.hexToBytesOrNull(): ByteArray? {
    if (length % 2 != 0) return null
    return runCatching {
        ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }.getOrNull()
}
