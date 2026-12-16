package net.domegle.android.core

import android.util.Log
import computer.iroh.Connection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import net.domegle.android.net.DiscoveryService
import net.domegle.android.net.Frames
import net.domegle.android.net.IrohBackend
import net.domegle.android.net.Msg
import net.domegle.android.net.bool
import net.domegle.android.net.closeQuietly
import net.domegle.android.net.frames
import net.domegle.android.net.obj
import net.domegle.android.net.str
import net.domegle.android.net.ticketOwner
import net.domegle.android.net.type
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

private const val TAG = "DomegleCore"
private const val MATCH_HANDSHAKE_TIMEOUT_MS = 20_000L
const val MAX_CHAT_CHARS = 4000

/** Refusals that mean "not right now" rather than "this peer is unreachable". */
private val SOFT_REFUSALS = setOf("in-chat", "not-searching", "dialing", "raced")

enum class Status { OFFLINE, IDLE, SEARCHING, MATCHED }

data class NodeState(
    val status: Status = Status.OFFLINE,
    val nodeId: String = "",
    val ticket: String = "",
    val peers: Int = 0,
    val nickname: String = "stranger",
    val peerId: String? = null,
    val peerNick: String? = null,
    val initiator: Boolean = false,
) {
    val shortId: String get() = nodeId.take(8)
}

sealed interface CoreEvent {
    data class Matched(val peerId: String, val peerNick: String, val initiator: Boolean) : CoreEvent
    /** SDP or ICE that arrived from the stranger and belongs to the local WebRTC stack. */
    data class Signal(val kind: String, val payload: JsonObject) : CoreEvent
    data class Chat(val text: String, val viaIroh: Boolean) : CoreEvent
    data class Typing(val on: Boolean) : CoreEvent
    data class Ended(val reason: String) : CoreEvent
    data class Notice(val text: String) : CoreEvent
}

/**
 * Matchmaking and the paired conversation.
 *
 * Discovery keeps a directory of live peers; the search loop dials a random one
 * and asks to be paired. Once paired, a single iroh bi-stream carries the WebRTC
 * handshake, typing state, and text chat whenever the data channel is not up.
 */
