package com.example.ui.navigation

import android.content.ActivityNotFoundException
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.example.data.security.ExternalPlaybackManager
import com.example.di.AppContainer
import com.example.domain.model.MediaType
import com.example.domain.model.SortOption
import com.example.domain.model.VaultMediaItem
import com.example.ui.components.ExternalPlaybackStatusSheet
import com.example.ui.components.ExternalPlaybackUiState
import com.example.ui.components.VideoPlayerChooserSheet
import com.example.ui.home.VaultHomeScreen
import com.example.ui.home.VaultHomeViewModel
import com.example.ui.mediaimport.MediaImportScreen
import com.example.ui.mediaimport.MediaImportViewModel
import com.example.ui.viewer.VaultMediaViewerScreen
import com.example.ui.viewer.VaultViewerViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Composable
fun VaultNavHost(
    container: AppContainer,
    onLockVault: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val navController = rememberNavController()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var chooserVideoItem by remember { mutableStateOf<VaultMediaItem?>(null) }
    var chooserSortOptionName by remember { mutableStateOf(SortOption.DATE.name) }
    var externalPlaybackState by remember {
        mutableStateOf<ExternalPlaybackUiState>(ExternalPlaybackUiState.Idle)
    }
    var activePrepareJob by remember { mutableStateOf<Job?>(null) }

    val openInInternalPlayer: (VaultMediaItem, String) -> Unit = { item, sortName ->
        navController.navigate(
            RouteMediaViewer(
                initialMediaId = item.id,
                mediaTypeName = item.mediaType.name,
                sortOptionName = sortName
            )
        )
    }

    val startExternalPlayback: (VaultMediaItem) -> Unit = { item ->
        activePrepareJob?.cancel()
        externalPlaybackState = ExternalPlaybackUiState.Preparing(
            item = item,
            progress = 0f,
            bytesDecrypted = 0L,
            totalBytes = item.sizeBytes
        )
        activePrepareJob = scope.launch {
            try {
                val result = container.externalPlaybackManager.prepareExternalPlayback(
                    item = item,
                    isCancelled = { !isActive },
                    onProgress = { progress, decrypted, total ->
                        externalPlaybackState = ExternalPlaybackUiState.Preparing(
                            item = item,
                            progress = progress,
                            bytesDecrypted = decrypted,
                            totalBytes = total
                        )
                    }
                )
                when (result) {
                    is ExternalPlaybackManager.PreparationResult.Ready -> {
                        externalPlaybackState = ExternalPlaybackUiState.Idle
                        // Prevent background auto-lock from firing while user picks/watches in external player.
                        container.suppressNextBackgroundLock = true
                        try {
                            context.startActivity(result.chooserIntent)
                        } catch (_: ActivityNotFoundException) {
                            container.suppressNextBackgroundLock = false
                            container.externalPlaybackManager.cleanupAllTempFiles()
                            externalPlaybackState = ExternalPlaybackUiState.Error(
                                item = item,
                                title = "No External Player Found",
                                message = "No compatible external video player could be launched.",
                                canFallbackToInternal = true
                            )
                        } catch (t: Throwable) {
                            container.suppressNextBackgroundLock = false
                            container.externalPlaybackManager.cleanupAllTempFiles()
                            externalPlaybackState = ExternalPlaybackUiState.Error(
                                item = item,
                                title = "Player Launch Failed",
                                message = t.message ?: "The external player could not open this video.",
                                canFallbackToInternal = true
                            )
                        }
                    }

                    is ExternalPlaybackManager.PreparationResult.Error -> {
                        externalPlaybackState = ExternalPlaybackUiState.Error(
                            item = item,
                            title = result.title,
                            message = result.message,
                            canFallbackToInternal = result.canUseInternalPlayer
                        )
                    }
                }
            } catch (_: CancellationException) {
                externalPlaybackState = ExternalPlaybackUiState.Idle
            }
        }
    }

    NavHost(
        navController = navController,
        startDestination = RouteVaultHome,
        enterTransition = {
            fadeIn(animationSpec = tween(220)) +
                slideIntoContainer(AnimatedContentTransitionScope.SlideDirection.Start, tween(240))
        },
        exitTransition = { fadeOut(animationSpec = tween(180)) },
        popEnterTransition = { fadeIn(animationSpec = tween(200)) },
        popExitTransition = {
            fadeOut(animationSpec = tween(180)) +
                slideOutOfContainer(AnimatedContentTransitionScope.SlideDirection.End, tween(220))
        }
    ) {
        composable<RouteVaultHome> {
            val viewModel: VaultHomeViewModel = viewModel(
                factory = VaultHomeViewModel.Factory(
                    repository = container.vaultRepository,
                    preferences = container.preferences
                )
            )
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()

            VaultHomeScreen(
                uiState = uiState,
                onSelectTab = viewModel::selectTab,
                onSearchQueryChange = viewModel::onSearchQueryChange,
                onClearSearch = viewModel::clearSearch,
                onSelectSort = viewModel::selectSortOption,
                onToggleViewMode = viewModel::toggleViewMode,
                onOpenImport = { navController.navigate(RouteMediaImport) },
                onOpenMedia = { item ->
                    if (item.mediaType == MediaType.VIDEO) {
                        chooserSortOptionName = uiState.sortOption.name
                        chooserVideoItem = item
                    } else {
                        openInInternalPlayer(item, uiState.sortOption.name)
                    }
                },
                onOpenDetails = viewModel::openDetails,
                onDismissDetails = viewModel::dismissDetails,
                onVerifyDetailsItem = viewModel::verifyDetailsItem,
                onRequestDelete = viewModel::requestDelete,
                onConfirmDelete = viewModel::confirmDelete,
                onDismissDelete = viewModel::dismissDelete,
                onRequestRestore = viewModel::requestRestore,
                onConfirmRestore = viewModel::confirmRestore,
                onDismissRestore = viewModel::dismissRestore,
                onLegacyRestorePermissionResult = { granted ->
                    container.suppressNextBackgroundLock = false
                    viewModel.onLegacyRestorePermissionResult(granted)
                },
                onPrepareSystemDialog = { container.suppressNextBackgroundLock = true },
                onLockVault = onLockVault,
                onOpenSettings = onOpenSettings,
                onClearStatusMessage = viewModel::clearStatusMessage,
                loadThumbnail = viewModel::loadDecryptedThumbnail
            )
        }

        composable<RouteMediaImport> {
            val viewModel: MediaImportViewModel = viewModel(
                factory = MediaImportViewModel.Factory(
                    repository = container.vaultRepository,
                    originalMediaDeleter = container.originalMediaDeleter
                )
            )
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()

            MediaImportScreen(
                uiState = uiState,
                onPrepareSystemDialog = { container.suppressNextBackgroundLock = true },
                onUrisSelected = { uris ->
                    container.suppressNextBackgroundLock = false
                    viewModel.onUrisSelected(uris)
                },
                onToggleItem = viewModel::toggleItemSelected,
                onToggleSelectAll = viewModel::toggleSelectAll,
                onImportSelected = viewModel::importSelected,
                onCancelActiveImport = viewModel::cancelActiveImport,
                onRetryFailed = viewModel::retryFailed,
                onRetryItem = viewModel::retrySingleItem,
                onRetryDeleteOriginals = viewModel::retryDeleteOriginals,
                onConsumeDeletionPrompt = viewModel::consumeDeletionPrompt,
                onSystemDeleteApprovalResult = { approved ->
                    container.suppressNextBackgroundLock = false
                    viewModel.onSystemDeleteApprovalResult(approved)
                },
                onLegacyStoragePermissionResult = { granted ->
                    container.suppressNextBackgroundLock = false
                    viewModel.onLegacyStoragePermissionResult(granted)
                },
                onClose = {
                    container.suppressNextBackgroundLock = false
                    navController.popBackStack()
                }
            )
        }

        composable<RouteMediaViewer>(
            enterTransition = { fadeIn(tween(220)) },
            exitTransition = { fadeOut(tween(180)) }
        ) { backStackEntry ->
            val route: RouteMediaViewer = backStackEntry.toRoute()
            val mediaType = runCatching { MediaType.valueOf(route.mediaTypeName) }
                .getOrDefault(MediaType.PHOTO)
            val sortOption = runCatching { SortOption.valueOf(route.sortOptionName) }
                .getOrDefault(SortOption.DATE)

            val viewModel: VaultViewerViewModel = viewModel(
                factory = VaultViewerViewModel.Factory(
                    repository = container.vaultRepository,
                    initialMediaId = route.initialMediaId,
                    mediaType = mediaType,
                    sortOption = sortOption
                )
            )
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()

            VaultMediaViewerScreen(
                uiState = uiState,
                cryptoManager = container.cryptoManager,
                decodeEncryptedPhoto = viewModel::decodeEncryptedPhoto,
                onToggleChrome = viewModel::toggleChrome,
                onToggleFullScreen = viewModel::toggleFullScreen,
                onExitFullScreen = viewModel::exitFullScreenIfActive,
                onSelectSpeed = viewModel::setPlaybackSpeed,
                onOpenDetails = viewModel::openDetails,
                onDismissDetails = viewModel::dismissDetails,
                onVerifyDetailsItem = viewModel::verifyDetailsItem,
                onOpenExternalPlayer = { videoItem ->
                    startExternalPlayback(videoItem)
                },
                onRequestDelete = viewModel::requestDelete,
                onConfirmDelete = viewModel::confirmDelete,
                onDismissDelete = viewModel::dismissDelete,
                onRequestRestore = viewModel::requestRestore,
                onConfirmRestore = viewModel::confirmRestore,
                onDismissRestore = viewModel::dismissRestore,
                onLegacyRestorePermissionResult = { granted ->
                    container.suppressNextBackgroundLock = false
                    viewModel.onLegacyRestorePermissionResult(granted)
                },
                onClearStatusMessage = viewModel::clearStatusMessage,
                onPrepareSystemDialog = { container.suppressNextBackgroundLock = true },
                onBack = {
                    container.suppressNextBackgroundLock = false
                    navController.popBackStack()
                }
            )
        }
    }

    // Immediate native player chooser when user opens a video from gallery
    chooserVideoItem?.let { video ->
        VideoPlayerChooserSheet(
            item = video,
            onPlayInternal = { openInInternalPlayer(video, chooserSortOptionName) },
            onPlayExternal = { startExternalPlayback(video) },
            onDismiss = { chooserVideoItem = null }
        )
    }

    // Real-time streaming decryption progress or error fallback sheet
    ExternalPlaybackStatusSheet(
        state = externalPlaybackState,
        onCancelPreparation = {
            activePrepareJob?.cancel()
            activePrepareJob = null
            externalPlaybackState = ExternalPlaybackUiState.Idle
        },
        onFallbackToInternal = { video ->
            openInInternalPlayer(video, chooserSortOptionName)
        },
        onDismiss = {
            externalPlaybackState = ExternalPlaybackUiState.Idle
        }
    )
}
