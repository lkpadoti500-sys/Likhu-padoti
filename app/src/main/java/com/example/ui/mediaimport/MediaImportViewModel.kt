package com.example.ui.mediaimport

import android.net.Uri
import android.os.Build
import androidx.activity.result.IntentSenderRequest
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.security.OriginalMediaDeleter
import com.example.domain.model.ImportItemStatus
import com.example.domain.model.MediaType
import com.example.domain.model.PendingImportItem
import com.example.domain.repository.VaultRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface PendingDeletionPrompt {
    data class SystemApproval(
        val intentSenderRequest: IntentSenderRequest,
        val targets: List<OriginalMediaDeleter.DeleteTarget>
    ) : PendingDeletionPrompt

    data class LegacyStoragePermission(
        val targets: List<OriginalMediaDeleter.DeleteTarget>
    ) : PendingDeletionPrompt
}

data class MediaImportUiState(
    val items: List<PendingImportItem> = emptyList(),
    val isInspecting: Boolean = false,
    val isProcessing: Boolean = false,
    val isFinished: Boolean = false,
    val activeFileName: String = "",
    val overallProgress: Float = 0f,
    val completedCount: Int = 0,
    val failedCount: Int = 0,
    val deletedOriginalCount: Int = 0,
    val keptOriginalCount: Int = 0,
    val totalTargetCount: Int = 0,
    val statusBanner: String? = null,
    val errorMessage: String? = null,
    val pendingDeletionPrompt: PendingDeletionPrompt? = null
) {
    val selectedCount: Int get() = items.count { it.selected }
    val selectedPhotoCount: Int get() = items.count { it.selected && it.mediaType == MediaType.PHOTO }
    val selectedVideoCount: Int get() = items.count { it.selected && it.mediaType == MediaType.VIDEO }
    val totalSelectedBytes: Long get() = items.filter { it.selected }.sumOf { it.sizeBytes }
    val hasFailedItems: Boolean get() = items.any { it.status == ImportItemStatus.FAILED }
    val hasKeptOriginals: Boolean
        get() = items.any { it.status == ImportItemStatus.ENCRYPTED_ORIGINAL_KEPT && it.vaultMediaId != null }
}

