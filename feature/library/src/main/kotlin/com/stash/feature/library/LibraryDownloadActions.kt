package com.stash.feature.library

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.stash.core.model.Track

/** Tracks eligible for one-shot download: not already on disk, not a SoundCloud preview, not dismissed. */
internal fun downloadableTracksOf(tracks: List<Track>): List<Track> =
    tracks.filter { !it.isDownloaded && !it.soundCloudPreview && !it.matchDismissed }

/**
 * Strictly one-shot whole-list Download button matching [PlaylistDetailScreen]'s OutlinedButton style.
 * Never sets `keepOffline`, never enables auto-sync, and never shows "Turn off".
 */
@Composable
internal fun OneShotDownloadButton(
    downloadableCount: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val allDownloaded = downloadableCount == 0
    val color = if (allDownloaded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
    OutlinedButton(
        onClick = onClick,
        enabled = !allDownloaded,
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = color,
            disabledContentColor = MaterialTheme.colorScheme.primary,
        ),
    ) {
        Icon(
            imageVector = if (allDownloaded) Icons.Default.CheckCircle else Icons.Default.Download,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = if (allDownloaded) "Downloaded" else "Download ($downloadableCount)",
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Compact visible "Select" button to enter explicit multi-select mode without relying on long-press. */
@Composable
internal fun SelectTracksButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    TextButton(
        onClick = onClick,
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Icon(
            imageVector = Icons.Default.Checklist,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = "Select",
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
        )
    }
}
