package net.domegle.android.net

import android.util.Log
import computer.iroh.Connection
import computer.iroh.Endpoint
import computer.iroh.EndpointOptions
import computer.iroh.EndpointTicket
import computer.iroh.Incoming
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import net.domegle.android.core.Config
import net.domegle.android.core.Wire

private const val TAG = "IrohBackend"
private const val HANDSHAKE_TIMEOUT_MS = 20_000L

/**
 * The iroh endpoint and its accept loop.
 *
 * Inbound connections are routed by ALPN into one channel per protocol, so the
 * matchmaker and the discovery service each consume only their own traffic and
 * neither can stall the other.
 */
class IrohBackend(
    private val config: Config,
    private val scope: CoroutineScope,
) {

    lateinit var endpoint: Endpoint
        private set

    @Volatile
    var nodeId: String = ""
        private set

    @Volatile
    var ticket: String = ""
        private set

    val signalConnections = Channel<Connection>(Channel.BUFFERED)
    val lobbyConnections = Channel<Connection>(Channel.BUFFERED)

    private val jobs = mutableListOf<Job>()

    @Volatile
    private var closed = false

    suspend fun start() {
        val options = EndpointOptions(
            preset = null,
            bindAddr = null,
            secretKey = config.loadOrCreateSecret(),
            alpns = listOf(Wire.SIGNAL_ALPN, Wire.LOBBY_ALPN),
            relayMode = null,
            protocols = null,
        )
        endpoint = Endpoint.bind(options)
        publishIdentity()
        jobs += scope.launch { acceptLoop() }
        jobs += scope.launch { onlineWatch() }
        Log.i(TAG, "endpoint bound as ${nodeId.take(8)}")
    }

    private fun publishIdentity() {
        val addr = endpoint.addr()
        nodeId = addr.id().toString()
        ticket = EndpointTicket.fromAddr(addr).toString()
    }

    /**
     * Our ticket grows as relay and direct addresses are discovered, so it is
     * re-read before every announce rather than cached at startup.
     */
    fun refreshTicket(): String {
        runCatching { publishIdentity() }
            .onFailure { Log.d(TAG, "ticket refresh failed: ${it.message}") }
        return ticket
    }

    private suspend fun onlineWatch() {
        // Resolves once a home relay is usable; the ticket is far more useful
        // to other peers once it carries that relay URL.
        runCatching { endpoint.online() }
        refreshTicket()
        // Logged so it can be copied out with `adb logcat` when seeding
        // another node by hand.
        Log.i(TAG, "ticket: $ticket")
    }

    suspend fun connect(ticketString: String, alpn: ByteArray): Connection {
        val addr = EndpointTicket.fromString(ticketString).endpointAddr()
        return endpoint.connect(addr, alpn)
    }

    private suspend fun acceptLoop() {
        while (scope.isActive && !closed) {
            val incoming: Incoming? = try {
                endpoint.acceptNext()
            } catch (e: Exception) {
                if (closed) return
                Log.w(TAG, "acceptNext failed: ${e.message}")
                delay(500)
                continue
            }
            if (incoming == null) return
            // Finish the handshake off the accept loop: one stalled peer must
            // never block everybody else's connections.
            scope.launch { finishAccept(incoming) }
        }
    }

    private suspend fun finishAccept(incoming: Incoming) {
        val connection = try {
            withTimeout(HANDSHAKE_TIMEOUT_MS) { incoming.accept().connect() }
        } catch (e: Exception) {
            Log.d(TAG, "inbound handshake failed: ${e.message}")
            return
        }
        when (connection.alpn()?.toList()) {
            Wire.SIGNAL_ALPN.toList() -> signalConnections.send(connection)
            Wire.LOBBY_ALPN.toList() -> lobbyConnections.send(connection)
            else -> {
                Log.d(TAG, "refusing unknown alpn")
                connection.closeQuietly(1, "unsupported alpn")
            }
        }
    }

    fun shutdown() {
        closed = true
        jobs.forEach { it.cancel() }
        jobs.clear()
        signalConnections.close()
        lobbyConnections.close()
        if (::endpoint.isInitialized) {
            scope.launch { runCatching { endpoint.shutdown() } }
        }
    }
}
