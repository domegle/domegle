package net.domegle.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.domegle.android.updates.AndroidRelease
import net.domegle.android.updates.ReleaseFeedState

@Composable
internal fun ReleaseBellButton(
    hasUnread: Boolean,
    onClick: () -> Unit,
    containerColor: Color? = null,
    tint: Color = MaterialTheme.colorScheme.onSurface,
) {
    val iconContent: @Composable () -> Unit = {
        Box {
            Icon(
                imageVector = Icons.Filled.Notifications,
                contentDescription = "Android release notifications",
                tint = tint,
            )
            if (hasUnread) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 1.dp, end = 1.dp)
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(Color(0xFFFF5252)),
                )
            }
        }
    }

    if (containerColor == null) {
        IconButton(onClick = onClick) { iconContent() }
    } else {
        FilledIconButton(
            onClick = onClick,
            colors = androidx.compose.material3.IconButtonDefaults.filledIconButtonColors(
                containerColor = containerColor,
            ),
        ) { iconContent() }
    }
}

@Composable
internal fun ReleaseUpdatesDialog(
    state: ReleaseFeedState,
    onCheck: () -> Unit,
    onMarkViewed: () -> Unit,
    onDismiss: () -> Unit,
) {
    val latestTag = state.releases.firstOrNull()?.tag
    LaunchedEffect(latestTag) {
        if (latestTag != null) onMarkViewed()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("\uD83D\uDD14 Updates") },
        confirmButton = {
            TextButton(onClick = onCheck, enabled = !state.loading) {
                if (state.loading) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Text("\uD83D\uDD04 Check for updates")
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("❌ Close") } },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (state.loading && state.releases.isEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 20.dp),
                        horizontalArrangement = Arrangement.Center,
                    ) { CircularProgressIndicator() }
                } else if (state.releases.isEmpty() && state.error == null) {
                    Text("No Android releases found.", style = MaterialTheme.typography.bodyMedium)
                }

                state.error?.let {
                    Text(
                        text = it,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(state.releases, key = { it.tag }) { release -> ReleaseRow(release) }
                }
            }
        },
    )
}

@Composable
private fun ReleaseRow(release: AndroidRelease) {
    val uriHandler = LocalUriHandler.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable {
                runCatching { uriHandler.openUri(release.url) }
            }
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(release.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Text(release.tag, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        if (release.publishedAt.isNotBlank()) {
            Text(release.publishedAt.take(10), style = MaterialTheme.typography.labelSmall)
        }
        if (release.notes.isNotBlank()) {
            Text(
                text = release.notes,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 6,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text("Open release", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
    }
}
