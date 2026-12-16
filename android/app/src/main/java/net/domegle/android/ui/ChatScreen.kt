package net.domegle.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import net.domegle.android.core.Status
import org.webrtc.PeerConnection
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider



@Composable
fun ChatScreen(
    viewModel: MainViewModel,
    onExit: () -> Unit = {},
    pictureInPicture: Boolean = false,
    onPipEligibilityChanged: (Boolean) -> Unit = {},
    onBootnodeToggle: (Boolean) -> Unit = viewModel::setBootnodeEnabled,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val remoteTrack by viewModel.remoteTrack.collectAsStateWithLifecycle()
    var showSettings by remember { mutableStateOf(false) }

    LaunchedEffect(state.canChat) {
        onPipEligibilityChanged(state.canChat)
    }
    DisposableEffect(Unit) {
        onDispose { onPipEligibilityChanged(false) }
    }
//    val iconButtonBg by remember { Color(0xB30A0E16) }
    val iconButtonBg = remember { mutableStateOf(Color(0xB30A0E16)) }


    Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF05070C)) {
        Box(modifier = Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
            // Keep the local renderer alive in one place while its bounds
            // change from full screen to picture-in-picture when remote video
            // arrives. This avoids detaching and recreating the camera preview
            // at the moment a call connects.
            if (remoteTrack != null) {
                VideoRenderer(
                    track = remoteTrack,
                    eglBase = viewModel.rtc.eglBase,
                    mirror = false,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            SelfPreview(
                state = state,
                viewModel = viewModel,
                fullScreen = remoteTrack == null,
                showCameraSwitch = !pictureInPicture,
                modifier = if (remoteTrack == null) {
                    Modifier.fillMaxSize()
                } else {
                    Modifier.align(Alignment.TopStart)
                        .padding(if (pictureInPicture) 6.dp else 16.dp)
                        .then(if (pictureInPicture) Modifier.width(60.dp) else Modifier)
                },
            )

            if (remoteTrack == null && !pictureInPicture) {
                ConnectionPrompt(
                    state = state,
                    modifier = Modifier.align(Alignment.Center),
                )
            }

            if (!pictureInPicture) Row(
                modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.People,
                        contentDescription = "Peers known",
                        tint = Color.White,

                    )
                    Text(
                        text = state.node.peers.toString(),
                        color = Color.White,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
//                IconButton(onClick = { viewModel.toggleCamera() }) {
//                    Icon(
//                        imageVector = if (state.cameraEnabled) Icons.Filled.Videocam else Icons.Filled.VideocamOff,
//                        contentDescription = if (state.cameraEnabled) "Turn camera off" else "Turn camera on",
//                        tint = if (state.cameraEnabled) Color.White else Color(0xFFF0616D),
//                    )
//                }

                FilledIconButton(
                    onClick = { viewModel.toggleCamera() },
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = iconButtonBg.value
                    )
                ) {
                    Icon(
                        imageVector = if (state.cameraEnabled) Icons.Filled.Videocam else Icons.Filled.VideocamOff,
                        contentDescription = if (state.cameraEnabled) "Turn camera off" else "Turn camera on",
                        tint = if (state.cameraEnabled) Color.White else Color(0xFFF0616D),
                    )
                }

                FilledIconButton(
                    onClick = { viewModel.toggleMic() },
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = iconButtonBg.value
                    )
                ) {
                    Icon(
                        imageVector = if (state.micEnabled) Icons.Filled.Mic else Icons.Filled.MicOff,
                        contentDescription = if (state.micEnabled) "Turn microphone off" else "Turn microphone on",
                        tint = if (state.micEnabled) Color.White else Color(0xFFF0616D),
                    )
                }
                FilledIconButton(
                    onClick = { showSettings = true },
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = iconButtonBg.value
                    )
                ) {
                    Icon(


                        Icons.Filled.Settings,
                        contentDescription = "Settings",
                        tint = Color.White,
                    )
                }

//                IconButton(onClick = { viewModel.toggleMic() }) {
//                    Icon(
//                        imageVector = if (state.micEnabled) Icons.Filled.Mic else Icons.Filled.MicOff,
//                        contentDescription = if (state.micEnabled) "Turn microphone off" else "Turn microphone on",
//                        tint = if (state.micEnabled) Color.White else Color(0xFFF0616D),
//                    )
//                }
//                IconButton(onClick = { showSettings = true }) {
//                    Icon(
//                        Icons.Filled.Settings,
//                        contentDescription = "Settings",
//                        tint = Color.White,
//                    )
//                }
            }

            if (!pictureInPicture) {
//                ConnectionBadge(
//                    state = state,
//                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 20.dp),
//                )

                ChatOverlay(
                    state = state,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .heightIn(max = 210.dp)
                        .padding(start = 20.dp,end = 20.dp, bottom = 70.dp),
                )

                Composer(
                    state = state,
                    viewModel = viewModel,
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }
        }
    }

    if (showSettings) {
        SettingsDialog(
            viewModel,
            state,
            onDismiss = { showSettings = false },
            onBootnodeToggle = onBootnodeToggle,
        )
    }
}

