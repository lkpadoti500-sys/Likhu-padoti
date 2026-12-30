package com.example.ui.viewer

import android.Manifest
import android.app.Activity
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.net.Uri
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Audiotrack
import androidx.compose.material.icons.outlined.ClosedCaption
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Forward10
import androidx.compose.material.icons.outlined.Fullscreen
import androidx.compose.material.icons.outlined.FullscreenExit
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Replay10
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.example.R
import com.example.data.security.CodecCapabilityInspector
import com.example.data.security.EncryptedMediaDataSource
import com.example.data.security.KeystoreCryptoManager
import com.example.data.security.VaultKeyInvalidatedException
import com.example.domain.model.MediaType
import com.example.domain.model.VaultMediaItem
import com.example.ui.components.MediaDetailsSheet
import com.example.ui.components.RestoreMediaDialog
import com.example.ui.components.VaultFormatters
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import javax.crypto.AEADBadTagException

@Composable
fun VaultMediaViewerScreen(
    uiState: VaultViewerUiState,
    cryptoManager: KeystoreCryptoManager,
    decodeEncryptedPhoto: suspend (VaultMediaItem) -> Bitmap?,
    onToggleChrome: () -> Unit,
    onToggleFullScreen: () -> Unit,
    onExitFullScreen: () -> Unit,
    onSelectSpeed: (Float) -> Unit,
    onOpenDetails: (VaultMediaItem) -> Unit,
    onDismissDetails: () -> Unit,
    onVerifyDetailsItem: () -> Unit,
    onOpenExternalPlayer: (VaultMediaItem) -> Unit,
    onRequestDelete: (VaultMediaItem) -> Unit,
    onConfirmDelete: () -> Unit,
    onDismissDelete: () -> Unit,
    onRequestRestore: (VaultMediaItem) -> Unit,
    onConfirmRestore: (Boolean) -> Unit,
    onDismissRestore: () -> Unit,
    onLegacyRestorePermissionResult: (Boolean) -> Unit,
    onClearStatusMessage: () -> Unit,
    onPrepareSystemDialog: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    var showOverflowMenu by remember { mutableStateOf(false) }

    val legacyWritePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = onLegacyRestorePermissionResult
    )

    LaunchedEffect(uiState.restoreState?.needsLegacyPermission) {
        if (uiState.restoreState?.needsLegacyPermission == true) {
            onPrepareSystemDialog()
            legacyWritePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    LaunchedEffect(uiState.statusMessage) {
        val msg = uiState.statusMessage
        if (msg != null) {
            snackbarHostState.showSnackbar(msg)
            onClearStatusMessage()
        }
    }

    LaunchedEffect(uiState.shouldClose) {
        if (uiState.shouldClose) onBack()
    }

    if (uiState.isLoading || uiState.items.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
        }
        return
    }

    val pagerState = rememberPagerState(
        initialPage = uiState.initialIndex.coerceIn(0, uiState.items.lastIndex),
        pageCount = { uiState.items.size }
    )
    val scope = rememberCoroutineScope()
    val currentItem = uiState.items[pagerState.currentPage.coerceIn(0, uiState.items.lastIndex)]
    var currentPageZoomed by remember { mutableStateOf(false) }

    // Immersive fullscreen system bars + landscape/portrait orientation handling
    DisposableEffect(uiState.isFullScreen, currentItem.width, currentItem.height) {
        val activity = context as? Activity
        val window = activity?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        if (controller != null) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (uiState.isFullScreen) {
                controller.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        }
        if (activity != null) {
            activity.requestedOrientation = if (uiState.isFullScreen &&
                currentItem.mediaType == MediaType.VIDEO &&
                currentItem.width >= currentItem.height &&
                currentItem.width > 0
            ) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
        onDispose {
            controller?.show(WindowInsetsCompat.Type.systemBars())
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    BackHandler {
        if (uiState.isFullScreen) onExitFullScreen() else onBack()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        HorizontalPager(
            state = pagerState,
            userScrollEnabled = !currentPageZoomed,
            key = { page -> uiState.items[page].id },
            modifier = Modifier.fillMaxSize()
        ) { page ->
            val item = uiState.items[page]
            val isActivePage = page == pagerState.currentPage

            if (item.mediaType == MediaType.PHOTO) {
                ZoomableEncryptedImagePage(
                    item = item,
                    decodeEncryptedPhoto = decodeEncryptedPhoto,
                    onTap = onToggleChrome,
                    onZoomStateChanged = { zoomed ->
                        if (isActivePage) currentPageZoomed = zoomed
                    }
                )
            } else {
                EncryptedVideoPlayerPage(
                    item = item,
                    isActivePage = isActivePage,
                    hasPrevious = page > 0,
                    hasNext = page < uiState.items.lastIndex,
                    cryptoManager = cryptoManager,
                    playbackSpeed = uiState.playbackSpeed,
                    isFullScreen = uiState.isFullScreen,
                    showChrome = uiState.showChrome,
                    onTap = onToggleChrome,
                    onToggleFullScreen = onToggleFullScreen,
                    onSelectSpeed = onSelectSpeed,
                    onPrevious = {
                        scope.launch { pagerState.animateScrollToPage((page - 1).coerceAtLeast(0)) }
                    },
                    onNext = {
                        scope.launch {
                            pagerState.animateScrollToPage((page + 1).coerceAtMost(uiState.items.lastIndex))
                        }
                    }
                )
            }
        }

        // Top chrome bar
        AnimatedVisibility(
            visible = uiState.showChrome,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Black.copy(alpha = 0.85f), Color.Transparent)
                        )
                    )
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(horizontal = 8.dp, vertical = 8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = { if (uiState.isFullScreen) onExitFullScreen() else onBack() },
                        modifier = Modifier.testTag("viewer_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.cd_back),
                            tint = Color.White
                        )
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = currentItem.displayName,
                            style = MaterialTheme.typography.titleMedium,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val infoParts = buildList {
                            add("${pagerState.currentPage + 1} / ${uiState.items.size}")
                            add(VaultFormatters.formatBytes(currentItem.sizeBytes))
                            val res = VaultFormatters.formatResolution(currentItem.width, currentItem.height)
                            if (res.isNotEmpty()) add(res)
                        }
                        Text(
                            text = infoParts.joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.72f),
                            maxLines = 1
                        )
                    }

                    IconButton(
                        onClick = { onRequestRestore(currentItem) },
                        modifier = Modifier.testTag("viewer_restore_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Restore,
                            contentDescription = stringResource(R.string.cd_restore_media),
                            tint = Color.White
                        )
                    }

                    IconButton(
                        onClick = { onOpenDetails(currentItem) },
                        modifier = Modifier.testTag("viewer_info_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Info,
                            contentDescription = "Media details",
                            tint = Color.White
                        )
                    }

                    Box {
                        IconButton(
                            onClick = { showOverflowMenu = true },
                            modifier = Modifier.testTag("viewer_more_button")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.MoreVert,
                                contentDescription = "More options",
                                tint = Color.White
                            )
                        }

                        DropdownMenu(
                            expanded = showOverflowMenu,
                            onDismissRequest = { showOverflowMenu = false }
                        ) {
                            if (currentItem.mediaType == MediaType.VIDEO) {
                                DropdownMenuItem(
                                    text = { Text("Play with external player") },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                                            contentDescription = null
                                        )
                                    },
                                    onClick = {
                                        showOverflowMenu = false
                                        onOpenExternalPlayer(currentItem)
                                    },
                                    modifier = Modifier.testTag("viewer_external_player_button")
                                )
                            }
                            DropdownMenuItem(
                                text = {
                                    Text(if (uiState.isFullScreen) "Exit full screen" else "Full screen")
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = if (uiState.isFullScreen) {
                                            Icons.Outlined.FullscreenExit
                                        } else {
                                            Icons.Outlined.Fullscreen
                                        },
                                        contentDescription = null
                                    )
                                },
                                onClick = {
                                    showOverflowMenu = false
                                    onToggleFullScreen()
                                },
                                modifier = Modifier.testTag("viewer_fullscreen_button")
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.delete)) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Outlined.DeleteOutline,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                },
                                onClick = {
                                    showOverflowMenu = false
                                    onRequestDelete(currentItem)
                                },
                                modifier = Modifier.testTag("viewer_delete_button")
                            )
                        }
                    }
                }
            }
        }

        // Previous / Next chevrons on photo pages (video pages include dedicated transport buttons)
        if (currentItem.mediaType == MediaType.PHOTO &&
            uiState.items.size > 1 &&
            uiState.showChrome &&
            !currentPageZoomed
        ) {
            if (pagerState.currentPage > 0) {
                IconButton(
                    onClick = {
                        scope.launch { pagerState.animateScrollToPage(pagerState.currentPage - 1) }
                    },
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .padding(start = 8.dp)
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.45f))
                        .testTag("viewer_prev_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                        contentDescription = stringResource(R.string.cd_previous_media),
                        tint = Color.White
                    )
                }
            }
            if (pagerState.currentPage < uiState.items.lastIndex) {
                IconButton(
                    onClick = {
                        scope.launch { pagerState.animateScrollToPage(pagerState.currentPage + 1) }
                    },
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 8.dp)
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.45f))
                        .testTag("viewer_next_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = stringResource(R.string.cd_next_media),
                        tint = Color.White
                    )
                }
            }
        }
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 16.dp)
        )
    }

    uiState.restoreState?.let { restore ->
        if (!restore.needsLegacyPermission) {
            RestoreMediaDialog(
                item = restore.item,
                isRestoring = restore.isRestoring,
                initialRemoveFromVault = restore.lastRemoveFromVault,
                onConfirm = onConfirmRestore,
                onDismiss = onDismissRestore
            )
        }
    }

    uiState.detailsItem?.let { item ->
        MediaDetailsSheet(
            item = item,
            isVerifying = uiState.isVerifyingIntegrity,
            verificationResultText = uiState.verificationMessage,
            onVerifyIntegrity = onVerifyDetailsItem,
            onRestore = {
                onDismissDetails()
                onRequestRestore(item)
            },
            onDelete = { onRequestDelete(item) },
            onDismiss = onDismissDetails
        )
    }

    uiState.itemToDelete?.let { pending ->
        AlertDialog(
            onDismissRequest = onDismissDelete,
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text(stringResource(R.string.delete_confirm_title)) },
            text = {
                Text(
                    text = "${pending.displayName}\n\n${stringResource(R.string.delete_confirm_body)}",
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                TextButton(
                    onClick = onConfirmDelete,
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    ),
                    modifier = Modifier.testTag("viewer_confirm_delete_button")
                ) {
                    Text(stringResource(R.string.delete))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissDelete) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }
}

