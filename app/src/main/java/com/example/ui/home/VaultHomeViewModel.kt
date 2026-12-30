package com.example.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.local.prefs.VaultPreferences
import com.example.data.security.MediaRestorer
import com.example.domain.model.MediaType
import com.example.domain.model.SortOption
import com.example.domain.model.VaultMediaItem
import com.example.domain.model.VaultStats
import com.example.domain.model.ViewMode
import com.example.domain.repository.VaultRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class RestoreDialogState(
    val item: VaultMediaItem,
    val isRestoring: Boolean = false,
    val needsLegacyPermission: Boolean = false,
    val lastRemoveFromVault: Boolean = true
)

data class VaultHomeUiState(
    val selectedTab: MediaType = MediaType.PHOTO,
    val searchQuery: String = "",
    val sortOption: SortOption = SortOption.DATE,
    val viewMode: ViewMode = ViewMode.GRID,
    val items: List<VaultMediaItem> = emptyList(),
    val stats: VaultStats = VaultStats(),
    val itemToDelete: VaultMediaItem? = null,
    val restoreState: RestoreDialogState? = null,
    val detailsItem: VaultMediaItem? = null,
    val isVerifyingIntegrity: Boolean = false,
    val verificationMessage: String? = null,
    val statusMessage: String? = null
)

