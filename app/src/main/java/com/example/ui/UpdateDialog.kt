package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.theme.MonoChipTextStyle

@Composable
fun UpdateDialog(
    updateState: UpdateUiState,
    onConfirmUpdate: () -> Unit,
    onDismiss: () -> Unit,
) {
    val release = updateState.availableRelease ?: return

    AlertDialog(
        onDismissRequest = {
            if (!updateState.isDownloading) {
                onDismiss()
            }
        },
        modifier = Modifier.testTag("update_dialog"),
        icon = {
            Icon(
                imageVector = Icons.Rounded.SystemUpdateAlt,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        },
        title = {
            Text(
                text = stringResource(R.string.update_dialog_title, release.versionName),
                style = MaterialTheme.typography.titleLarge,
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp),
                ) {
                    Text(
                        text =
                            release.releaseNotes.ifBlank {
                                stringResource(R.string.update_dialog_notes_empty)
                            },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier =
                            Modifier.fillMaxWidth()
                                .verticalScroll(rememberScrollState())
                                .padding(12.dp)
                                .testTag("update_release_notes"),
                    )
                }

                if (updateState.isDownloading) {
                    val progress = updateState.downloadProgress
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (progress != null && progress in 0..100) {
                            LinearProgressIndicator(
                                progress = { progress / 100f },
                                modifier = Modifier.fillMaxWidth().testTag("update_progress_bar"),
                            )
                            Text(
                                text = stringResource(R.string.update_downloading_percent, progress),
                                style = MonoChipTextStyle,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth().testTag("update_progress_bar"),
                            )
                            Text(
                                text = stringResource(R.string.update_downloading_indeterminate),
                                style = MonoChipTextStyle,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }

                updateState.downloadError?.let { errorText ->
                    Text(
                        text = stringResource(R.string.update_error_download, errorText),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirmUpdate,
                enabled = !updateState.isDownloading,
                modifier = Modifier.heightIn(min = 48.dp).testTag("update_confirm_button"),
            ) {
                Text(stringResource(R.string.update_action_now))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !updateState.isDownloading,
                modifier = Modifier.heightIn(min = 48.dp).testTag("update_later_button"),
            ) {
                Text(stringResource(R.string.update_action_later))
            }
        },
    )
}