private sealed interface PhotoDecodeState {
    data object Loading : PhotoDecodeState
    data class Loaded(val bitmap: Bitmap) : PhotoDecodeState
    data class Error(val message: String) : PhotoDecodeState
}

@Composable
private fun ZoomableEncryptedImagePage(
    item: VaultMediaItem,
    decodeEncryptedPhoto: suspend (VaultMediaItem) -> Bitmap?,
    onTap: () -> Unit,
    onZoomStateChanged: (Boolean) -> Unit
) {
    var retryCount by remember(item.id) { mutableIntStateOf(0) }
    val decodeState by produceState<PhotoDecodeState>(
        initialValue = PhotoDecodeState.Loading,
        key1 = item.id,
        key2 = retryCount
    ) {
        value = PhotoDecodeState.Loading
        val decoded = decodeEncryptedPhoto(item)
        value = if (decoded != null) {
            PhotoDecodeState.Loaded(decoded)
        } else {
            PhotoDecodeState.Error("Unable to decrypt or decode this image. Its format may be unsupported or the encrypted data may be corrupted.")
        }
    }

    val loadedBitmap = (decodeState as? PhotoDecodeState.Loaded)?.bitmap
    // Release bitmap cleanly when leaving composition to keep memory tight on large galleries.
    DisposableEffect(loadedBitmap) {
        val current = loadedBitmap
        onDispose {
            if (current != null && !current.isRecycled) {
                current.recycle()
            }
        }
    }

    var scale by remember(item.id) { mutableFloatStateOf(1f) }
    var offset by remember(item.id) { mutableStateOf(Offset.Zero) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }

    LaunchedEffect(scale) { onZoomStateChanged(scale > 1.02f) }
    DisposableEffect(item.id) { onDispose { onZoomStateChanged(false) } }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { containerSize = it }
            .pointerInput(item.id) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = {
                        if (scale > 1.05f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = 2.75f
                        }
                    }
                )
            }
            .pointerInput(item.id) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val pointerCount = event.changes.count { it.pressed }
                        if (pointerCount >= 2 || scale > 1.02f) {
                            val zoomChange = event.calculateZoom()
                            val panChange = event.calculatePan()
                            val newScale = (scale * zoomChange).coerceIn(1f, 5f)
                            scale = newScale
                            if (newScale > 1.01f) {
                                val maxX = (containerSize.width * (newScale - 1f)) / 2f
                                val maxY = (containerSize.height * (newScale - 1f)) / 2f
                                offset = Offset(
                                    x = (offset.x + panChange.x).coerceIn(-maxX, maxX),
                                    y = (offset.y + panChange.y).coerceIn(-maxY, maxY)
                                )
                            } else {
                                offset = Offset.Zero
                            }
                            if (pointerCount >= 2 || scale > 1.02f) {
                                event.changes.forEach { it.consume() }
                            }
                        }
                    } while (event.changes.any { it.pressed })
                }
            },
        contentAlignment = Alignment.Center
    ) {
        when (val state = decodeState) {
            PhotoDecodeState.Loading -> {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            }

            is PhotoDecodeState.Error -> {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = Color(0xE6121212),
                    modifier = Modifier.padding(horizontal = 28.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(22.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(36.dp)
                        )
                        Text(
                            text = "Image Unavailable",
                            style = MaterialTheme.typography.titleMedium,
                            color = Color.White
                        )
                        Text(
                            text = state.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.78f),
                            textAlign = TextAlign.Center
                        )
                        Button(
                            onClick = { retryCount++ },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.testTag("photo_retry_button")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Retry")
                        }
                    }
                }
            }

            is PhotoDecodeState.Loaded -> {
                if (!state.bitmap.isRecycled) {
                    Image(
                        bitmap = state.bitmap.asImageBitmap(),
                        contentDescription = item.displayName,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                                translationX = offset.x
                                translationY = offset.y
                            }
                    )
                }
            }
        }
    }
}

