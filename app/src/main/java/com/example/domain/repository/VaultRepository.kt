package com.example.domain.repository

import android.net.Uri
import com.example.domain.model.ImportItemStatus
import com.example.domain.model.MediaType
import com.example.domain.model.PendingImportItem
import com.example.domain.model.SortOption
import com.example.domain.model.VaultMediaItem
import com.example.domain.model.VaultStats
import kotlinx.coroutines.flow.Flow

data class VerifiedImportRecord(
    val vaultMediaId: Long,
    val encryptedBytes: Long,
    val plaintextBytes: Long,
    val sha256Hex: String
)

interface VaultRepository {
    fun observeMedia(
        mediaType: MediaType,
        query: String,
        sortOption: SortOption
    ): Flow<List<VaultMediaItem>>

    fun observeAllMedia(sortOption: SortOption): Flow<List<VaultMediaItem>>

    fun observeStats(): Flow<VaultStats>

    suspend fun getMediaById(id: Long): VaultMediaItem?

    suspend fun inspectSelectedUris(uris: List<Uri>): List<PendingImportItem>

    suspend fun importAndVerifySingleItem(
        item: PendingImportItem,
        isCancelled: () -> Boolean,
        onProgress: (status: ImportItemStatus, progress: Float, bytesProcessed: Long) -> Unit
    ): Result<VerifiedImportRecord>

    suspend fun markOriginalDeletionStatus(
        vaultMediaIds: List<Long>,
        originalDeleted: Boolean,
        finalStatus: ImportItemStatus
    )

    suspend fun verifyStoredItemIntegrity(item: VaultMediaItem): Result<Boolean>

    suspend fun deleteMedia(item: VaultMediaItem): Result<Unit>

    suspend fun restoreMedia(
        item: VaultMediaItem,
        removeFromVault: Boolean
    ): com.example.data.security.MediaRestorer.RestoreResult

    suspend fun getDecryptedThumbnail(item: VaultMediaItem): ByteArray?

    suspend fun getDecryptedMediaBytes(item: VaultMediaItem): ByteArray?

    fun clearMemoryCaches()

    suspend fun eraseAllVaultData()
}