class DomegleCore(
    val config: Config,
    private val scope: CoroutineScope,
) {

    private val backend = IrohBackend(config, scope)
    private var discovery: DiscoveryService? = null

    private val _state = MutableStateFlow(NodeState(nickname = config.nickname))
    val state: StateFlow<NodeState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<CoreEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<CoreEvent> = _events.asSharedFlow()

    private var session: Session? = null

    /** The user pressed Start and has not pressed Stop. */
    @Volatile
    private var wantChat = false

    @Volatile
    private var bootnodeMode = false

    val isBootnodeMode: Boolean get() = bootnodeMode

    @Volatile
    private var pendingDial: String? = null

    private val pairLock = Mutex()

    // Two different kinds of "skip this peer": one stops us re-dialing somebody
    // who just turned us down, the other stops us landing in the same
    // conversation twice in a row. Only the second refuses an incoming request.
    private val dialCooldown = ConcurrentHashMap<String, Long>()
    private val recentPartners = ConcurrentHashMap<String, Long>()

    private val jobs = mutableListOf<Job>()

    // --- lifecycle -----------------------------------------------------------

    suspend fun start() {
        backend.start()
        val service = DiscoveryService(
            backend = backend,
            config = config,
            scope = scope,
            onChange = { publishState() },
            isUnlisted = { bootnodeMode },
        )
        discovery = service
        service.start()
        jobs += scope.launch { acceptSignals() }
        jobs += scope.launch { searchLoop() }
        publishState()
        notice("node ${backend.nodeId.take(8)} online (${config.bootstrap.size} seed(s))")
    }

    fun shutdown() {
        wantChat = false
        scope.launch { endSession("shutdown") }
        jobs.forEach { it.cancel() }
        jobs.clear()
        discovery?.stop()
        backend.shutdown()
    }

    // --- state ---------------------------------------------------------------

    val nodeId: String get() = backend.nodeId
    val ticket: String get() = backend.ticket

    private fun publishState() {
        val current = session
        _state.value = NodeState(
            status = when {
                backend.nodeId.isEmpty() -> Status.OFFLINE
                current != null -> Status.MATCHED
                wantChat -> Status.SEARCHING
                else -> Status.IDLE
            },
            nodeId = backend.nodeId,
            ticket = backend.ticket,
            peers = discovery?.directory?.size ?: 0,
            nickname = config.nickname,
            peerId = current?.peerId,
            peerNick = current?.peerNick,
            initiator = current?.initiator ?: false,
        )
    }

    private fun notice(text: String) {
        Log.i(TAG, text)
        _events.tryEmit(CoreEvent.Notice(text))
    }

    // --- commands ------------------------------------------------------------

    fun startSearching() {
        wantChat = true
        publishState()
        notice("looking for a stranger...")
    }

    fun next() {
        wantChat = true
        scope.launch {
            endSession("next")
            publishState()
        }
    }

    fun stop() {
        wantChat = false
        scope.launch {
            endSession("stopped")
            publishState()
        }
    }

    /** Keep rendezvous alive without listing this node as an available chat partner. */
    fun setBootnodeMode(enabled: Boolean) {
        if (bootnodeMode == enabled) return
        bootnodeMode = enabled
        if (enabled) {
            wantChat = false
            scope.launch { endSession("background-bootnode") }
        }
        publishState()
    }

    fun setNickname(name: String) {
        config.nickname = name
        publishState()
    }

    fun addBootstrap(ticketString: String) {
        val owner = ticketOwner(ticketString.trim())
        when {
            owner == null -> notice("that ticket does not parse")
            owner == backend.nodeId -> notice("that ticket is your own node")
            else -> {
                config.addBootstrap(ticketString.trim())
                discovery?.directory?.merge(owner, ticketString.trim())
                notice("added seed ${owner.take(8)}")
                publishState()
            }
        }
    }

    /** Text chat over the iroh stream - the fallback when WebRTC has no data channel. */
    fun sendChatOverIroh(text: String) {
        val payload = text.take(MAX_CHAT_CHARS)
        if (payload.isBlank()) return
        scope.launch { session?.send(Msg.chat(payload)) }
    }

    fun sendTypingOverIroh(on: Boolean) {
        scope.launch { session?.send(Msg.typing(on)) }
    }

    /** Hand a locally produced SDP or ICE candidate to the stranger. */
    fun sendSignal(kind: String, payload: JsonObject) {
        scope.launch {
            when (kind) {
                "sdp" -> session?.send(Msg.sdp(payload))
                "ice" -> session?.send(Msg.ice(payload))
            }
        }
    }

    // --- inbound -------------------------------------------------------------

    private suspend fun acceptSignals() {
        for (connection in backend.signalConnections) {
            scope.launch { handleSignalConnection(connection) }
        }
    }

    private suspend fun handleSignalConnection(connection: Connection) {
        // Authenticated by QUIC, unlike the node id the peer claims in the frame.
        val peerId = runCatching { connection.remoteId().toString() }.getOrNull().orEmpty()
        var frames: Frames? = null
        try {
            val f = withTimeout(MATCH_HANDSHAKE_TIMEOUT_MS) {
                connection.acceptBi().frames()
            }.also { frames = it }

            val request = withTimeout(MATCH_HANDSHAKE_TIMEOUT_MS) { f.reader.read() }
            if (request == null || request.type != "match_req") {
                f.writer.write(Msg.matchBusy("bad-request"))
                f.writer.finish()
                connection.closeQuietly()
                return
            }

            pairLock.withLock {
                val refusal = refuseReason(peerId)
                if (refusal != null) {
                    f.writer.write(Msg.matchBusy(refusal))
                    f.writer.finish()
                    connection.closeQuietly()
                    return
                }
                f.writer.write(Msg.matchOk(config.nickname))
                installSession(
                    Session(
                        core = this,
                        connection = connection,
                        frames = f,
                        peerId = peerId,
                        peerNick = request.str("nick").orEmpty(),
                        initiator = false,
                    ),
                )
            }
        } catch (e: Exception) {
            Log.d(TAG, "inbound match from ${peerId.take(8)} failed: ${e.message}")
            frames?.writer?.finish()
            connection.closeQuietly()
        }
    }

    /** Why we cannot take this incoming match right now; null means accept. */
    private fun refuseReason(peerId: String): String? {
        val now = System.currentTimeMillis()
        return when {
            bootnodeMode -> "bootstrap-node"
            session != null -> "in-chat"
            !wantChat -> "not-searching"
            (recentPartners[peerId] ?: 0L) > now -> "just-chatted"
            // Simultaneous dials: the node with the smaller id keeps the dialer
            // role, so exactly one of the two attempts survives.
            pendingDial != null && peerId > backend.nodeId -> "dialing"
            else -> null
        }
    }

    // --- outbound ------------------------------------------------------------

    private suspend fun searchLoop() {
        while (scope.isActive) {
            delay((config.searchIntervalMs * (0.6 + Random.nextDouble() * 0.8)).toLong())
            if (!wantChat || session != null || pendingDial != null) continue
            val peer = pickCandidate() ?: continue
            tryMatch(peer.nodeId, peer.ticket)
        }
    }

    private fun pickCandidate() = discovery?.directory?.all()
        ?.filter { peer ->
            val now = System.currentTimeMillis()
            peer.nodeId != backend.nodeId &&
                (dialCooldown[peer.nodeId] ?: 0L) <= now &&
                (recentPartners[peer.nodeId] ?: 0L) <= now
        }
        ?.randomOrNull()

    private suspend fun tryMatch(peerId: String, peerTicket: String) {
        pairLock.withLock {
            if (!wantChat || session != null || pendingDial != null) return
            pendingDial = peerId
        }
        var connection: Connection? = null
        var frames: Frames? = null
        try {
            withTimeout(config.matchTimeoutMs) {
                val c = backend.connect(peerTicket, Wire.SIGNAL_ALPN).also { connection = it }
                val f = c.openBi().frames().also { frames = it }
                f.writer.write(Msg.matchRequest(backend.nodeId, config.nickname))

                val reply = f.reader.read()
                if (reply == null || reply.type != "match_ok") {
                    val reason = reply?.str("reason") ?: "no-reply"
                    cool(peerId, refusalBackoff(reason))
                    Log.d(TAG, "peer ${peerId.take(8)} declined: $reason")
                    f.writer.finish()
                    c.closeQuietly()
                    return@withTimeout
                }

                pairLock.withLock {
                    if (session != null || !wantChat) {
                        // An inbound match landed while we were dialing.
                        f.writer.write(Msg.bye("raced"))
                        f.writer.finish()
                        c.closeQuietly()
                        return@withLock
                    }
                    installSession(
                        Session(
                            core = this@DomegleCore,
                            connection = c,
                            frames = f,
                            peerId = peerId,
                            peerNick = reply.str("nick").orEmpty(),
                            initiator = true,
                        ),
                    )
                    connection = null   // ownership handed to the session
                    frames = null
                }
            }
        } catch (e: Exception) {
            cool(peerId, refusalBackoff("error"))
            Log.d(TAG, "dial to ${peerId.take(8)} failed: ${e.message}")
            frames?.writer?.finish()
            connection?.closeQuietly()
        } finally {
            pendingDial = null
        }
    }

    /**
     * How long to skip a peer that just turned us down.
     *
     * A refusal that only reflects a moment in time deserves a short,
     * *randomised* pause. Without the randomness two nodes retry in lockstep and
     * refuse each other forever; without the shortness one mistimed attempt
     * costs both of them the full dial cooldown.
     */
    private fun refusalBackoff(reason: String): Long =
        if (reason in SOFT_REFUSALS) {
            Random.nextLong(2_000, 6_000)
        } else {
            (config.dialRetryCooldownMs * (0.7 + Random.nextDouble() * 0.6)).toLong()
        }

    private fun cool(peerId: String, millis: Long) {
        dialCooldown[peerId] = System.currentTimeMillis() + millis
        trim(dialCooldown)
    }

    private fun rememberPartner(peerId: String) {
        recentPartners[peerId] = System.currentTimeMillis() + config.rematchCooldownMs
        trim(recentPartners)
    }

    private fun trim(table: ConcurrentHashMap<String, Long>) {
        if (table.size <= 512) return
        val now = System.currentTimeMillis()
        table.entries.removeAll { it.value <= now }
    }

    // --- sessions ------------------------------------------------------------

    private fun installSession(newSession: Session) {
        session = newSession
        rememberPartner(newSession.peerId)
        newSession.start()
        notice(
            "paired with ${newSession.peerId.take(8)} " +
                if (newSession.initiator) "(offering)" else "(answering)",
        )
        _events.tryEmit(
            CoreEvent.Matched(newSession.peerId, newSession.peerNick, newSession.initiator),
        )
        publishState()
    }

    internal fun onSessionClosed(closedSession: Session, reason: String) {
        if (session !== closedSession) return
        session = null
        // Push the window out from the end of the chat, not the start.
        rememberPartner(closedSession.peerId)
        _events.tryEmit(CoreEvent.Ended(reason))
        publishState()
    }

    internal fun emit(event: CoreEvent) {
        _events.tryEmit(event)
    }

    private suspend fun endSession(reason: String) {
        session?.close(reason)
    }

    internal fun launch(block: suspend CoroutineScope.() -> Unit): Job = scope.launch(block = block)
}

