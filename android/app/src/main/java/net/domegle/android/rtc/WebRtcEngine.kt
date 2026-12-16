package net.domegle.android.rtc

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import net.domegle.android.net.bool
import net.domegle.android.net.str
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

private const val TAG = "WebRtcEngine"
private const val STREAM_ID = "domegle"
private const val VIDEO_TRACK_ID = "domegle-video"
private const val AUDIO_TRACK_ID = "domegle-audio"

/** What the WebRTC layer tells the rest of the app. */
sealed interface RtcEvent {
    /** Locally produced SDP or ICE that must be relayed over iroh. */
    data class Signal(val kind: String, val payload: JsonObject) : RtcEvent
    data class RemoteTrack(val track: VideoTrack) : RtcEvent
    data class Chat(val text: String) : RtcEvent
    data class Typing(val on: Boolean) : RtcEvent
    data class ConnectionState(val state: PeerConnection.PeerConnectionState) : RtcEvent
    data class DataChannelOpen(val open: Boolean) : RtcEvent
    data class Failure(val message: String) : RtcEvent
}

/**
 * One WebRTC peer connection per paired conversation.
 *
 * Signalling is not this class's business: it emits the SDP and ICE it produces
 * and is fed whatever arrives from the stranger. The transport underneath is
 * iroh, so there is no signalling server anywhere in the path.
 */
