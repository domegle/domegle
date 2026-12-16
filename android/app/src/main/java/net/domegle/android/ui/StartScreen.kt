package net.domegle.android.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import net.domegle.android.R
import net.domegle.android.core.Status
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.material3.Icon

import androidx.compose.ui.res.painterResource
/**
 * The landing screen: logo, what the app is, and one Start button.
 *
 * The node is already coming online behind this screen, so by the time anyone
 * has read the blurb there is usually a ticket and a peer or two. The status
 * line says so rather than making the button wait - `startSearching()` only
 * sets a flag, and the search loop picks it up whenever the node is ready.
 */

@Composable
fun GithubLinkButton() {
    val uriHandler = LocalUriHandler.current

    TextButton(
        onClick = {
            uriHandler.openUri("https://github.com/domegle")
        },
        modifier = Modifier.width(120.dp)
    ) {
        Icon(
            painter = painterResource(id = R.drawable.github_icon),
            contentDescription = "GitHub",
            modifier = Modifier.size(20.dp)
        )

        Spacer(modifier = Modifier.width(1.dp))

        Text(
            text = "GitHub",
            maxLines = 1,

        )
    }
}



@Composable
fun SocialLinkButton(
    text: String,
    @DrawableRes iconResId: Int,
    url: String,
    modifier: Modifier = Modifier
) {
    val uriHandler = LocalUriHandler.current

    TextButton(
        onClick = { uriHandler.openUri(url) },
        modifier = modifier
    ) {
        Icon(
            painter = painterResource(id = iconResId),
            contentDescription = text,
            modifier = Modifier.size(20.dp)
        )

        Spacer(modifier = Modifier.width(1.dp))

        Text(
            text = text,
            maxLines = 1,
//            style = MaterialTheme.typography.labelMedium.copy(
//                textDecoration = TextDecoration.Underline
//            )
        )
    }
}


@Composable
fun StartScreen(viewModel: MainViewModel, onStart: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var showSettings by remember { mutableStateOf(false) }
    var showReleaseUpdates by remember { mutableStateOf(false) }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .padding(horizontal = 28.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.weight(1f))

            Image(
                // Swap app/src/main/res/drawable-nodpi/logo.png for your own
                // artwork; nothing else needs to change.
                painter = painterResource(R.drawable.logo),
                contentDescription = null,
                modifier = Modifier.size(160.dp),
            )

            Spacer(Modifier.height(20.dp))
            Text(
                text = "Domegle",
                style = MaterialTheme.typography.displaySmall,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Spacer(Modifier.height(10.dp))
            Text(
//                text = "Meet new people." +
//                        " Build real connnections",
                text = "Peer-to-Peer Decentralized Roulette Chat App",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(20.dp))
//            Text(
//                text = "No Bans • No Accounts • No Subscriptions",
//                style = MaterialTheme.typography.bodyMedium,
//                color = Color.Black,
//                textAlign = TextAlign.Center,
//            )


//            Spacer(Modifier.weight(1f))
            Spacer(Modifier.height(16.dp))




//            Spacer(Modifier.weight(1f))
//            Spacer(Modifier.height(16.dp))

            NodeStatus(state)
            Spacer(Modifier.height(16.dp))

            Button(
                onClick = onStart,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().height(56.dp),
            ) {
                Text("Start Chatting", style = MaterialTheme.typography.titleMedium)
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { showSettings = true }) {
                    Text("⚙\uFE0F Settings")
                }
                ReleaseBellButton(
                    hasUnread = state.releaseFeed.hasUnreadRelease,
                    onClick = { showReleaseUpdates = true },
                )
            }
            Spacer(Modifier.weight(1f))
            Text(
                text = "v1.0.0",
                style = MaterialTheme.typography.bodyMedium,
                color = Color.Black,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(16.dp))

//            GithubLinkButton()

            Row {
                SocialLinkButton(
                    text = "GitHub",
                    iconResId = R.drawable.github_icon,
                    url = "https://github.com/domegle"
                )
                SocialLinkButton(
                    text = "Reddit",
                    iconResId = R.drawable.reddit_icon,
                    url = "https://reddit.com/r/d_omegle"
                )
            }



        }
    }

    if (showSettings) {
        SettingsDialog(viewModel, state, onDismiss = { showSettings = false })
    }
    if (showReleaseUpdates) {
        ReleaseUpdatesDialog(
            state = state.releaseFeed,
            onCheck = viewModel::checkForUpdates,
            onMarkViewed = viewModel::markReleaseUpdatesViewed,
            onDismiss = { showReleaseUpdates = false },
        )
    }
}

@Composable
private fun NodeStatus(state: UiState) {
    val online = state.node.status != Status.OFFLINE
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
        modifier = Modifier.fillMaxWidth(),
    ) {
        StatusDot(if (online) Color(0xFF34D399) else Color(0xFF8F9BB3))
        Spacer(Modifier.width(8.dp))
        Text(
            text = if (online) {
                "Online as ${state.node.shortId} - ${state.node.peers} peer(s) known"
            } else {
                "Joining the network..."
            },
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun StatusDot(color: Color) {
    Spacer(
        modifier = Modifier
            .size(9.dp)
            .clip(CircleShape)
            .background(color),
    )
}