@Composable
private fun SelfPreview(
    state: UiState,
    viewModel: MainViewModel,
    fullScreen: Boolean,
    showCameraSwitch: Boolean,
    modifier: Modifier = Modifier,
) {
    val localTrack = viewModel.localVideoTrack
    val hasLivePreview = state.mediaReady && state.cameraEnabled && localTrack != null
    Box(
        modifier = if (fullScreen) {
            val canTapToStart = state.node.status == Status.IDLE || state.node.status == Status.OFFLINE
            modifier
                .fillMaxSize()
                .background(Color(0xFF141821))
                .then(
                    if (canTapToStart) {
                        Modifier.clickable(onClickLabel = "Start matching") {
                            viewModel.start()
                        }
                    } else {
                        Modifier
                    },
                )
        } else {
            modifier
                .width(96.dp)
                .aspectRatio(3f / 4f)
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xCC141821))
        },
    ) {
        if (hasLivePreview) {
            VideoRenderer(
                track = localTrack,
                eglBase = viewModel.rtc.eglBase,
                mirror = true,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(
                    Icons.Filled.Person,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(if (fullScreen) 76.dp else 28.dp),
                )
                Spacer(Modifier.height(8.dp))
                Text("Me", style = MaterialTheme.typography.titleMedium, color = Color.White)
            }
        }
        if (state.mediaReady && showCameraSwitch) {
            IconButton(
                onClick = { viewModel.switchCamera() },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 4.dp, bottom = if (fullScreen) 250.dp else 4.dp)
                    .size(36.dp),
            ) {
                Icon(
                    Icons.Filled.Cameraswitch,
                    contentDescription = "Switch camera",
                    tint = Color.White,
                )
            }
        }
    }
}

@Composable
private fun ConnectionPrompt(state: UiState, modifier: Modifier = Modifier) {
    val (title, subtitle, showProgress) = when (state.node.status) {
        Status.SEARCHING -> Triple("Looking for someone...", null, true)
        Status.IDLE, Status.OFFLINE -> Triple(
            "Tap to start chatting",
            false,
            false,
        )
        Status.MATCHED -> Triple("Connecting to stranger...", null, true)
    }

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xB30A0E16))
            .padding(horizontal = 20.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (showProgress) {
            CircularProgressIndicator(
                modifier = Modifier.size(28.dp),
                color = Color.White,
                strokeWidth = 2.dp,
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = Color.White,
            textAlign = TextAlign.Center,
        )
//        if (subtitle != null) {
//            Text(
//                text = subtitle,
//                style = MaterialTheme.typography.bodySmall,
//                color = Color(0xFFE0E5EF),
//                textAlign = TextAlign.Center,
//            )
//        }
    }
}

//@Composable
//private fun ConnectionBadge(state: UiState, modifier: Modifier = Modifier) {
//    val label = when {
//        state.dataChannelOpen -> "p2p data channel open"
//        state.rtcState == PeerConnection.PeerConnectionState.CONNECTED -> "connected"
//        state.rtcState != null -> state.rtcState.name.lowercase()
//        else -> null
//    } ?: return
//
//    Text(
//        text = label,
//        style = MaterialTheme.typography.labelSmall,
//        color = Color(0xFFC9D2E3),
//        modifier = modifier
//            .clip(RoundedCornerShape(999.dp))
//            .background(Color(0xCC0A0E16))
//            .padding(horizontal = 10.dp, vertical = 4.dp),
//    )
//}

@Composable
private fun Composer(
    state: UiState,
    viewModel: MainViewModel,
    modifier: Modifier = Modifier,
) {
    val matched = state.node.status == Status.MATCHED
    val searching = state.node.status == Status.SEARCHING
    var draft by remember { mutableStateOf("") }

    LaunchedEffect(draft) {
        if (draft.isNotEmpty()) viewModel.sendTyping(true)
        kotlinx.coroutines.delay(2_000)
        viewModel.sendTyping(false)
    }

    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FilledTonalIconButton(
            onClick = {
                if (matched || searching) viewModel.stop() else viewModel.start()
            },
        ) {
            Icon(
                imageVector = if (matched || searching) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                contentDescription = if (matched || searching) "Stop matching" else "Start matching",
            )
        }
        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it.take(2000) },
            enabled = state.canChat,
            placeholder = { Text("Say something...") },
            singleLine = true,
            modifier = Modifier.weight(1f),
            colors = OutlinedTextFieldDefaults.colors(
                // Changes the color of the text the user types
                focusedTextColor = Color.White,
                unfocusedTextColor = Color.White,
                disabledTextColor = Color.White,


                // Background color of the text box
                focusedContainerColor = Color(0xB30A0E16), // Changed to dark gray so white text is visible
                unfocusedContainerColor = Color(0xB30A0E16)

            )
        )
        FilledTonalIconButton(
            onClick = {
                if (draft.isNotBlank()) {
                    viewModel.sendChat(draft)
                    draft = ""
                } else {
                    viewModel.next()
                }
            },
            enabled = (state.canChat && draft.isNotBlank()) || (draft.isBlank() && matched),
        ) {
            Icon(
                imageVector = if (draft.isNotBlank()) Icons.AutoMirrored.Filled.Send else Icons.Filled.SkipNext,
                contentDescription = if (draft.isNotBlank()) "Send message" else "Next stranger",
            )
        }
    }
}