class MediaImportViewModel(
    private val repository: VaultRepository,
    private val originalMediaDeleter: OriginalMediaDeleter
) : ViewModel() {

    private val _uiState = MutableStateFlow(MediaImportUiState())
    val uiState: StateFlow<MediaImportUiState> = _uiState.asStateFlow()

    private var importJob: Job? = null
    private var activeDeleteTargets: List<OriginalMediaDeleter.DeleteTarget> = emptyList()
    private var remainingApi29Targets: List<OriginalMediaDeleter.DeleteTarget> = emptyList()
    private var allBatchDeleteTargets: List<OriginalMediaDeleter.DeleteTarget> = emptyList()
    private var accumulatedDeletedUris: MutableSet<Uri> = mutableSetOf()

    fun onUrisSelected(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isInspecting = true, errorMessage = null, isFinished = false) }
            val inspected = repository.inspectSelectedUris(uris)
            val rejectedCount = uris.size - inspected.size
            _uiState.update { current ->
                val existingUris = current.items.map { it.uri }.toSet()
                val newOnes = inspected.filter { it.uri !in existingUris }
                val duplicateCount = inspected.size - newOnes.size
                val message = when {
                    inspected.isEmpty() ->
                        "Only supported photos and videos can be imported. Audio and documents are blocked."
                    rejectedCount > 0 && duplicateCount > 0 ->
                        "$rejectedCount unsupported and $duplicateCount duplicate item(s) skipped."
                    rejectedCount > 0 ->
                        "$rejectedCount unsupported file(s) skipped. Only photos and videos are allowed."
                    duplicateCount > 0 ->
                        "$duplicateCount duplicate item(s) already in queue skipped."
                    else -> null
                }
                current.copy(
                    items = current.items + newOnes,
                    isInspecting = false,
                    errorMessage = message
                )
            }
        }
    }

    fun toggleItemSelected(uri: Uri) {
        if (_uiState.value.isProcessing || _uiState.value.isFinished) return
        _uiState.update { state ->
            state.copy(
                items = state.items.map { item ->
                    if (item.uri == uri && !item.status.isTerminalSuccess) {
                        item.copy(selected = !item.selected)
                    } else item
                }
            )
        }
    }

    fun toggleSelectAll() {
        if (_uiState.value.isProcessing || _uiState.value.isFinished) return
        _uiState.update { state ->
            val selectable = state.items.filterNot { it.status.isTerminalSuccess }
            val allSelected = selectable.isNotEmpty() && selectable.all { it.selected }
            state.copy(
                items = state.items.map { item ->
                    if (item.status.isTerminalSuccess) item else item.copy(selected = !allSelected)
                }
            )
        }
    }

    fun importSelected() {
        val candidates = _uiState.value.items.filter { it.selected && !it.status.isTerminalSuccess }
        if (candidates.isEmpty() || _uiState.value.isProcessing) return
        startImportBatch(candidates)
    }

    fun retryFailed() {
        val failed = _uiState.value.items.filter { it.status == ImportItemStatus.FAILED }
        if (failed.isEmpty() || _uiState.value.isProcessing) return
        startImportBatch(failed.map { it.copy(selected = true) })
    }

    fun retrySingleItem(uri: Uri) {
        if (_uiState.value.isProcessing) return
        val target = _uiState.value.items.find { it.uri == uri && it.status == ImportItemStatus.FAILED }
            ?: return
        startImportBatch(listOf(target.copy(selected = true)))
    }

    fun retryDeleteOriginals() {
        if (_uiState.value.isProcessing) return
        val targets = _uiState.value.items.mapNotNull { item ->
            val mediaId = item.vaultMediaId
            if (item.status == ImportItemStatus.ENCRYPTED_ORIGINAL_KEPT && mediaId != null) {
                OriginalMediaDeleter.DeleteTarget(
                    originalUri = item.uri,
                    mediaType = item.mediaType,
                    vaultMediaId = mediaId
                )
            } else null
        }
        if (targets.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isProcessing = true, statusBanner = "Requesting system permission to delete originals…") }
            prepareAndTriggerDeletion(targets)
        }
    }

    fun cancelActiveImport() {
        val job = importJob ?: return
        if (!job.isActive) return
        job.cancel()
        _uiState.update { state ->
            state.copy(
                isProcessing = false,
                statusBanner = "Import cancelled. Originals were preserved.",
                items = state.items.map { item ->
                    if (item.status == ImportItemStatus.IMPORTING ||
                        item.status == ImportItemStatus.ENCRYPTING ||
                        item.status == ImportItemStatus.VERIFYING
                    ) {
                        item.copy(
                            status = ImportItemStatus.FAILED,
                            progress = 0f,
                            errorMessage = "Cancelled by user. Original preserved."
                        )
                    } else item
                }
            )
        }
    }

    private fun startImportBatch(batch: List<PendingImportItem>) {
        val targetUris = batch.map { it.uri }.toSet()

        _uiState.update { state ->
            state.copy(
                isProcessing = true,
                isFinished = false,
                totalTargetCount = batch.size,
                activeFileName = batch.first().displayName,
                overallProgress = 0f,
                statusBanner = null,
                errorMessage = null,
                items = state.items.map { item ->
                    if (item.uri in targetUris) {
                        item.copy(
                            status = ImportItemStatus.WAITING,
                            progress = 0f,
                            bytesProcessed = 0L,
                            errorMessage = null
                        )
                    } else item
                }
            )
        }

        importJob = viewModelScope.launch {
            val verifiedTargets = mutableListOf<OriginalMediaDeleter.DeleteTarget>()
            val totalFiles = batch.size

            try {
                for ((index, candidate) in batch.withIndex()) {
                    if (!isActive) throw CancellationException("Import cancelled")

                    _uiState.update { it.copy(activeFileName = candidate.displayName) }

                    val result = repository.importAndVerifySingleItem(
                        item = candidate,
                        isCancelled = { !isActive },
                        onProgress = { status, fileProgress, bytesWritten ->
                            val overall = ((index + fileProgress) / totalFiles.toFloat())
                                .coerceIn(0f, 1f)
                            updateItemAndOverall(
                                uri = candidate.uri,
                                status = status,
                                progress = fileProgress,
                                bytesProcessed = bytesWritten,
                                overallProgress = overall
                            )
                        }
                    )

                    result.fold(
                        onSuccess = { record ->
                            verifiedTargets.add(
                                OriginalMediaDeleter.DeleteTarget(
                                    originalUri = candidate.uri,
                                    mediaType = candidate.mediaType,
                                    vaultMediaId = record.vaultMediaId
                                )
                            )
                            _uiState.update { state ->
                                state.copy(
                                    items = state.items.map { item ->
                                        if (item.uri == candidate.uri) {
                                            item.copy(
                                                status = ImportItemStatus.WAITING_DELETION_APPROVAL,
                                                progress = 0.96f,
                                                bytesProcessed = record.plaintextBytes,
                                                vaultMediaId = record.vaultMediaId,
                                                integritySha256 = record.sha256Hex,
                                                sizeBytes = record.plaintextBytes,
                                                errorMessage = null
                                            )
                                        } else item
                                    }
                                )
                            }
                        },
                        onFailure = { error ->
                            _uiState.update { state ->
                                state.copy(
                                    items = state.items.map { item ->
                                        if (item.uri == candidate.uri) {
                                            item.copy(
                                                status = ImportItemStatus.FAILED,
                                                progress = 0f,
                                                errorMessage = error.message
                                                    ?: "Encryption failed. Original preserved."
                                            )
                                        } else item
                                    }
                                )
                            }
                        }
                    )
                }

                // After ALL items in the batch are encrypted & verified, request deletion approval.
                if (verifiedTargets.isNotEmpty()) {
                    prepareAndTriggerDeletion(verifiedTargets)
                } else {
                    finalizeBatchSummary("No files were encrypted. Originals were preserved.")
                }
            } catch (_: CancellationException) {
                // Any files already verified before cancellation stay safely in the vault;
                // never delete originals automatically during a cancelled batch.
                if (verifiedTargets.isNotEmpty()) {
                    applyDeletionOutcome(
                        targets = verifiedTargets,
                        deletedUris = emptySet(),
                        keptMessage = "Import cancelled. ${verifiedTargets.size} encrypted (originals preserved)."
                    )
                } else {
                    _uiState.update {
                        it.copy(statusBanner = "Import cancelled. Originals were preserved.")
                    }
                    recomputeCounts(isFinished = false, isProcessing = false)
                }
            }
        }
    }

    private suspend fun prepareAndTriggerDeletion(
        targets: List<OriginalMediaDeleter.DeleteTarget>,
        isContinuation: Boolean = false
    ) {
        if (!isContinuation) {
            allBatchDeleteTargets = targets
            accumulatedDeletedUris = mutableSetOf()
            remainingApi29Targets = emptyList()
        }
        val preparation = withContext(Dispatchers.IO) {
            originalMediaDeleter.prepareDeletion(targets)
        }
        when (preparation) {
            is OriginalMediaDeleter.DeletePreparationResult.RequiresUserApproval -> {
                activeDeleteTargets = preparation.targets
                if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
                    val approvedSet = preparation.targets.map { it.originalUri }.toSet()
                    remainingApi29Targets = targets.filter { it.originalUri !in approvedSet }
                }
                _uiState.update {
                    it.copy(
                        pendingDeletionPrompt = PendingDeletionPrompt.SystemApproval(
                            intentSenderRequest = preparation.intentSenderRequest,
                            targets = preparation.targets
                        ),
                        statusBanner = "Waiting for system approval to delete original media…"
                    )
                }
            }

            is OriginalMediaDeleter.DeletePreparationResult.RequiresLegacyPermission -> {
                activeDeleteTargets = preparation.targets
                _uiState.update {
                    it.copy(
                        pendingDeletionPrompt = PendingDeletionPrompt.LegacyStoragePermission(
                            targets = preparation.targets
                        ),
                        statusBanner = "Storage permission required to delete originals (Android 9 and lower)."
                    )
                }
            }

            is OriginalMediaDeleter.DeletePreparationResult.Executed -> {
                applyDeletionOutcome(
                    targets = targets,
                    deletedUris = preparation.deletedUris,
                    keptMessage = "Encrypted Successfully - Original Not Deleted"
                )
            }

            is OriginalMediaDeleter.DeletePreparationResult.Unavailable -> {
                applyDeletionOutcome(
                    targets = targets,
                    deletedUris = emptySet(),
                    keptMessage = preparation.reason
                )
            }
        }
    }

    fun consumeDeletionPrompt() {
        _uiState.update { it.copy(pendingDeletionPrompt = null) }
    }

    /**
     * Called when the system delete confirmation dialog returns (API 30+ createDeleteRequest or
     * API 29 RecoverableSecurityException). Always verifies deletion against MediaStore afterward.
     */
    fun onSystemDeleteApprovalResult(approved: Boolean) {
        val targets = activeDeleteTargets
        activeDeleteTargets = emptyList()
        if (targets.isEmpty()) {
            recomputeCounts(isFinished = true, isProcessing = false)
            return
        }

        viewModelScope.launch {
            if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
                if (approved) {
                    val (deletedUris, _) = withContext(Dispatchers.IO) {
                        originalMediaDeleter.executePostApprovalDeleteOnApi29(targets)
                    }
                    accumulatedDeletedUris.addAll(deletedUris)
                }
                val nextQueue = remainingApi29Targets
                remainingApi29Targets = emptyList()
                if (nextQueue.isNotEmpty()) {
                    prepareAndTriggerDeletion(nextQueue, isContinuation = true)
                    return@launch
                }
                val finalTargets = allBatchDeleteTargets.ifEmpty { targets }
                val finalDeleted = accumulatedDeletedUris.toSet()
                allBatchDeleteTargets = emptyList()
                accumulatedDeletedUris = mutableSetOf()
                applyDeletionOutcome(
                    targets = finalTargets,
                    deletedUris = finalDeleted,
                    keptMessage = if (finalDeleted.size == finalTargets.size) {
                        "Original deleted and vault copy verified."
                    } else {
                        "Encrypted Successfully - Original Not Deleted"
                    }
                )
                return@launch
            }

            if (!approved) {
                allBatchDeleteTargets = emptyList()
                applyDeletionOutcome(
                    targets = targets,
                    deletedUris = emptySet(),
                    keptMessage = "Encrypted Successfully - Original Not Deleted"
                )
                return@launch
            }

            val (deletedUris, stillPresentUris) = withContext(Dispatchers.IO) {
                originalMediaDeleter.verifyDeleted(targets, userApproved = true)
            }
            allBatchDeleteTargets = emptyList()
            applyDeletionOutcome(
                targets = targets,
                deletedUris = deletedUris,
                keptMessage = if (stillPresentUris.isNotEmpty()) {
                    "Encrypted Successfully - Original Not Deleted"
                } else {
                    "Original deleted and vault copy verified."
                }
            )
        }
    }

    fun onLegacyStoragePermissionResult(granted: Boolean) {
        val targets = activeDeleteTargets
        activeDeleteTargets = emptyList()
        if (targets.isEmpty()) {
            recomputeCounts(isFinished = true, isProcessing = false)
            return
        }
        viewModelScope.launch {
            if (!granted) {
                applyDeletionOutcome(
                    targets = targets,
                    deletedUris = emptySet(),
                    keptMessage = "Encrypted Successfully - Original Not Deleted"
                )
                return@launch
            }
            val result = withContext(Dispatchers.IO) {
                originalMediaDeleter.prepareDeletion(targets)
            }
            when (result) {
                is OriginalMediaDeleter.DeletePreparationResult.Executed -> {
                    applyDeletionOutcome(
                        targets = targets,
                        deletedUris = result.deletedUris,
                        keptMessage = "Encrypted Successfully - Original Not Deleted"
                    )
                }
                else -> {
                    applyDeletionOutcome(
                        targets = targets,
                        deletedUris = emptySet(),
                        keptMessage = "Encrypted Successfully - Original Not Deleted"
                    )
                }
            }
        }
    }

    private suspend fun applyDeletionOutcome(
        targets: List<OriginalMediaDeleter.DeleteTarget>,
        deletedUris: Set<Uri>,
        keptMessage: String
    ) {
        val deletedIds = targets.filter { it.originalUri in deletedUris }.map { it.vaultMediaId }
        val keptIds = targets.filter { it.originalUri !in deletedUris }.map { it.vaultMediaId }

        if (deletedIds.isNotEmpty()) {
            repository.markOriginalDeletionStatus(
                vaultMediaIds = deletedIds,
                originalDeleted = true,
                finalStatus = ImportItemStatus.ORIGINAL_DELETED
            )
        }
        if (keptIds.isNotEmpty()) {
            repository.markOriginalDeletionStatus(
                vaultMediaIds = keptIds,
                originalDeleted = false,
                finalStatus = ImportItemStatus.ENCRYPTED_ORIGINAL_KEPT
            )
        }

        _uiState.update { state ->
            state.copy(
                items = state.items.map { item ->
                    val matching = targets.find { it.originalUri == item.uri }
                    if (matching != null) {
                        val wasDeleted = item.uri in deletedUris
                        item.copy(
                            status = if (wasDeleted) {
                                ImportItemStatus.ORIGINAL_DELETED
                            } else {
                                ImportItemStatus.ENCRYPTED_ORIGINAL_KEPT
                            },
                            progress = 1f,
                            originalDeleted = wasDeleted
                        )
                    } else item
                }
            )
        }

        val banner = when {
            keptMessage.startsWith("Import cancelled", ignoreCase = true) -> keptMessage
            keptMessage.contains("cloud-only", ignoreCase = true) ||
                keptMessage.contains("restricted URI", ignoreCase = true) -> keptMessage
            keptIds.isNotEmpty() && deletedIds.isEmpty() ->
                "Encrypted Successfully - Original Not Deleted"
            keptIds.isNotEmpty() ->
                "${deletedIds.size} original(s) deleted · ${keptIds.size} encrypted (original not deleted)"
            else -> keptMessage
        }
        finalizeBatchSummary(banner)
    }

    private fun finalizeBatchSummary(banner: String) {
        _uiState.update { it.copy(statusBanner = banner, overallProgress = 1f) }
        recomputeCounts(isFinished = true, isProcessing = false)
    }

    private fun updateItemAndOverall(
        uri: Uri,
        status: ImportItemStatus,
        progress: Float,
        bytesProcessed: Long,
        overallProgress: Float
    ) {
        _uiState.update { state ->
            val target = state.items.find { it.uri == uri } ?: return@update state
            if (target.status == status && kotlin.math.abs(target.progress - progress) < 0.005f) {
                return@update state
            }
            state.copy(
                overallProgress = overallProgress,
                items = state.items.map { item ->
                    if (item.uri == uri) {
                        item.copy(
                            status = status,
                            progress = progress,
                            bytesProcessed = bytesProcessed
                        )
                    } else item
                }
            )
        }
    }

    private fun recomputeCounts(isFinished: Boolean, isProcessing: Boolean) {
        _uiState.update { state ->
            state.copy(
                isFinished = isFinished,
                isProcessing = isProcessing,
                completedCount = state.items.count { it.status.isTerminalSuccess },
                failedCount = state.items.count { it.status == ImportItemStatus.FAILED },
                deletedOriginalCount = state.items.count { it.status == ImportItemStatus.ORIGINAL_DELETED },
                keptOriginalCount = state.items.count { it.status == ImportItemStatus.ENCRYPTED_ORIGINAL_KEPT }
            )
        }
    }

    class Factory(
        private val repository: VaultRepository,
        private val originalMediaDeleter: OriginalMediaDeleter
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return MediaImportViewModel(repository, originalMediaDeleter) as T
        }
    }
}
