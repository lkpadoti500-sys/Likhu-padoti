package com.example.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.example.data.local.entity.VaultMediaEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface VaultMediaDao {

    @Query("SELECT * FROM vault_media ORDER BY date_added_ms DESC")
    fun observeAllByDate(): Flow<List<VaultMediaEntity>>

    @Query("SELECT * FROM vault_media ORDER BY display_name COLLATE NOCASE ASC")
    fun observeAllByName(): Flow<List<VaultMediaEntity>>

    @Query("SELECT * FROM vault_media ORDER BY size_bytes DESC")
    fun observeAllBySize(): Flow<List<VaultMediaEntity>>

    @Query(
        """
        SELECT * FROM vault_media
        WHERE media_type = :mediaType
          AND (:query = '' OR display_name LIKE '%' || :query || '%' COLLATE NOCASE)
        ORDER BY date_added_ms DESC
        """
    )
    fun observeByTypeSortedDate(mediaType: String, query: String): Flow<List<VaultMediaEntity>>

    @Query(
        """
        SELECT * FROM vault_media
        WHERE media_type = :mediaType
          AND (:query = '' OR display_name LIKE '%' || :query || '%' COLLATE NOCASE)
        ORDER BY display_name COLLATE NOCASE ASC
        """
    )
    fun observeByTypeSortedName(mediaType: String, query: String): Flow<List<VaultMediaEntity>>

    @Query(
        """
        SELECT * FROM vault_media
        WHERE media_type = :mediaType
          AND (:query = '' OR display_name LIKE '%' || :query || '%' COLLATE NOCASE)
        ORDER BY size_bytes DESC
        """
    )
    fun observeByTypeSortedSize(mediaType: String, query: String): Flow<List<VaultMediaEntity>>

    @Query("SELECT * FROM vault_media WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): VaultMediaEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: VaultMediaEntity): Long

    @Query(
        """
        UPDATE vault_media
        SET is_verified = :isVerified,
            integrity_sha256 = :sha256Hex,
            import_status = :importStatus
        WHERE id = :id
        """
    )
    suspend fun updateVerificationStatus(
        id: Long,
        isVerified: Boolean,
        sha256Hex: String,
        importStatus: String
    )

    @Query(
        """
        UPDATE vault_media
        SET original_deleted = :originalDeleted,
            import_status = :importStatus
        WHERE id = :id
        """
    )
    suspend fun updateDeletionStatus(
        id: Long,
        originalDeleted: Boolean,
        importStatus: String
    )

    @Transaction
    suspend fun insertAndVerify(entity: VaultMediaEntity): Long {
        return insert(entity)
    }

    @Transaction
    suspend fun updateDeletionBatch(ids: List<Long>, originalDeleted: Boolean, importStatus: String) {
        ids.forEach { id ->
            updateDeletionStatus(id, originalDeleted, importStatus)
        }
    }

    @Query("UPDATE vault_media SET encrypted_thumb_path = :thumbPath WHERE id = :id")
    suspend fun updateThumbPath(id: Long, thumbPath: String)

    @Query("SELECT COUNT(*) FROM vault_media WHERE integrity_sha256 = :sha256Hex AND :sha256Hex != ''")
    suspend fun countBySha256(sha256Hex: String): Int

    @Query("DELETE FROM vault_media WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM vault_media")
    suspend fun deleteAll()
}