@OptIn(ExperimentalCoroutinesApi::class)
class VaultHomeViewModel(
    private val repository: VaultRepository,
    private val preferences: VaultPreferences
) : ViewModel() {

    private val selectedTabFlow = MutableStateFlow(MediaType.PHOTO)
    private val searchQueryFlow = MutableStateFlow("")
    private val itemToDeleteFlow = MutableStateFlow<VaultMediaItem?>(null)
    private val restoreStateFlow = MutableStateFlow<RestoreDialogState?>(null)
    private val detailsStateFlow = MutableStateFlow<Triple<VaultMediaItem?, Boolean, String?>>(
        Triple(null, false, null)
    )
    private val statusMessageFlow = MutableStateFlow<String?>(null)

    private val mediaItemsFlow = combine(
        selectedTabFlow,
        searchQueryFlow,
        preferences.settingsFlow
    ) { tab, query, settings ->
        Triple(tab, query, settings.sortOption)
    }.flatMapLatest { (tab, query, sort) ->
        repository.observeMedia(tab, query, sort)
    }

    val uiState: StateFlow<VaultHomeUiState> = combine(
        combine(selectedTabFlow, searchQueryFlow, preferences.settingsFlow) { tab, query, settings ->
            Triple(tab, query, settings)
        },
        mediaItemsFlow,
        repository.observeStats(),
        combine(itemToDeleteFlow, restoreStateFlow) { del, res -> del to res },
        combine(detailsStateFlow, statusMessageFlow) { d, s -> d to s }
    ) { (tab, query, settings), items, stats, (pendingDelete, restoreState), (detailsTuple, message) ->
        VaultHomeUiState(
            selectedTab = tab,
            searchQuery = query,
            sortOption = settings.sortOption,
            viewMode = settings.viewMode,
            items = items,
            stats = stats,
            itemToDelete = pendingDelete,
            restoreState = restoreState,
            detailsItem = detailsTuple.first,
            isVerifyingIntegrity = detailsTuple.second,
            verificationMessage = detailsTuple.third,
            statusMessage = message
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = VaultHomeUiState()
    )

    fun selectTab(mediaType: MediaType) {
        selectedTabFlow.value = mediaType
    }

    fun onSearchQueryChange(query: String) {
        searchQueryFlow.value = query
    }

    fun clearSearch() {
        searchQueryFlow.value = ""
    }

    fun selectSortOption(sortOption: SortOption) {
        viewModelScope.launch { preferences.setSortOption(sortOption) }
    }

    fun toggleViewMode() {
        val next = if (uiState.value.viewMode == ViewMode.GRID) ViewMode.LIST else ViewMode.GRID
        viewModelScope.launch { preferences.setViewMode(next) }
    }

    fun openDetails(item: VaultMediaItem) {
        detailsStateFlow.value = Triple(item, false, null)
    }

    fun dismissDetails() {
        detailsStateFlow.value = Triple(null, false, null)
    }

    fun verifyDetailsItem() {
        val current = detailsStateFlow.value.first ?: return
        detailsStateFlow.value = Triple(current, true, null)
        viewModelScope.launch {
            val result = repository.verifyStoredItemIntegrity(current)
            val ok = result.getOrDefault(false)
            val updatedItem = current.copy(isVerified = ok)
            val msg = result.fold(
                onSuccess = { passed ->
                    if (passed) "Integrity check passed (AES-256-GCM & SHA-256 verified)"
                    else "Integrity verification failed"
                },
                onFailure = { error ->
                    "Integrity check failed: ${error.message ?: "corrupted data"}"
                }
            )
            detailsStateFlow.value = Triple(updatedItem, false, msg)
        }
    }

    fun requestRestore(item: VaultMediaItem) {
        restoreStateFlow.value = RestoreDialogState(item = item)
    }

    fun dismissRestore() {
        if (restoreStateFlow.value?.isRestoring == true) return
        restoreStateFlow.value = null
    }

    fun confirmRestore(removeFromVault: Boolean) {
        val active = restoreStateFlow.value ?: return
        if (active.isRestoring) return
        restoreStateFlow.value = active.copy(
            isRestoring = true,
            needsLegacyPermission = false,
            lastRemoveFromVault = removeFromVault
        )
        viewModelScope.launch {
            when (val result = repository.restoreMedia(active.item, removeFromVault)) {
                is MediaRestorer.RestoreResult.Success -> {
                    restoreStateFlow.value = null
                    val suffix = if (removeFromVault) " (removed from vault)" else " (kept in vault)"
                    statusMessageFlow.value =
                        "Restored ${result.restoredFileName} → ${result.restoredRelativePath}$suffix"
                }

                is MediaRestorer.RestoreResult.RequiresLegacyPermission -> {
                    restoreStateFlow.value = active.copy(
                        isRestoring = false,
                        needsLegacyPermission = true,
                        lastRemoveFromVault = removeFromVault
                    )
                }

                is MediaRestorer.RestoreResult.Failure -> {
                    restoreStateFlow.value = null
                    statusMessageFlow.value = "Restore failed: ${result.message}"
                }
            }
        }
    }

    fun onLegacyRestorePermissionResult(granted: Boolean) {
        val active = restoreStateFlow.value ?: return
        if (!granted) {
            restoreStateFlow.value = null
            statusMessageFlow.value = "Storage permission required to restore on Android 9 and lower."
            return
        }
        restoreStateFlow.value = active.copy(needsLegacyPermission = false)
        confirmRestore(active.lastRemoveFromVault)
    }

    fun requestDelete(item: VaultMediaItem) {
        itemToDeleteFlow.value = item
    }

    fun dismissDelete() {
        itemToDeleteFlow.value = null
    }

    fun confirmDelete() {
        val target = itemToDeleteFlow.value ?: return
        itemToDeleteFlow.value = null
        viewModelScope.launch {
            val result = repository.deleteMedia(target)
            statusMessageFlow.value = if (result.isSuccess) {
                "Deleted ${target.displayName}"
            } else {
                "Failed to delete item"
            }
        }
    }

    fun clearStatusMessage() {
        statusMessageFlow.value = null
    }

    suspend fun loadDecryptedThumbnail(item: VaultMediaItem): ByteArray? =
        repository.getDecryptedThumbnail(item)

    class Factory(
        private val repository: VaultRepository,
        private val preferences: VaultPreferences
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return VaultHomeViewModel(repository, preferences) as T
        }
    }
}