/** One paired conversation over a single iroh bi-stream. */
class Session(
    private val core: DomegleCore,
    private val connection: Connection,
    private val frames: Frames,
    val peerId: String,
    peerNick: String,
    val initiator: Boolean,
) {

    val peerNick: String = peerNick.ifBlank { "stranger" }

    @Volatile
    private var closed = false
    private var job: Job? = null

    fun start() {
        job = core.launch {
            try {
                while (!closed) {
                    val message = frames.reader.read()
                    if (message == null) {
                        close("peer-disconnected")
                        return@launch
                    }
                    dispatch(message)
                }
            } catch (e: Exception) {
                Log.d(TAG, "session ${peerId.take(8)} ended: ${e.message}")
                close("stream-error")
            }
        }
    }

    suspend fun send(message: JsonObject) {
        if (closed) return
        runCatching { frames.writer.write(message) }
            .onFailure {
                Log.d(TAG, "session send failed: ${it.message}")
                close("send-failed")
            }
    }

    private suspend fun dispatch(message: JsonObject) {
        when (message.type) {
            "sdp" -> message.obj("sdp")?.let { core.emit(CoreEvent.Signal("sdp", it)) }
            "ice" -> message.obj("candidate")?.let { core.emit(CoreEvent.Signal("ice", it)) }
            "chat" -> message.str("text")?.take(MAX_CHAT_CHARS)?.takeIf { it.isNotBlank() }
                ?.let { core.emit(CoreEvent.Chat(it, viaIroh = true)) }
            "typing" -> core.emit(CoreEvent.Typing(message.bool("on")))
            "bye" -> close(message.str("reason") ?: "peer-left", notifyPeer = false)
            else -> Log.d(TAG, "ignoring unknown frame ${message.type}")
        }
    }

    suspend fun close(reason: String, notifyPeer: Boolean = true) {
        if (closed) return
        closed = true
        if (notifyPeer) {
            runCatching { withTimeout(3_000) { frames.writer.write(Msg.bye(reason)) } }
        }
        frames.writer.finish()
        connection.closeQuietly()
        job?.cancel()
        core.onSessionClosed(this, reason)
    }
}
