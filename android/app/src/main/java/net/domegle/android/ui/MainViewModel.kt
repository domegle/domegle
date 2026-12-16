package net.domegle.android.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import net.domegle.android.core.CoreEvent
import net.domegle.android.core.MAX_CHAT_CHARS
import net.domegle.android.core.NodeState
import net.domegle.android.core.Status
import net.domegle.android.BootnodeService
import net.domegle.android.DomegleApplication
import net.domegle.android.net.DomegleJson
import net.domegle.android.rtc.RtcEvent
import net.domegle.android.rtc.WebRtcEngine
import net.domegle.android.updates.GithubReleaseRepository
import net.domegle.android.updates.ReleaseFeedState
import org.webrtc.PeerConnection
import org.webrtc.VideoTrack

enum class Sender { ME, THEM, SYSTEM }

data class ChatMessage(
    val sender: Sender,
    val text: String,
    val viaIroh: Boolean = false,
    val id: Long = nextId(),
) {
    companion object {
        private var counter = 0L
        private fun nextId(): Long = ++counter
    }
}

data class UiState(
    val node: NodeState = NodeState(),
    val messages: List<ChatMessage> = emptyList(),
    val peerTyping: Boolean = false,
    val dataChannelOpen: Boolean = false,
    val rtcState: PeerConnection.PeerConnectionState? = null,
    val micEnabled: Boolean = true,
    val cameraEnabled: Boolean = true,
    val mediaReady: Boolean = false,
    val bootnodeEnabled: Boolean = false,
    val releaseFeed: ReleaseFeedState = ReleaseFeedState(),
) {
    val canChat: Boolean get() = node.status == Status.MATCHED
}

/**
 * Glue between the iroh node and the WebRTC stack.
 *
 * Nothing here decides *who* to talk to or *how* the media flows - it forwards
 * the signalling both ways and keeps one screenful of state for Compose.
 */
