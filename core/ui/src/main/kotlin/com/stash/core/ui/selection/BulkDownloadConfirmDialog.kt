package com.stash.core.ui.selection

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable

/** Queueing more than this many songs at once prompts for confirmation first. */
const val BULK_DOWNLOAD_CONFIRM_THRESHOLD = 100

/**
 * Shared confirmation dialog shown before queueing more than [BULK_DOWNLOAD_CONFIRM_THRESHOLD]
 * songs for download across Library, Detail screens, Search Album Discovery, and Download Picker.
 */
@Composable
fun BulkDownloadConfirmDialog(
    count: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Download $count songs?") },
        text = { Text("This queues $count downloads and can use a lot of data and storage.") },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("Download")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}