private data class TrackOption(
    val label: String,
    val group: Tracks.Group,
    val trackIndex: Int,
    val selected: Boolean
)

@OptIn(UnstableApi::class)
@Composable
private fun EncryptedVideoPlayerPage(
    item: VaultMediaItem,
    isActivePage: Boolean,
    hasPrevious: Boolean,
    hasNext: Boolean,
    cryptoManager: KeystoreCryptoManager,
    playbackSpeed: Float,
    isFullScreen: Boolean,
    showChrome: Boolean,
    onTap: () -> Unit,
    onToggleFullScreen: () -> Unit,
    onSelectSpeed: (Float) -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit
) {
    val context = LocalContext.current
    var retryCounter by remember(item.id) { mutableIntStateOf(0) }

    val exoPlayer = remember(item.id, retryCounter) {
        val renderersFactory = DefaultRenderersFactory(context)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
            .setEnableDecoderFallback(true)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 2_500,
                /* maxBufferMs = */ 15_000,
                /* bufferForPlaybackMs = */ 500,
                /* bufferForPlaybackAfterRebufferMs = */ 1_000
            )
            .build()

        val vaultMediaDir = File(context.filesDir, "vault_media")
        val dataSourceFactory = EncryptedMediaDataSource.Factory(cryptoManager, vaultMediaDir)
        val mediaSourceFactory = ProgressiveMediaSource.Factory(dataSourceFactory)
        val mediaItem = MediaItem.fromUri(Uri.fromFile(File(item.encryptedFilePath)))

        ExoPlayer.Builder(context, renderersFactory)
            .setLoadControl(loadControl)
            .build()
            .apply {
                setMediaSource(mediaSourceFactory.createMediaSource(mediaItem))
                prepare()
                playWhenReady = isActivePage
                repeatMode = Player.REPEAT_MODE_OFF
            }
    }

    var isPlaying by remember(item.id, retryCounter) { mutableStateOf(false) }
    var isBuffering by remember(item.id, retryCounter) { mutableStateOf(true) }
    var playbackError by remember(item.id, retryCounter) { mutableStateOf<String?>(null) }
    var positionMs by remember(item.id, retryCounter) { mutableLongStateOf(0L) }
    var durationMs by remember(item.id, retryCounter) { mutableLongStateOf(item.durationMs.coerceAtLeast(0L)) }
    var videoWidth by remember(item.id) { mutableIntStateOf(item.width) }
    var videoHeight by remember(item.id) { mutableIntStateOf(item.height) }
    var activeCodecLabel by remember(item.id) { mutableStateOf<String?>(null) }
    var isDraggingSeek by remember(item.id) { mutableStateOf(false) }

    var audioTracks by remember(item.id) { mutableStateOf<List<TrackOption>>(emptyList()) }
    var subtitleTracks by remember(item.id) { mutableStateOf<List<TrackOption>>(emptyList()) }
    var speedMenuExpanded by remember { mutableStateOf(false) }
    var audioMenuExpanded by remember { mutableStateOf(false) }
    var subtitleMenuExpanded by remember { mutableStateOf(false) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, exoPlayer) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                exoPlayer.pause()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(isActivePage) {
        if (!isActivePage) exoPlayer.pause()
    }

    LaunchedEffect(playbackSpeed, exoPlayer) {
        exoPlayer.playbackParameters = PlaybackParameters(playbackSpeed)
    }

    DisposableEffect(exoPlayer) {
        val playerListener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                isBuffering = playbackState == Player.STATE_BUFFERING
                if (exoPlayer.duration > 0L) durationMs = exoPlayer.duration
                if (playbackState == Player.STATE_READY) playbackError = null
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoWidth = videoSize.width
                    videoHeight = videoSize.height
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                audioTracks = extractTrackOptions(tracks, C.TRACK_TYPE_AUDIO)
                subtitleTracks = extractTrackOptions(tracks, C.TRACK_TYPE_TEXT)
            }

            override fun onPlayerError(error: PlaybackException) {
                isBuffering = false
                isPlaying = false
                playbackError = buildReadablePlaybackError(error, item.mimeType)
            }
        }

        val analyticsListener = object : AnalyticsListener {
            override fun onVideoInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: Format,
                decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?
            ) {
                val codec = CodecCapabilityInspector.friendlyCodecLabel(format.sampleMimeType)
                val hw = CodecCapabilityInspector.inspectVideoDecoder(format.sampleMimeType)
                activeCodecLabel = if (hw.isHardwareAccelerated) "$codec · HW" else "$codec · SW"
            }
        }

        exoPlayer.addListener(playerListener)
        exoPlayer.addAnalyticsListener(analyticsListener)
        onDispose {
            exoPlayer.removeListener(playerListener)
            exoPlayer.removeAnalyticsListener(analyticsListener)
            exoPlayer.release()
        }
    }

    LaunchedEffect(exoPlayer, isDraggingSeek, isActivePage) {
        while (isActivePage) {
            if (!isDraggingSeek) {
                positionMs = exoPlayer.currentPosition.coerceAtLeast(0L)
                if (exoPlayer.duration > 0L) durationMs = exoPlayer.duration
            }
            delay(200L)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(item.id) { detectTapGestures(onTap = { onTap() }) }
    ) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    player = exoPlayer
                    useController = false
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
            },
            update = { view -> view.player = exoPlayer },
            modifier = Modifier.fillMaxSize()
        )

        // Buffering spinner
        if (isBuffering && playbackError == null) {
            CircularProgressIndicator(
                color = MaterialTheme.colorScheme.primary,
                strokeWidth = 3.dp,
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(44.dp)
                    .testTag("video_buffering_indicator")
            )
        }

        // Real error & recovery UI for unsupported codecs or tampered chunks
        playbackError?.let { errorMsg ->
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = Color(0xE6121212),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 28.dp)
            ) {
                Column(
                    modifier = Modifier.padding(22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.ErrorOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(36.dp)
                    )
                    Text(
                        text = "Playback Unavailable",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White
                    )
                    Text(
                        text = errorMsg,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.78f),
                        textAlign = TextAlign.Center
                    )
                    Button(
                        onClick = {
                            playbackError = null
                            isBuffering = true
                            retryCounter++
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.testTag("video_retry_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Retry Playback")
                    }
                }
            }
        }

        // Center transport cluster: Prev | -10s | Play/Pause | +10s | Next
        AnimatedVisibility(
            visible = (showChrome || !isPlaying) && playbackError == null && !isBuffering,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.Center)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                IconButton(
                    onClick = onPrevious,
                    enabled = hasPrevious,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.48f))
                        .testTag("video_prev_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                        contentDescription = stringResource(R.string.cd_previous_media),
                        tint = if (hasPrevious) Color.White else Color.White.copy(alpha = 0.35f)
                    )
                }

                IconButton(
                    onClick = {
                        exoPlayer.seekTo((exoPlayer.currentPosition - 10_000L).coerceAtLeast(0L))
                    },
                    modifier = Modifier
                        .size(52.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.52f))
                        .testTag("video_rewind_10_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Replay10,
                        contentDescription = "Seek back 10 seconds",
                        tint = Color.White
                    )
                }

                IconButton(
                    onClick = {
                        if (exoPlayer.isPlaying) {
                            exoPlayer.pause()
                        } else {
                            if (exoPlayer.playbackState == Player.STATE_ENDED) exoPlayer.seekTo(0L)
                            exoPlayer.play()
                        }
                    },
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.92f))
                        .testTag("video_play_pause_button")
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = stringResource(R.string.cd_play_pause),
                        tint = Color.Black,
                        modifier = Modifier.size(40.dp)
                    )
                }

                IconButton(
                    onClick = {
                        val maxPos = exoPlayer.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
                        exoPlayer.seekTo((exoPlayer.currentPosition + 10_000L).coerceAtMost(maxPos))
                    },
                    modifier = Modifier
                        .size(52.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.52f))
                        .testTag("video_forward_10_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Forward10,
                        contentDescription = "Seek forward 10 seconds",
                        tint = Color.White
                    )
                }

                IconButton(
                    onClick = onNext,
                    enabled = hasNext,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.48f))
                        .testTag("video_next_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = stringResource(R.string.cd_next_media),
                        tint = if (hasNext) Color.White else Color.White.copy(alpha = 0.35f)
                    )
                }
            }
        }

        // Bottom controls bar
        AnimatedVisibility(
            visible = showChrome && playbackError == null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.9f))
                        )
                    )
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp)
            ) {
                // Live resolution + codec badge
                val codecMeta = buildList {
                    val res = VaultFormatters.formatResolution(videoWidth, videoHeight)
                    if (res.isNotEmpty()) add(res)
                    if (!activeCodecLabel.isNullOrBlank()) add(activeCodecLabel!!)
                }.joinToString(" · ")
                if (codecMeta.isNotEmpty()) {
                    Text(
                        text = codecMeta,
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White.copy(alpha = 0.72f),
                        modifier = Modifier.padding(bottom = 2.dp)
                    )
                }

                val safeDuration = durationMs.coerceAtLeast(1L)
                val sliderValue = (positionMs.toFloat() / safeDuration.toFloat()).coerceIn(0f, 1f)

                Slider(
                    value = sliderValue,
                    onValueChange = { fraction ->
                        isDraggingSeek = true
                        positionMs = (fraction * safeDuration).toLong()
                    },
                    onValueChangeFinished = {
                        exoPlayer.seekTo(positionMs)
                        isDraggingSeek = false
                    },
                    colors = SliderDefaults.colors(
                        thumbColor = MaterialTheme.colorScheme.primary,
                        activeTrackColor = MaterialTheme.colorScheme.primary,
                        inactiveTrackColor = Color.White.copy(alpha = 0.3f)
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("video_seek_bar")
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "${VaultFormatters.formatDuration(positionMs)} / ${VaultFormatters.formatDuration(durationMs)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White,
                        modifier = Modifier.testTag("video_duration_text")
                    )

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // Audio track selector
                        if (audioTracks.size > 1) {
                            Box {
                                IconButton(
                                    onClick = { audioMenuExpanded = true },
                                    modifier = Modifier.testTag("video_audio_track_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Audiotrack,
                                        contentDescription = "Select audio track",
                                        tint = Color.White
                                    )
                                }
                                DropdownMenu(
                                    expanded = audioMenuExpanded,
                                    onDismissRequest = { audioMenuExpanded = false },
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                                ) {
                                    audioTracks.forEach { track ->
                                        DropdownMenuItem(
                                            text = { Text(if (track.selected) "✓ ${track.label}" else track.label) },
                                            onClick = {
                                                audioMenuExpanded = false
                                                applyTrackOverride(exoPlayer, C.TRACK_TYPE_AUDIO, track)
                                            }
                                        )
                                    }
                                }
                            }
                        }

                        // Subtitle track selector
                        if (subtitleTracks.isNotEmpty()) {
                            Box {
                                IconButton(
                                    onClick = { subtitleMenuExpanded = true },
                                    modifier = Modifier.testTag("video_subtitle_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.ClosedCaption,
                                        contentDescription = "Select subtitles",
                                        tint = if (subtitleTracks.any { it.selected }) {
                                            MaterialTheme.colorScheme.primary
                                        } else Color.White
                                    )
                                }
                                DropdownMenu(
                                    expanded = subtitleMenuExpanded,
                                    onDismissRequest = { subtitleMenuExpanded = false },
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                                ) {
                                    DropdownMenuItem(
                                        text = { Text(if (subtitleTracks.none { it.selected }) "✓ Off" else "Off") },
                                        onClick = {
                                            subtitleMenuExpanded = false
                                            disableTrackType(exoPlayer, C.TRACK_TYPE_TEXT)
                                        }
                                    )
                                    subtitleTracks.forEach { track ->
                                        DropdownMenuItem(
                                            text = { Text(if (track.selected) "✓ ${track.label}" else track.label) },
                                            onClick = {
                                                subtitleMenuExpanded = false
                                                applyTrackOverride(exoPlayer, C.TRACK_TYPE_TEXT, track)
                                            }
                                        )
                                    }
                                }
                            }
                        }

                        // Playback speed menu: 0.25x .. 2.0x
                        Box {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = Color.White.copy(alpha = 0.14f),
                                modifier = Modifier
                                    .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                    .height(48.dp)
                                    .clickable { speedMenuExpanded = true }
                                    .testTag("video_speed_button")
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(horizontal = 10.dp)
                                ) {
                                    Text(
                                        text = "${formatSpeed(playbackSpeed)}×",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = Color.White
                                    )
                                }
                            }
                            DropdownMenu(
                                expanded = speedMenuExpanded,
                                onDismissRequest = { speedMenuExpanded = false },
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                            ) {
                                listOf(0.25f, 0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f).forEach { speed ->
                                    DropdownMenuItem(
                                        text = { Text("${formatSpeed(speed)}×") },
                                        onClick = {
                                            speedMenuExpanded = false
                                            onSelectSpeed(speed)
                                        },
                                        modifier = Modifier.testTag("speed_option_$speed")
                                    )
                                }
                            }
                        }

                        IconButton(
                            onClick = onToggleFullScreen,
                            modifier = Modifier.testTag("video_fullscreen_button")
                        ) {
                            Icon(
                                imageVector = if (isFullScreen) {
                                    Icons.Outlined.FullscreenExit
                                } else {
                                    Icons.Outlined.Fullscreen
                                },
                                contentDescription = stringResource(R.string.cd_fullscreen),
                                tint = Color.White
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun formatSpeed(speed: Float): String =
    if (speed == speed.toInt().toFloat()) speed.toInt().toString()
    else String.format(Locale.US, "%.2f", speed).trimEnd('0')

@OptIn(UnstableApi::class)
private fun extractTrackOptions(tracks: Tracks, trackType: Int): List<TrackOption> {
    val result = mutableListOf<TrackOption>()
    tracks.groups.forEach { group ->
        if (group.type == trackType) {
            for (i in 0 until group.length) {
                if (group.isTrackSupported(i)) {
                    val format = group.getTrackFormat(i)
                    val label = buildString {
                        val lang = format.language?.let { Locale.forLanguageTag(it).displayLanguage }
                            ?.takeIf { it.isNotBlank() && it != "und" }
                        append(format.label ?: lang ?: "Track ${result.size + 1}")
                        if (trackType == C.TRACK_TYPE_AUDIO && format.channelCount > 0) {
                            append(" (${format.channelCount}ch)")
                        }
                    }
                    result.add(
                        TrackOption(
                            label = label,
                            group = group,
                            trackIndex = i,
                            selected = group.isTrackSelected(i)
                        )
                    )
                }
            }
        }
    }
    return result
}

@OptIn(UnstableApi::class)
private fun applyTrackOverride(player: ExoPlayer, trackType: Int, option: TrackOption) {
    val builder = player.trackSelectionParameters.buildUpon()
        .setTrackTypeDisabled(trackType, false)
        .clearOverridesOfType(trackType)
        .addOverride(TrackSelectionOverride(option.group.mediaTrackGroup, option.trackIndex))
    player.trackSelectionParameters = builder.build()
}

@OptIn(UnstableApi::class)
private fun disableTrackType(player: ExoPlayer, trackType: Int) {
    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
        .setTrackTypeDisabled(trackType, true)
        .build()
}

private fun buildReadablePlaybackError(error: PlaybackException, fallbackMime: String): String {
    var cause: Throwable? = error.cause
    while (cause != null) {
        if (cause is VaultKeyInvalidatedException) {
            return "Android Keystore invalidated the vault master key. Encrypted media cannot be decrypted. Use Recovery Policy in Settings to reset the vault."
        }
        if (cause is AEADBadTagException) {
            return "Encrypted video integrity check failed. Playback was blocked to prevent corrupted data."
        }
        cause = cause.cause
    }
    return when (error.errorCode) {
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ->
            "Encrypted video file could not be found inside private vault storage."
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES -> {
            val codecInfo = CodecCapabilityInspector.inspectVideoDecoder(fallbackMime)
            val label = CodecCapabilityInspector.friendlyCodecLabel(fallbackMime)
            if (!codecInfo.isSupported) {
                "This device does not include a supported decoder for $label ($fallbackMime)."
            } else {
                "Hardware/software decoder failed to initialize for $label."
            }
        }
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ->
            "Video container format is unsupported or corrupted."
        else ->
            error.localizedMessage ?: "Unable to play encrypted video stream."
    }
}