class WebRtcEngine(
    context: Context,
    private val scope: CoroutineScope,
    private val onEvent: (RtcEvent) -> Unit,
) {

    private val appContext = context.applicationContext
    private val callAudioRouter = CallAudioRouter(appContext)
    val eglBase: EglBase = EglBase.create()

    private val factory: PeerConnectionFactory
    private var peerConnection: PeerConnection? = null
    private var dataChannel: DataChannel? = null

    private var videoCapturer: CameraVideoCapturer? = null
    private var captureStarted = false
    private var videoSource: VideoSource? = null
    private var surfaceHelper: SurfaceTextureHelper? = null
    var localVideoTrack: VideoTrack? = null
        private set
    private var localAudioTrack: AudioTrack? = null

    private val pendingCandidates = mutableListOf<IceCandidate>()
    private var haveRemoteDescription = false
    private var isInitiator = false

    var micEnabled: Boolean = true
        set(value) {
            field = value
            localAudioTrack?.setEnabled(value)
        }

    var cameraEnabled: Boolean = true
        set(value) {
            field = value
            localVideoTrack?.setEnabled(value)
        }

    init {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(appContext)
                .createInitializationOptions(),
        )
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext))
            .createPeerConnectionFactory()
    }

    val dataChannelOpen: Boolean
        get() = dataChannel?.state() == DataChannel.State.OPEN

    /**
     * WebRTC calls back on its own signalling/network threads; hop to the app
     * scope so observers only ever see events on one thread.
     */
    private fun emit(event: RtcEvent) {
        scope.launch { onEvent(event) }
    }

    // --- local media ---------------------------------------------------------

    /**
     * Start the camera and microphone. Safe to call when the user denied one or
     * both: the chat simply continues without that track.
     */
    fun startLocalMedia(preferFrontCamera: Boolean = true) {
        if (localVideoTrack != null || localAudioTrack != null) return
        runCatching {
            localAudioTrack = factory.createAudioTrack(
                AUDIO_TRACK_ID,
                factory.createAudioSource(MediaConstraints()),
            ).apply { setEnabled(micEnabled) }
        }.onFailure { Log.w(TAG, "no microphone: ${it.message}") }

        runCatching {
            val capturer = createCameraCapturer(preferFrontCamera)
                ?: error("no camera available")
            val source = factory.createVideoSource(capturer.isScreencast)
            val helper = SurfaceTextureHelper.create("CaptureThread", eglBase.eglBaseContext)
            capturer.initialize(helper, appContext, source.capturerObserver)
            capturer.startCapture(1280, 720, 30)
            captureStarted = true

            videoCapturer = capturer
            videoSource = source
            surfaceHelper = helper
            localVideoTrack = factory.createVideoTrack(VIDEO_TRACK_ID, source)
                .apply { setEnabled(cameraEnabled) }
        }.onFailure {
            Log.w(TAG, "no camera: ${it.message}")
            emit(RtcEvent.Failure("Camera unavailable - continuing without video."))
        }
    }

    private fun createCameraCapturer(preferFront: Boolean): CameraVideoCapturer? {
        val enumerator = Camera2Enumerator(appContext)
        val names = enumerator.deviceNames
        val ordered = names.sortedByDescending { enumerator.isFrontFacing(it) == preferFront }
        for (name in ordered) {
            enumerator.createCapturer(name, null)?.let { return it }
        }
        return null
    }

    fun switchCamera() {
        val capturer = videoCapturer ?: return
        if (!captureStarted) {
            resumeLocalVideoCapture()
            return
        }
        runCatching { capturer.switchCamera(null) }
            .onFailure { Log.w(TAG, "camera switch failed: ${it.message}") }
    }

    /** Stop camera access while the Activity is fully backgrounded (non-PiP). */
    fun pauseLocalVideoCapture() {
        val capturer = videoCapturer ?: return
        if (!captureStarted) return
        runCatching { capturer.stopCapture() }
            .onFailure { Log.w(TAG, "camera pause failed: ${it.message}") }
        captureStarted = false
    }

    /** Restore camera frames when the Activity returns to the foreground. */
    fun resumeLocalVideoCapture() {
        val capturer = videoCapturer ?: return
        if (captureStarted) return
        runCatching {
            capturer.startCapture(1280, 720, 30)
            captureStarted = true
        }.onFailure {
            Log.w(TAG, "camera resume failed: ${it.message}")
            emit(RtcEvent.Failure("Camera could not resume - tap the camera button to retry."))
        }
    }

    // --- session -------------------------------------------------------------

    /**
     * Begin a conversation. The dialer is the offerer; the other side waits for
     * the offer to arrive over iroh.
     */
    fun startSession(initiator: Boolean, iceServers: List<String>) {
        closeSession()
        callAudioRouter.start()
        isInitiator = initiator
        haveRemoteDescription = false
        pendingCandidates.clear()

        val configuration = PeerConnection.RTCConfiguration(
            iceServers.map { PeerConnection.IceServer.builder(it).createIceServer() },
        ).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }

        val connection = factory.createPeerConnection(configuration, observer)
        if (connection == null) {
            emit(RtcEvent.Failure("Could not create a peer connection."))
            return
        }
        peerConnection = connection

        localAudioTrack?.let { connection.addTrack(it, listOf(STREAM_ID)) }
        localVideoTrack?.let { connection.addTrack(it, listOf(STREAM_ID)) }
        if (localVideoTrack == null && initiator) {
            // No camera here, but we still want the stranger's media.
            connection.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
            )
        }

        if (initiator) {
            attachDataChannel(connection.createDataChannel("chat", DataChannel.Init()))
            createOffer(connection)
        }
    }

    fun closeSession() {
        callAudioRouter.stop()
        dataChannel?.runCatching { close() }
        dataChannel = null
        peerConnection?.runCatching { close() }
        peerConnection = null
        pendingCandidates.clear()
        haveRemoteDescription = false
        emit(RtcEvent.DataChannelOpen(false))
    }

    fun dispose() {
        closeSession()
        runCatching { videoCapturer?.stopCapture() }
        captureStarted = false
        videoCapturer?.dispose()
        videoSource?.dispose()
        surfaceHelper?.dispose()
        localVideoTrack = null
        localAudioTrack = null
        factory.dispose()
        eglBase.release()
    }

    // --- signalling ----------------------------------------------------------

    /** Feed in SDP or ICE that arrived from the stranger over iroh. */
    fun onRemoteSignal(kind: String, payload: JsonObject) {
        val connection = peerConnection ?: return
        when (kind) {
            "sdp" -> handleRemoteSdp(connection, payload)
            "ice" -> handleRemoteIce(connection, payload)
        }
    }

    private fun handleRemoteSdp(connection: PeerConnection, payload: JsonObject) {
        val typeName = payload.str("type") ?: return
        val sdp = payload.str("sdp") ?: return
        val type = when (typeName.lowercase()) {
            "offer" -> SessionDescription.Type.OFFER
            "answer" -> SessionDescription.Type.ANSWER
            "pranswer" -> SessionDescription.Type.PRANSWER
            else -> return
        }
        connection.setRemoteDescription(
            simpleSdpObserver("setRemote") {
                haveRemoteDescription = true
                flushCandidates(connection)
                if (type == SessionDescription.Type.OFFER) createAnswer(connection)
            },
            SessionDescription(type, sdp),
        )
    }

    private fun handleRemoteIce(connection: PeerConnection, payload: JsonObject) {
        val candidate = IceCandidate(
            payload.str("sdpMid").orEmpty(),
            payload.str("sdpMLineIndex")?.toIntOrNull() ?: 0,
            payload.str("candidate") ?: return,
        )
        // Candidates can outrun the description they belong to; queue those.
        if (haveRemoteDescription) {
            connection.addIceCandidate(candidate)
        } else {
            pendingCandidates += candidate
        }
    }

    private fun flushCandidates(connection: PeerConnection) {
        pendingCandidates.forEach { runCatching { connection.addIceCandidate(it) } }
        pendingCandidates.clear()
    }

    private fun createOffer(connection: PeerConnection) {
        connection.createOffer(
            object : SimpleSdpObserver("createOffer") {
                override fun onCreateSuccess(description: SessionDescription) {
                    connection.setLocalDescription(
                        simpleSdpObserver("setLocalOffer") { emitLocalDescription(description) },
                        description,
                    )
                }
            },
            mediaConstraints(),
        )
    }

    private fun createAnswer(connection: PeerConnection) {
        connection.createAnswer(
            object : SimpleSdpObserver("createAnswer") {
                override fun onCreateSuccess(description: SessionDescription) {
                    connection.setLocalDescription(
                        simpleSdpObserver("setLocalAnswer") { emitLocalDescription(description) },
                        description,
                    )
                }
            },
            mediaConstraints(),
        )
    }

    private fun mediaConstraints() = MediaConstraints().apply {
        mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
        mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
    }

    private fun emitLocalDescription(description: SessionDescription) {
        emit(
            RtcEvent.Signal(
                "sdp",
                buildJsonObject {
                    put("type", JsonPrimitive(description.type.canonicalForm()))
                    put("sdp", JsonPrimitive(description.description))
                },
            ),
        )
    }

    // --- data channel --------------------------------------------------------

    private fun attachDataChannel(channel: DataChannel?) {
        if (channel == null) return
        dataChannel = channel
        channel.registerObserver(
            object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) = Unit

                override fun onStateChange() {
                    emit(RtcEvent.DataChannelOpen(channel.state() == DataChannel.State.OPEN))
                }

                override fun onMessage(buffer: DataChannel.Buffer) {
                    val bytes = ByteArray(buffer.data.remaining())
                    buffer.data.get(bytes)
                    val text = String(bytes, StandardCharsets.UTF_8)
                    val message = runCatching {
                        net.domegle.android.net.DomegleJson.parseToJsonElement(text) as? JsonObject
                    }.getOrNull() ?: return
                    when (message.str("t")) {
                        "chat" -> message.str("text")?.let { emit(RtcEvent.Chat(it)) }
                        "typing" -> onEvent(
                            RtcEvent.Typing(message.str("on")?.toBoolean() ?: false),
                        )
                    }
                }
            },
        )
    }

    /** Returns true if the message went out over the data channel. */
    fun sendOverDataChannel(json: String): Boolean {
        val channel = dataChannel ?: return false
        if (channel.state() != DataChannel.State.OPEN) return false
        return runCatching {
            channel.send(
                DataChannel.Buffer(
                    ByteBuffer.wrap(json.toByteArray(StandardCharsets.UTF_8)),
                    false,
                ),
            )
        }.getOrDefault(false)
    }

    // --- observer ------------------------------------------------------------

    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit

        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
            Log.d(TAG, "ice: $state")
        }

        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            emit(RtcEvent.ConnectionState(state))
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit

        override fun onIceCandidate(candidate: IceCandidate) {
            emit(
                RtcEvent.Signal(
                    "ice",
                    buildJsonObject {
                        put("candidate", JsonPrimitive(candidate.sdp))
                        put("sdpMid", JsonPrimitive(candidate.sdpMid))
                        put("sdpMLineIndex", JsonPrimitive(candidate.sdpMLineIndex))
                    },
                ),
            )
        }

        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit

        override fun onAddStream(stream: MediaStream) = Unit

        override fun onRemoveStream(stream: MediaStream) = Unit

        override fun onDataChannel(channel: DataChannel) = attachDataChannel(channel)

        override fun onRenegotiationNeeded() = Unit

        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {
            (receiver.track() as? VideoTrack)?.let { emit(RtcEvent.RemoteTrack(it)) }
        }

        override fun onTrack(transceiver: RtpTransceiver) {
            (transceiver.receiver.track() as? VideoTrack)?.let { emit(RtcEvent.RemoteTrack(it)) }
        }
    }
}

/** The four-method SdpObserver, minus the three we never care about. */
private open class SimpleSdpObserver(private val tag: String) : SdpObserver {
    override fun onCreateSuccess(description: SessionDescription) = Unit
    override fun onSetSuccess() = Unit
    override fun onCreateFailure(error: String?) {
        Log.w(TAG, "$tag create failed: $error")
    }

    override fun onSetFailure(error: String?) {
        Log.w(TAG, "$tag set failed: $error")
    }
}

private fun simpleSdpObserver(tag: String, onSet: () -> Unit): SdpObserver =
    object : SimpleSdpObserver(tag) {
        override fun onSetSuccess() = onSet()
    }