@Composable
private fun ChatOverlay(state: UiState, modifier: Modifier = Modifier) {
    val listState = rememberLazyListState()
    LaunchedEffect(state.messages.size) {
        if (state.messages.isNotEmpty()) listState.animateScrollToItem(state.messages.lastIndex)
    }

    Column(
        modifier = modifier,
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().weight(1f),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            items(state.messages, key = { it.id }) { message -> OverlayMessage(message) }
        }
        if (state.peerTyping) {
            OverlayText(
                text = "stranger is typing...",
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFFC9D2E3),
            )
        }
    }
}

@Composable
private fun OverlayMessage(message: ChatMessage) {
    when (message.sender) {
        Sender.SYSTEM -> OverlayText(
            text = message.text,
            style = MaterialTheme.typography.bodySmall,
            color = Color(0xFFC9D2E3),
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
            fillWidth = true,
        )
        Sender.ME, Sender.THEM -> Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            OverlayText(
                text = if (message.sender == Sender.ME) "You:" else "Stranger:",
                style = MaterialTheme.typography.bodyLarge,
                color = if (message.sender == Sender.ME) Color(0xFF5B8CFF) else Color(0xFFF0616D),
            )
            OverlayText(message.text, style = MaterialTheme.typography.bodyLarge, color = Color.White)
        }
    }
}

/** Two glyph-shadow passes approximate the layered CSS text-shadow in the web client. */
@Composable
private fun OverlayText(
    text: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    textAlign: TextAlign? = null,
    fillWidth: Boolean = false,
) {
    val wideShadow = Shadow(
        color = Color.Black.copy(alpha = 0.5f),
        offset = Offset.Zero,
        blurRadius = 10f,
    )
    val tightShadow = Shadow(
        color = Color.Black.copy(alpha = 0.85f),
        offset = Offset(0f, 1f),
        blurRadius = 3f,
    )
    val textModifier = if (fillWidth) Modifier.fillMaxWidth() else Modifier

    Box(modifier = modifier) {
        Text(
            text = text,
            modifier = textModifier.clearAndSetSemantics { },
            style = style.copy(shadow = wideShadow),
            color = color,
            textAlign = textAlign,
        )
        Text(
            text = text,
            modifier = textModifier,
            style = style.copy(shadow = tightShadow),
            color = color,
            textAlign = textAlign,
        )
    }
}

@Composable
internal fun SettingsDialog(
    viewModel: MainViewModel,
    state: UiState,
    onDismiss: () -> Unit,
    onBootnodeToggle: (Boolean) -> Unit = viewModel::setBootnodeEnabled,
) {
    val clipboard = LocalClipboardManager.current
    var nickname by remember { mutableStateOf(state.node.nickname) }
    var seed by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                onClick = {
                    viewModel.setNickname(nickname)
                    if (seed.isNotBlank()) viewModel.addBootstrap(seed)
                    onDismiss()
                },
            ) { Text("\uD83D\uDCBE Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("❌ Close") } },
        title = { Text("⚙\uFE0F Settings") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = nickname,
                    onValueChange = { nickname = it.take(32) },
                    label = { Text("Display name") },
                    singleLine = true,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("\uD83D\uDDA5 Run as bootnode", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Keep your node available in the background with an ongoing notification. It introduces peers without accepting chats.",
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }

                    Switch(
                        checked = state.bootnodeEnabled,
                        onCheckedChange = onBootnodeToggle,
                    )
                }
                HorizontalDivider()
                Text("\uD83C\uDFAB Your Ticket", style = MaterialTheme.typography.bodyMedium)

                Text(
                    text = if (state.bootnodeEnabled) {
                        "Bootnode ticket - it introduces peers without accepting chats while the app is in the background"
                    } else {
                        "Share Your ticket it so others can find you"
                    },
                    style = MaterialTheme.typography.labelSmall,
                )
                Text(
                    text = state.node.ticket.ifEmpty { "(not online yet)" },
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 3,
                )
                OutlinedButton(
                    onClick = { clipboard.setText(AnnotatedString(viewModel.ticket)) },
                    enabled = state.node.ticket.isNotEmpty(),
                ) {
                    Icon(
                        imageVector = Icons.Default.ContentCopy,
                        contentDescription = "Copy ticket", // Set to null since the text already describes it
                        modifier = Modifier.size(ButtonDefaults.IconSize)
                    )
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))

                    Text("Copy ticket")
                }
                OutlinedTextField(
                    value = seed,
                    onValueChange = { seed = it },
                    label = { Text("Add a bootstrap ticket") },
                    singleLine = true,
                )
            }
        },
    )
}
