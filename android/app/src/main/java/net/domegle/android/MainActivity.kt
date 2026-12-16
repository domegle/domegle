package net.domegle.android

import android.Manifest
import android.app.PictureInPictureParams
import android.content.res.Configuration
import android.os.Bundle
import android.os.Build
import android.content.pm.PackageManager
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import net.domegle.android.ui.ChatScreen
import net.domegle.android.ui.DomegleTheme
import net.domegle.android.ui.MainViewModel
import net.domegle.android.ui.StartScreen
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import net.domegle.android.ui.DomegleSplashScreen
class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()
    private var inPictureInPicture by mutableStateOf(false)
    private var mediaLifecycleReady = false
    private var pictureInPictureRequested = false
    private var pictureInPictureEligible = false

    private val requestMedia = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        // Camera and mic are both optional: without them the app still pairs
        // and chats, it just has nothing to send.
        viewModel.onMediaPermissionsResult(granted.values.all { it })
    }

    private val requestNotifications = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        // Notification permission is optional for foreground-service startup;
        // Android still exposes an active foreground service in system UI.
        viewModel.setBootnodeEnabled(true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            DomegleTheme {
                var startupComplete by rememberSaveable { mutableStateOf(false) }

                if (startupComplete) {
                    var showChat by rememberSaveable { mutableStateOf(false) }
                    if (showChat) {
                        ChatScreen(
                            viewModel = viewModel,
                            pictureInPicture = inPictureInPicture,
                            onPipEligibilityChanged = ::updatePipEligibility,
                            onBootnodeToggle = ::setBootnodeEnabled,
                            onExit = {
                                viewModel.stop()
                                showChat = false
                            },
                        )
                    } else {
                        StartScreen(
                            viewModel = viewModel,
                            onStart = {
                                showChat = true
                            },
                        )
                    }
                } else {
                    DomegleSplashScreen()
                    LaunchedEffect(Unit) {
                        // Let Compose draw the branded splash before creating the
                        // view model, whose WebRTC/JNI setup can take several seconds.
                        withFrameNanos { }
                        viewModel.startNode()
                        mediaLifecycleReady = true
                        startupComplete = true
                        requestMedia.launch(
                            arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO),
                        )
                    }
                }
            }
        }
    }

    private fun setBootnodeEnabled(enabled: Boolean) {
        if (!enabled) {
            viewModel.setBootnodeEnabled(false)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            viewModel.setBootnodeEnabled(true)
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (pictureInPictureEligible && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S
        ) {
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(9, 16))
                .build()
            pictureInPictureRequested = true
            val entered = runCatching { enterPictureInPictureMode(params) }.getOrDefault(false)
            if (!entered) pictureInPictureRequested = false
        }
    }

    private fun updatePipEligibility(eligible: Boolean) {
        pictureInPictureEligible = eligible
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val params = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(9, 16))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Auto-enter handles both Home and Recents, including gesture-based
            // navigation where onUserLeaveHint may not arrive in time.
            params.setAutoEnterEnabled(eligible)
        }
        setPictureInPictureParams(params.build())
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPictureInPicture = isInPictureInPictureMode
        viewModel.setUiActive(isInPictureInPictureMode || hasWindowFocus())
        pictureInPictureRequested = false
        if (mediaLifecycleReady && !isInPictureInPictureMode) viewModel.resumeLocalVideoCapture()
    }

    override fun onPause() {
        val autoEnteringPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && pictureInPictureEligible
        if (mediaLifecycleReady && !isInPictureInPictureMode && !pictureInPictureRequested && !autoEnteringPip) {
            viewModel.pauseLocalVideoCapture()
        }
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        viewModel.setUiActive(true)
        if (mediaLifecycleReady) viewModel.resumeLocalVideoCapture()
    }

    override fun onStop() {
        viewModel.setUiActive(isInPictureInPictureMode)
        super.onStop()
    }
}
