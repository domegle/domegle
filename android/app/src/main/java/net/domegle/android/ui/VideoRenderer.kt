package net.domegle.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import org.webrtc.EglBase
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

/**
 * A [SurfaceViewRenderer] bound to one track.
 *
 * The renderer is initialised once and released on dispose; changing [track]
 * re-attaches the sink rather than rebuilding the surface, which is what keeps
 * "Next" from flashing a black frame between strangers.
 */
@Composable
fun VideoRenderer(
    track: VideoTrack?,
    eglBase: EglBase,
    mirror: Boolean,
    modifier: Modifier = Modifier,
) {
    val holder = remember { RendererHolder() }

    DisposableEffect(Unit) {
        onDispose { holder.release() }
    }

    AndroidView(
        modifier = modifier,
        factory = { context ->
            SurfaceViewRenderer(context).apply {
                // The local PiP is drawn after the stranger's full-screen
                // SurfaceView. Mark it as a media overlay so Android keeps
                // the small preview above the remote video surface.
                setZOrderMediaOverlay(mirror)
                init(eglBase.eglBaseContext, null)
                setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                setEnableHardwareScaler(true)
                setMirror(mirror)
                holder.attach(this, track)
            }
        },
        update = { view ->
            view.setMirror(mirror)
            holder.attach(view, track)
        },
    )
}

/** Keeps the sink wiring straight so a track is never added twice or leaked. */
private class RendererHolder {
    private var view: SurfaceViewRenderer? = null
    private var track: VideoTrack? = null

    fun attach(newView: SurfaceViewRenderer, newTrack: VideoTrack?) {
        if (view === newView && track === newTrack) return
        detach()
        view = newView
        track = newTrack
        if (newTrack != null) runCatching { newTrack.addSink(newView) }
    }

    private fun detach() {
        val currentView = view
        val currentTrack = track
        if (currentTrack != null && currentView != null) {
            runCatching { currentTrack.removeSink(currentView) }
        }
        track = null
    }

    fun release() {
        detach()
        runCatching { view?.release() }
        view = null
    }
}
