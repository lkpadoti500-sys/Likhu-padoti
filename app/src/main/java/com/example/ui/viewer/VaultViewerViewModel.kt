package com.example.ui.viewer

import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.security.MediaRestorer
import com.example.data.security.VaultImageDecoder
import com.example.domain.model.MediaType
import com.example.domain.model.SortOption
import com.example.domain.model.VaultMediaItem
import com.example.domain.repository.VaultRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class VaultViewerRestoreState(
    val item: VaultMediaItem,
    val isRestoring: Boolean = false,
    val needsLegacyPermission: Boolean = false,
    val lastRemoveFromVault: Boolean = true
)

data class VaultViewerUiState(
    val isLoading: Boolean = true,
    val items: List<VaultMediaItem> = emptyList(),
    val initialIndex: Int = 0,
    val itemToDelete: VaultMediaItem? = null,
    val restoreState: VaultViewerRestoreState? = null,
    val detailsItem: VaultMediaItem? = null,
    val isVerifyingIntegrity: Boolean = false,
    val verificationMessage: String? = null,
    val statusMessage: String? = null,
    val playbackSpeed: Float = 1.0f,
    val isFullScreen: Boolean = false,
    val showChrome: Boolean = true,
    val shouldClose: Boolean = false
)

class VaultViewerViewModel(
    private val repository: VaultRepository,
    private val initialMediaId: Long,
    private val mediaType: MediaType,
    private val sortOption: SortOption
) : ViewModel() {

    private val _uiState = MutableStateFlow(VaultViewerUiState())
    val uiState: StateFlow<VaultViewerUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            val loaded = repository.observeMedia(mediaType, "", sortOption).first()
            val index = loaded.indexOfFirst { it.id == initialMediaId }.coerceAtLeast(0)
            _uiState.update {
                it.copy(
                    isLoading = false,
                    items = loaded,
                    initialIndex = index,
                    shouldClose = loaded.isEmpty()
                )
            }
        }
    }

    suspend fun decodeEncryptedPhoto(item: VaultMediaItem): Bitmap? = withContext(Dispatchers.IO) {
        val rawBytes = repository.getDecryptedMediaBytes(item) ?: return@withContext null
        try {
            VaultImageDecoder.decodeSampledBitmap(rawBytes, maxDimensionPx = 2560)
        } finally {
            rawBytes.fill(0)
        }
    }

    fun toggleChrome() {
        _uiState.update { it.copy(showChrome = !it.showChrome) }
    }

    fun toggleFullScreen() {
        _uiState.update {
            val nextFull = !it.isFullScreen
            it.copy(isFullScreen = nextFull, showChrome = !nextFull)
        }
    }

    fun exitFullScreenIfActive() {
        _uiState.update {
            if (it.isFullScreen) it.copy(isFullScreen = false, showChrome = true) else it
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        _uiState.update { it.copy(playbackSpeed = speed.coerceIn(0.25f, 2.0f)) }
    }

    fun openDetails(item: VaultMediaItem) {
        _uiState.update {
            it.copy(detailsItem = item, isVerifyingIntegrity = false, verificationMessage = null)
        }
    }

    fun dismissDetails() {
        _uiState.update {
            it.copy(detailsItem = null, isVerifyingIntegrity = false, verificationMessage = null)
        }
    }

    fun verifyDetailsItem() {
        val current = _uiState.value.detailsItem ?: return
        _uiState.update { it.copy(isVerifyingIntegrity = true, verificationMessage = null) }
        viewModelScope.launch {
            val result = repository.verifyStoredItemIntegrity(current)
            val ok = result.getOrDefault(false)
            val msg = result.fold(
                onSuccess = { passed ->
                    if (passed) "Integrity check passed (AES-256-GCM & SHA-256 verified)"
                    else "Integrity verification failed"
                },
                onFailure = { error ->
                    "Integrity check failed: ${error.message ?: "corrupted data"}"
                }
            )
            _uiState.update {
                it.copy(
                    detailsItem = it.detailsItem?.copy(isVerified = ok),
                    isVerifyingIntegrity = false,
                    verificationMessage = msg
                )
            }
        }
    }

    fun requestRestore(item: VaultMediaItem) {
        _uiState.update { it.copy(restoreState = VaultViewerRestoreState(item = item)) }
    }

    fun dismissRestore() {
        if (_uiState.value.restoreState?.isRestoring == true) return
        _uiState.update { it.copy(restoreState = null) }
    }

    fun confirmRestore(removeFromVault: Boolean) {
        val active = _uiState.value.restoreState ?: return
        if (active.isRestoring) return
        _uiState.update {
            it.copy(
                restoreState = active.copy(
                    isRestoring = true,
                    needsLegacyPermission = false,
                    lastRemoveFromVault = removeFromVault
                )
            )
        }
        viewModelScope.launch {
            when (val result = repository.restoreMedia(active.item, removeFromVault)) {
                is MediaRestorer.RestoreResult.Success -> {
                    _uiState.update { state ->
                        val remaining = if (removeFromVault) {
                            state.items.filterNot { it.id == active.item.id }
                        } else state.items
                        state.copy(
                            restoreState = null,
                            items = remaining,
                            shouldClose = remaining.isEmpty(),
                            statusMessage = "Restored ${result.restoredFileName} → ${result.restoredRelativePath}"
                        )
                    }
                }

                is MediaRestorer.RestoreResult.RequiresLegacyPermission -> {
                    _uiState.update {
                        it.copy(
                            restoreState = active.copy(
                                isRestoring = false,
                                needsLegacyPermission = true,
                                lastRemoveFromVault = removeFromVault
                            )
                        )
                    }
                }

                is MediaRestorer.RestoreResult.Failure -> {
                    _uiState.update {
                        it.copy(
                            restoreState = null,
                            statusMessage = "Restore failed: ${result.message}"
                        )
                    }
                }
            }
        }
    }

    fun onLegacyRestorePermissionResult(granted: Boolean) {
        val active = _uiState.value.restoreState ?: return
        if (!granted) {
            _uiState.update {
                it.copy(
                    restoreState = null,
                    statusMessage = "Storage permission required to restore on Android 9 and lower."
                )
            }
            return
        }
        _uiState.update { it.copy(restoreState = active.copy(needsLegacyPermission = false)) }
        confirmRestore(active.lastRemoveFromVault)
    }

    fun clearStatusMessage() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    fun requestDelete(item: VaultMediaItem) {
        _uiState.update { it.copy(itemToDelete = item) }
    }

    fun dismissDelete() {
        _uiState.update { it.copy(itemToDelete = null) }
    }

    fun confirmDelete() {
        val target = _uiState.value.itemToDelete ?: return
        _uiState.update { it.copy(itemToDelete = null) }
        viewModelScope.launch {
            repository.deleteMedia(target)
            _uiState.update { state ->
                val remaining = state.items.filterNot { it.id == target.id }
                state.copy(
                    items = remaining,
                    shouldClose = remaining.isEmpty()
                )
            }
        }
    }

    class Factory(
        private val repository: VaultRepository,
        private val initialMediaId: Long,
        private val mediaType: MediaType,
        private val sortOption: SortOption
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return VaultViewerViewModel(repository, initialMediaId, mediaType, sortOption) as T
        }
    }
}