class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val runtime = (application as DomegleApplication).nodeRuntime
    private val config = runtime.config
    private val core = runtime.core
    private val releaseRepository = GithubReleaseRepository(application)

    private val _state = MutableStateFlow(UiState(bootnodeEnabled = runtime.bootnodeEnabled.value))
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val _remoteTrack = MutableStateFlow<VideoTrack?>(null)
    val remoteTrack: StateFlow<VideoTrack?> = _remoteTrack.asStateFlow()

    val rtc = WebRtcEngine(application, viewModelScope, ::onRtcEvent)
    val localVideoTrack: VideoTrack? get() = rtc.localVideoTrack

    private val _releaseFeed = MutableStateFlow(
        ReleaseFeedState(lastViewedTag = releaseRepository.lastViewedTag()),
    )

    private var started = false

    init {
        viewModelScope.launch {
            core.state.collect { node -> _state.update { it.copy(node = node) } }
        }
        viewModelScope.launch {
            core.events.collect(::onCoreEvent)
        }
        viewModelScope.launch {
            runtime.bootnodeEnabled.collect { enabled ->
                _state.update { it.copy(bootnodeEnabled = enabled) }
            }
        }
        viewModelScope.launch {
            _releaseFeed.collect { feed -> _state.update { it.copy(releaseFeed = feed) } }
        }
        checkForUpdates()
    }

    /** Bring the node online. Safe to call more than once. */
    fun startNode() {
        if (started) return
        started = true
        runtime.startNode()
    }

    fun onMediaPermissionsResult(granted: Boolean) {
        if (granted) {
            rtc.startLocalMedia()
            _state.update { it.copy(mediaReady = true) }
        } else {
            system("Camera and microphone denied - text chat only.")
            _state.update { it.copy(mediaReady = false) }
        }
    }

    // --- user actions --------------------------------------------------------

    fun start() {
        core.startSearching()
        _state.update { it.copy(messages = emptyList()) }
    }

    fun next() {
        rtc.closeSession()
        _remoteTrack.value = null
        core.next()
    }

    fun stop() {
        rtc.closeSession()
        _remoteTrack.value = null
        core.stop()
    }

    fun sendChat(text: String) {
        val payload = text.trim().take(MAX_CHAT_CHARS)
        if (payload.isEmpty() || !state.value.canChat) return
        val json = DomegleJson.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("t", JsonPrimitive("chat"))
                put("text", JsonPrimitive(payload))
            },
        )
        // Prefer the data channel; the iroh stream is already NAT-traversed, so
        // it keeps text working even when WebRTC never connects.
        val sentOverRtc = rtc.sendOverDataChannel(json)
        if (!sentOverRtc) core.sendChatOverIroh(payload)
        addMessage(ChatMessage(Sender.ME, payload, viaIroh = !sentOverRtc))
    }

    fun sendTyping(on: Boolean) {
        if (!state.value.canChat) return
        val json = DomegleJson.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("t", JsonPrimitive("typing"))
                put("on", JsonPrimitive(on))
            },
        )
        if (!rtc.sendOverDataChannel(json)) core.sendTypingOverIroh(on)
    }

    fun toggleMic() {
        val enabled = !state.value.micEnabled
        rtc.micEnabled = enabled
        _state.update { it.copy(micEnabled = enabled) }
    }

    fun toggleCamera() {
        val enabled = !state.value.cameraEnabled
        rtc.cameraEnabled = enabled
        _state.update { it.copy(cameraEnabled = enabled) }
    }

    fun switchCamera() = rtc.switchCamera()

    fun pauseLocalVideoCapture() = rtc.pauseLocalVideoCapture()

    fun resumeLocalVideoCapture() = rtc.resumeLocalVideoCapture()

    fun setNickname(name: String) = core.setNickname(name)

    fun setBootnodeEnabled(enabled: Boolean) {
        runtime.setBootnodeEnabled(enabled)
        if (enabled) {
            runCatching { BootnodeService.start(getApplication()) }
                .onFailure {
                    runtime.setBootnodeEnabled(false)
                    system("Could not keep the node running: ${it.message}")
                }
        } else {
            BootnodeService.stop(getApplication())
        }
    }

    fun setUiActive(active: Boolean) = runtime.setUiActive(active)

    fun checkForUpdates() {
        if (_releaseFeed.value.loading) return
        _releaseFeed.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            runCatching { releaseRepository.fetchAndroidReleases() }
                .onSuccess { releases ->
                    _releaseFeed.update {
                        it.copy(
                            releases = releases,
                            loading = false,
                            error = null,
                            lastViewedTag = releaseRepository.lastViewedTag(),
                        )
                    }
                }
                .onFailure { error ->
                    _releaseFeed.update {
                        it.copy(loading = false, error = error.message ?: "Could not check GitHub releases")
                    }
                }
        }
    }

    fun markReleaseUpdatesViewed() {
        val latestTag = _releaseFeed.value.releases.firstOrNull()?.tag ?: return
        releaseRepository.markViewed(latestTag)
        _releaseFeed.update { it.copy(lastViewedTag = latestTag) }
    }

    fun addBootstrap(ticket: String) = core.addBootstrap(ticket)

    val ticket: String get() = state.value.node.ticket

    // --- events --------------------------------------------------------------

    private fun onCoreEvent(event: CoreEvent) {
        when (event) {
            is CoreEvent.Matched -> {
                _state.update { it.copy(messages = emptyList(), peerTyping = false) }
                system("You are now chatting with a stranger (${event.peerId.take(8)}).")
                rtc.startSession(event.initiator, config.iceServers)
            }

            is CoreEvent.Signal -> rtc.onRemoteSignal(event.kind, event.payload)

            is CoreEvent.Chat -> addMessage(ChatMessage(Sender.THEM, event.text, viaIroh = true))

            is CoreEvent.Typing -> _state.update { it.copy(peerTyping = event.on) }

            is CoreEvent.Ended -> {
                rtc.closeSession()
                _remoteTrack.value = null
                _state.update { it.copy(peerTyping = false, rtcState = null) }
                system("Stranger disconnected (${event.reason}).")
            }

            is CoreEvent.Notice -> system(event.text)
        }
    }

    private fun onRtcEvent(event: RtcEvent) {
        when (event) {
            is RtcEvent.Signal -> core.sendSignal(event.kind, event.payload)
            is RtcEvent.RemoteTrack -> _remoteTrack.value = event.track
            is RtcEvent.Chat -> addMessage(ChatMessage(Sender.THEM, event.text))
            is RtcEvent.Typing -> _state.update { it.copy(peerTyping = event.on) }
            is RtcEvent.DataChannelOpen -> _state.update { it.copy(dataChannelOpen = event.open) }
            is RtcEvent.ConnectionState -> {
                _state.update { it.copy(rtcState = event.state) }
                if (event.state == PeerConnection.PeerConnectionState.FAILED) {
                    system("Media connection failed - text still runs over iroh.")
                }
            }

            is RtcEvent.Failure -> system(event.message)
        }
    }

    private fun addMessage(message: ChatMessage) {
        _state.update { it.copy(messages = (it.messages + message).takeLast(500)) }
    }

    private fun system(text: String) = addMessage(ChatMessage(Sender.SYSTEM, text))

    override fun onCleared() {
        rtc.dispose()
        super.onCleared()
    }
}
