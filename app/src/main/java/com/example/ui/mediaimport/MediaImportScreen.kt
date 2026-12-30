package com.example.ui.mediaimport

import android.Manifest
import android.app.Activity
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.R
import com.example.domain.model.ImportItemStatus
import com.example.domain.model.MediaType
import com.example.domain.model.PendingImportItem
import com.example.ui.components.VaultFormatters
import kotlin.math.roundToInt

@Composable
fun MediaImportScreen(
    uiState: MediaImportUiState,
    onPrepareSystemDialog: () -> Unit,
    onUrisSelected: (List<Uri>) -> Unit,
    onToggleItem: (Uri) -> Unit,
    onToggleSelectAll: () -> Unit,
    onImportSelected: () -> Unit,
    onCancelActiveImport: () -> Unit,
    onRetryFailed: () -> Unit,
    onRetryItem: (Uri) -> Unit,
    onRetryDeleteOriginals: () -> Unit,
    onConsumeDeletionPrompt: () -> Unit,
    onSystemDeleteApprovalResult: (Boolean) -> Unit,
    onLegacyStoragePermissionResult: (Boolean) -> Unit,
    onClose: () -> Unit
) {
    // 1. Android Photo Picker (ONLY images & videos selectable)
    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 50)
    ) { uris ->
        if (uris.isNotEmpty()) {
            onUrisSelected(uris)
        }
    }

    // 1b. Zero-permission system document picker strictly filtered to images & videos
    // (preserves exact original filenames on Android 13–16 where Photo Picker masks DISPLAY_NAME).
    val originalNamePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            onUrisSelected(uris)
        }
    }

    // 2. Android 11+ MediaStore.createDeleteRequest() / Android 10 RecoverableSecurityException launcher
    val deleteApprovalLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        onSystemDeleteApprovalResult(result.resultCode == Activity.RESULT_OK)
    }

    // 3. Android 9 and below legacy delete permission launcher
    val legacyPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        onLegacyStoragePermissionResult(granted)
    }

    val launchPicker: () -> Unit = {
        onPrepareSystemDialog()
        photoPickerLauncher.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
        )
    }

    val launchOriginalNamePicker: () -> Unit = {
        onPrepareSystemDialog()
        originalNamePickerLauncher.launch(arrayOf("image/*", "video/*"))
    }

    var hasLaunchedOnce by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!hasLaunchedOnce && uiState.items.isEmpty()) {
            hasLaunchedOnce = true
            launchPicker()
        }
    }

    // Launch real OS deletion confirmation strictly AFTER encryption & verification succeed
    LaunchedEffect(uiState.pendingDeletionPrompt) {
        when (val prompt = uiState.pendingDeletionPrompt) {
            is PendingDeletionPrompt.SystemApproval -> {
                onConsumeDeletionPrompt()
                onPrepareSystemDialog()
                deleteApprovalLauncher.launch(prompt.intentSenderRequest)
            }

            is PendingDeletionPrompt.LegacyStoragePermission -> {
                onConsumeDeletionPrompt()
                onPrepareSystemDialog()
                legacyPermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }

            null -> Unit
        }
    }

    BackHandler {
        if (uiState.isProcessing) onCancelActiveImport() else onClose()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 840.dp)
                .align(Alignment.TopCenter)
        ) {
            // Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = { if (uiState.isProcessing) onCancelActiveImport() else onClose() },
                    modifier = Modifier.testTag("import_back_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.cd_back),
                        tint = MaterialTheme.colorScheme.onBackground
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Import & Encrypt",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = "AES-256-GCM streaming · Verified before delete",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (uiState.items.isNotEmpty() && !uiState.isProcessing && !uiState.isFinished) {
                    TextButton(
                        onClick = onToggleSelectAll,
                        modifier = Modifier.testTag("import_select_all_button")
                    ) {
                        val selectable = uiState.items.filterNot { it.status.isTerminalSuccess }
                        val allSelected = selectable.isNotEmpty() && selectable.all { it.selected }
                        Text(if (allSelected) "None" else "All")
                    }
                }
            }

            // Overall real-time progress summary card
            if (uiState.items.isNotEmpty()) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .border(
                            width = 1.dp,
                            color = MaterialTheme.colorScheme.outlineVariant,
                            shape = RoundedCornerShape(18.dp)
                        )
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = when {
                                        uiState.isProcessing ->
                                            "Processing: ${uiState.activeFileName}"
                                        uiState.isFinished ->
                                            "${uiState.completedCount} encrypted · ${uiState.failedCount} failed"
                                        else ->
                                            "${uiState.selectedCount} of ${uiState.items.size} selected"
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.testTag("selected_media_count")
                                )
                                Text(
                                    text = if (uiState.isFinished) {
                                        "${uiState.deletedOriginalCount} originals deleted · ${uiState.keptOriginalCount} originals kept"
                                    } else {
                                        "${uiState.selectedPhotoCount} photos · ${uiState.selectedVideoCount} videos · ${VaultFormatters.formatBytes(uiState.totalSelectedBytes)}"
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            if (!uiState.isProcessing) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    TextButton(
                                        onClick = launchOriginalNamePicker,
                                        modifier = Modifier.testTag("add_original_name_media_button")
                                    ) {
                                        Text("Original Name")
                                    }
                                    TextButton(
                                        onClick = launchPicker,
                                        modifier = Modifier.testTag("add_more_media_button")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.AddPhotoAlternate,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Add")
                                    }
                                }
                            } else {
                                Text(
                                    text = "${(uiState.overallProgress * 100f).roundToInt()}%",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }

                        if (uiState.isProcessing || uiState.isFinished) {
                            LinearProgressIndicator(
                                progress = { uiState.overallProgress.coerceIn(0f, 1f) },
                                color = MaterialTheme.colorScheme.primary,
                                trackColor = MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(50))
                                    .testTag("overall_import_progress")
                            )
                        }
                    }
                }
            }

            // Real status or error banner (including "Encrypted Successfully - Original Not Deleted")
            uiState.statusBanner?.let { banner ->
                val isKeptWarning = banner.contains("Not Deleted", ignoreCase = true) ||
                    banner.contains("cancelled", ignoreCase = true)
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (isKeptWarning) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.primaryContainer
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = if (isKeptWarning) {
                                Icons.Outlined.Shield
                            } else {
                                Icons.Rounded.VerifiedUser
                            },
                            contentDescription = null,
                            tint = if (isKeptWarning) {
                                MaterialTheme.colorScheme.secondary
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = banner,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = if (isKeptWarning) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            },
                            modifier = Modifier.testTag("import_status_banner")
                        )
                    }
                }
            }

            uiState.errorMessage?.let { error ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // Queue list with per-item live progress and status chips
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                when {
                    uiState.isInspecting && uiState.items.isEmpty() -> {
                        Column(
                            modifier = Modifier.align(Alignment.Center),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = "Validating photo & video formats…",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    uiState.items.isEmpty() -> {
                        Column(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .padding(horizontal = 32.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(78.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.AddPhotoAlternate,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(36.dp)
                                )
                            }
                            Spacer(modifier = Modifier.height(18.dp))
                            Text(
                                text = "Select Photos & Videos",
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.onBackground,
                                textAlign = TextAlign.Center
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "Supported: JPG, PNG, WEBP, HEIC, GIF, MP4, MKV, AVI, MOV, WEBM, and 3GP. Originals are only removed after full cryptographic verification.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                            Spacer(modifier = Modifier.height(22.dp))
                            Button(
                                onClick = launchPicker,
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier
                                    .height(52.dp)
                                    .testTag("open_photo_picker_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.AddPhotoAlternate,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Open Photo Picker")
                            }
                            Spacer(modifier = Modifier.height(10.dp))
                            OutlinedButton(
                                onClick = launchOriginalNamePicker,
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("open_original_name_picker_button")
                            ) {
                                Text("Browse (Keep Original Names)")
                            }
                        }
                    }

                    else -> {
                        LazyColumn(
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            items(
                                items = uiState.items,
                                key = { it.uri.toString() }
                            ) { item ->
                                ImportQueueItemCard(
                                    item = item,
                                    interactive = !uiState.isProcessing && !item.status.isTerminalSuccess,
                                    onToggle = { onToggleItem(item.uri) },
                                    onRetry = { onRetryItem(item.uri) }
                                )
                            }
                        }
                    }
                }
            }

            // Bottom action bar
            Surface(
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 2.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    when {
                        uiState.isProcessing -> {
                            OutlinedButton(
                                onClick = onCancelActiveImport,
                                shape = RoundedCornerShape(14.dp),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(52.dp)
                                    .testTag("cancel_active_import_button")
                            ) {
                                Text("Cancel Import (Keep Originals)")
                            }
                        }

                        uiState.isFinished -> {
                            if (uiState.hasFailedItems) {
                                OutlinedButton(
                                    onClick = onRetryFailed,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(52.dp)
                                        .testTag("retry_failed_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Refresh,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Retry Failed", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            } else if (uiState.hasKeptOriginals) {
                                OutlinedButton(
                                    onClick = onRetryDeleteOriginals,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier
                                        .weight(1.25f)
                                        .height(52.dp)
                                        .testTag("retry_delete_originals_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.DeleteOutline,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Delete Originals", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            Button(
                                onClick = onClose,
                                shape = RoundedCornerShape(14.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.primary,
                                    contentColor = MaterialTheme.colorScheme.onPrimary
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(52.dp)
                                    .testTag("done_import_button")
                            ) {
                                Text("Done")
                            }
                        }

                        else -> {
                            OutlinedButton(
                                onClick = onClose,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(52.dp)
                                    .testTag("cancel_import_button")
                            ) {
                                Text(stringResource(R.string.cancel))
                            }

                            val pendingSelectable = uiState.items.count {
                                it.selected && !it.status.isTerminalSuccess
                            }
                            Button(
                                onClick = onImportSelected,
                                enabled = pendingSelectable > 0,
                                shape = RoundedCornerShape(14.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.primary,
                                    contentColor = MaterialTheme.colorScheme.onPrimary
                                ),
                                modifier = Modifier
                                    .weight(1.6f)
                                    .height(52.dp)
                                    .testTag("import_selected_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Lock,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = if (pendingSelectable > 0) {
                                        "Import ($pendingSelectable)"
                                    } else {
                                        stringResource(R.string.import_selected)
                                    },
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ImportQueueItemCard(
    item: PendingImportItem,
    interactive: Boolean,
    onToggle: () -> Unit,
    onRetry: () -> Unit
) {
    val isVideo = item.mediaType == MediaType.VIDEO
    val statusColor by animateColorAsState(
        targetValue = when (item.status) {
            ImportItemStatus.ORIGINAL_DELETED, ImportItemStatus.COMPLETED ->
                MaterialTheme.colorScheme.primary
            ImportItemStatus.ENCRYPTED_ORIGINAL_KEPT ->
                MaterialTheme.colorScheme.secondary
            ImportItemStatus.FAILED ->
                MaterialTheme.colorScheme.error
            ImportItemStatus.IMPORTING,
            ImportItemStatus.ENCRYPTING,
            ImportItemStatus.VERIFYING,
            ImportItemStatus.WAITING_DELETION_APPROVAL ->
                MaterialTheme.colorScheme.primary
            ImportItemStatus.WAITING ->
                MaterialTheme.colorScheme.onSurfaceVariant
        },
        label = "import_status_color"
    )

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = if (item.selected && interactive) 1.5.dp else 1.dp,
                color = when {
                    item.status == ImportItemStatus.FAILED ->
                        MaterialTheme.colorScheme.error.copy(alpha = 0.7f)
                    item.selected && interactive ->
                        MaterialTheme.colorScheme.primary
                    else ->
                        MaterialTheme.colorScheme.outlineVariant
                },
                shape = RoundedCornerShape(16.dp)
            )
            .clickable(enabled = interactive, onClick = onToggle)
            .testTag("import_item_${item.displayName}")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Thumbnail
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    AsyncImage(
                        model = item.uri,
                        contentDescription = item.displayName,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = Color.Black.copy(alpha = 0.72f),
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(4.dp)
                    ) {
                        Icon(
                            imageVector = if (isVideo) Icons.Outlined.Videocam else Icons.Outlined.Image,
                            contentDescription = null,
                            tint = if (isVideo) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .padding(3.dp)
                                .size(12.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    val meta = buildList {
                        add(if (isVideo) "Video" else "Photo")
                        add(VaultFormatters.formatBytes(item.sizeBytes))
                        if (isVideo && item.durationMs > 0L) {
                            add(VaultFormatters.formatDuration(item.durationMs))
                        }
                    }.joinToString(" · ")
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                    Spacer(modifier = Modifier.height(4.dp))

                    // Real status indicator
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        val statusIcon = when (item.status) {
                            ImportItemStatus.ORIGINAL_DELETED -> Icons.Outlined.DeleteOutline
                            ImportItemStatus.COMPLETED, ImportItemStatus.ENCRYPTED_ORIGINAL_KEPT ->
                                Icons.Outlined.CheckCircle
                            ImportItemStatus.FAILED -> Icons.Outlined.ErrorOutline
                            else -> Icons.Outlined.Shield
                        }
                        Icon(
                            imageVector = statusIcon,
                            contentDescription = null,
                            tint = statusColor,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = item.status.label,
                            style = MaterialTheme.typography.labelSmall,
                            color = statusColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("import_item_status_${item.displayName}")
                        )
                    }
                }

                Spacer(modifier = Modifier.width(6.dp))

                when {
                    item.status == ImportItemStatus.FAILED -> {
                        IconButton(
                            onClick = onRetry,
                            modifier = Modifier.testTag("retry_item_${item.displayName}")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Refresh,
                                contentDescription = "Retry encryption",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }

                    interactive -> {
                        Box(
                            modifier = Modifier
                                .size(26.dp)
                                .clip(CircleShape)
                                .background(
                                    if (item.selected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        Color.Transparent
                                    }
                                )
                                .border(
                                    width = 1.5.dp,
                                    color = if (item.selected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.outline
                                    },
                                    shape = CircleShape
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            if (item.selected) {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = "Selected",
                                    tint = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Per-file real-time progress bar + byte counter during encryption/verification
            if (item.status.isInProgress) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    LinearProgressIndicator(
                        progress = { item.progress.coerceIn(0f, 1f) },
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(RoundedCornerShape(50))
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "${VaultFormatters.formatBytes(item.bytesProcessed)} / ${VaultFormatters.formatBytes(item.sizeBytes)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "${(item.progress * 100f).roundToInt()}%",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            item.errorMessage?.let { err ->
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}
