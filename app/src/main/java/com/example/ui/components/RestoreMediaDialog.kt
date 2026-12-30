package com.example.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.security.MediaRestorer
import com.example.domain.model.VaultMediaItem

@Composable
fun RestoreMediaDialog(
    item: VaultMediaItem,
    isRestoring: Boolean,
    initialRemoveFromVault: Boolean = true,
    onConfirm: (removeFromVault: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    var removeFromVault by remember(item.id, initialRemoveFromVault) {
        mutableStateOf(initialRemoveFromVault)
    }
    val hasRecordedPath = item.originalRelativePath.isNotBlank()
    val targetFolder = if (hasRecordedPath) {
        MediaRestorer.normalizeRelativePath(item.originalRelativePath)
    } else {
        MediaRestorer.defaultRelativePathFor(item.mediaType)
    }

    AlertDialog(
        onDismissRequest = {
            if (!isRestoring) onDismiss()
        },
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(stringResource(R.string.restore_confirm_title)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = item.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(R.string.restore_target_path, targetFolder),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
                if (!hasRecordedPath) {
                    Text(
                        text = stringResource(R.string.restore_default_path_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    text = stringResource(R.string.restore_verify_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .clickable(enabled = !isRestoring) {
                            removeFromVault = !removeFromVault
                        },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = removeFromVault,
                        onCheckedChange = if (isRestoring) null else { checked -> removeFromVault = checked },
                        modifier = Modifier.testTag("restore_remove_checkbox")
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.restore_remove_from_vault),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                if (isRestoring) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.5.dp
                        )
                        Text(
                            text = stringResource(R.string.restore_in_progress),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(removeFromVault) },
                enabled = !isRestoring,
                modifier = Modifier.testTag("confirm_restore_button")
            ) {
                Text(stringResource(R.string.restore))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !isRestoring,
                modifier = Modifier.testTag("cancel_restore_button")
            ) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}
