package net.domegle.android.net

import android.util.Log
import computer.iroh.Connection
import computer.iroh.EndpointTicket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import net.domegle.android.core.Config
import net.domegle.android.core.Wire
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

private const val TAG = "Discovery"
private const val ROSTER_SAMPLE = 32
private const val LOBBY_TIMEOUT_MS = 15_000L

data class Peer(
    val nodeId: String,
    var ticket: String,
    var lastSeen: Long = System.currentTimeMillis(),
)

/** Node id a ticket actually belongs to, or null if it does not parse. */
fun ticketOwner(ticket: String): String? = runCatching {
    EndpointTicket.fromString(ticket).endpointAddr().id().toString()
}.getOrNull()

/** Roster of live peers, keyed by node id. */
class PeerDirectory(private val ttlMs: Long, @Volatile var selfId: String = "") {

    private val peers = ConcurrentHashMap<String, Peer>()

    val size: Int
        get() {
            prune()
            return peers.size
        }

    /** Record a peer. Returns true if this is somebody new. */
    fun merge(nodeId: String?, ticket: String?): Boolean {
        if (nodeId.isNullOrEmpty() || ticket.isNullOrEmpty() || nodeId == selfId) return false
        // A ticket that does not belong to the claimed node id is either a bug
        // or an attempt to poison the roster; drop it either way.
        if (ticketOwner(ticket) != nodeId) {
            Log.d(TAG, "rejecting roster entry for ${nodeId.take(8)} (ticket mismatch)")
            return false
        }
        val existing = peers[nodeId]
        if (existing == null) {
            peers[nodeId] = Peer(nodeId, ticket)
            return true
        }
        existing.ticket = ticket
        existing.lastSeen = System.currentTimeMillis()
        return false
    }

    fun mergeAll(entries: List<kotlinx.serialization.json.JsonObject>): Boolean {
        var added = false
        entries.forEach { entry ->
            if (merge(entry.str("node_id"), entry.str("ticket"))) added = true
        }
        return added
    }

    fun prune() {
        val cutoff = System.currentTimeMillis() - ttlMs
        peers.entries.removeAll { it.value.lastSeen < cutoff }
    }

    fun all(): List<Peer> {
        prune()
        return peers.values.toList()
    }

    fun sample(count: Int, exclude: Set<String> = emptySet()): List<Peer> {
        val candidates = all().filter { it.nodeId !in exclude }
        return if (candidates.size <= count) candidates.shuffled() else candidates.shuffled().take(count)
    }
}

/**
 * Decentralized peer discovery.
 *
 * Every node is both client and rendezvous point: it answers lobby connections
 * with a sample of the peers it knows, and periodically dials a few peers (plus
 * one seed) to do the same in reverse. One live seed ticket is enough to join,
 * and the swarm keeps working once that seed goes away.
 */
class DiscoveryService(
    private val backend: IrohBackend,
    private val config: Config,
    private val scope: CoroutineScope,
    private val onChange: () -> Unit,
    private val isUnlisted: () -> Boolean = { false },
) {

    val directory = PeerDirectory(config.peerTtlMs)
    private val jobs = mutableListOf<Job>()

    @Volatile
    private var closed = false

    fun start() {
        directory.selfId = backend.nodeId
        jobs += scope.launch { serveLobby() }
        jobs += scope.launch { announceLoop() }
    }

    fun stop() {
        closed = true
        jobs.forEach { it.cancel() }
        jobs.clear()
    }

    // --- serving -------------------------------------------------------------

    private suspend fun serveLobby() {
        for (connection in backend.lobbyConnections) {
            if (closed) return
            scope.launch { handleLobby(connection) }
        }
    }

    private suspend fun handleLobby(connection: Connection) {
        var frames: Frames? = null
        try {
            withTimeout(LOBBY_TIMEOUT_MS) {
                val f = connection.acceptBi().frames().also { frames = it }
                val message = f.reader.read()
                if (message == null || message.type != "announce") return@withTimeout

                var changed = directory.merge(message.str("node_id"), message.str("ticket"))
                if (directory.mergeAll(message.peerList("peers"))) changed = true

                val exclude = message.str("node_id")?.let { setOf(it) } ?: emptySet()
                f.writer.write(
                    Msg.roster(
                        if (isUnlisted()) "" else backend.nodeId,
                        if (isUnlisted()) "" else backend.ticket,
                        directory.sample(ROSTER_SAMPLE, exclude).map { Msg.peerEntry(it.nodeId, it.ticket) },
                    ),
                )
                f.writer.finish()
                if (changed) onChange()
            }
        } catch (e: Exception) {
            Log.d(TAG, "lobby session dropped: ${e.message}")
        } finally {
            frames?.writer?.finish()
            connection.closeQuietly()
        }
    }

    // --- announcing ----------------------------------------------------------

    private suspend fun announceLoop() {
        // A short random delay stops a swarm of nodes started together from
        // hammering the same seed in lockstep.
        delay(Random.nextLong(200, 1_500))
        while (scope.isActive && !closed) {
            runCatching { announceRound() }
                .onFailure { Log.d(TAG, "announce round failed: ${it.message}") }
            delay((config.announceIntervalMs * (0.8 + Random.nextDouble() * 0.4)).toLong())
        }
    }

    /** Tickets to contact this round: known peers first, seeds as backup. */
    private fun announceTargets(): List<String> {
        val known = directory.sample(config.fanout).map { it.ticket }
        val seeds = config.bootstrap.filter { ticketOwner(it) != backend.nodeId }.shuffled()
        // Always keep one seed in the mix so a partitioned node can rejoin.
        return if (known.isEmpty()) seeds.take(maxOf(config.fanout, 1)) else known + seeds.take(1)
    }

    private suspend fun announceRound() {
        backend.refreshTicket()
        announceTargets().forEach { ticket ->
            scope.launch { announceTo(ticket) }
        }
    }

    private suspend fun announceTo(ticketString: String) {
        var connection: Connection? = null
        var frames: Frames? = null
        try {
            withTimeout(LOBBY_TIMEOUT_MS) {
                val c = backend.connect(ticketString, Wire.LOBBY_ALPN).also { connection = it }
                val f = c.openBi().frames().also { frames = it }
                f.writer.write(
                    Msg.announce(
                        if (isUnlisted()) "" else backend.nodeId,
                        if (isUnlisted()) "" else backend.ticket,
                        directory.sample(ROSTER_SAMPLE).map { Msg.peerEntry(it.nodeId, it.ticket) },
                    ),
                )
                f.writer.finish()

                val reply = f.reader.read()
                if (reply == null || reply.type != "roster") return@withTimeout
                var changed = directory.merge(reply.str("node_id"), reply.str("ticket"))
                if (directory.mergeAll(reply.peerList("peers"))) changed = true
                if (changed) onChange()
            }
        } catch (e: Exception) {
            Log.d(TAG, "announce to ${ticketString.take(16)}... failed: ${e.message}")
        } finally {
            frames?.writer?.finish()
            connection?.closeQuietly()
        }
    }
}
