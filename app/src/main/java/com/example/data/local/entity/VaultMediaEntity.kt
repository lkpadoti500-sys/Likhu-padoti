package com.example.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.example.domain.model.ImportItemStatus
import com.example.domain.model.MediaType
import com.example.domain.model.VaultMediaItem

@Entity(
    tableName = "vault_media",
    indices = [
        Index(value = ["media_type", "date_added_ms"]),
        Index(value = ["display_name"]),
        Index(value = ["is_verified"])
    ]
)
data class VaultMediaEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,

    @ColumnInfo(name = "display_name")
    val displayName: String,

    @ColumnInfo(name = "mime_type")
    val mimeType: String,

    @ColumnInfo(name = "media_type")
    val mediaType: String,

    @ColumnInfo(name = "size_bytes")
    val sizeBytes: Long,

    @ColumnInfo(name = "duration_ms")
    val durationMs: Long,

    @ColumnInfo(name = "width")
    val width: Int,

    @ColumnInfo(name = "height")
    val height: Int,

    @ColumnInfo(name = "date_added_ms")
    val dateAddedMs: Long,

    @ColumnInfo(name = "encrypted_file_path")
    val encryptedFilePath: String,

    @ColumnInfo(name = "encrypted_thumb_path")
    val encryptedThumbPath: String,

    @ColumnInfo(name = "encryption_algo", defaultValue = "'AES-256-GCM'")
    val encryptionAlgo: String = "AES-256-GCM",

    @ColumnInfo(name = "key_alias", defaultValue = "'obsidian_vault_master_key_v1'")
    val keyAlias: String = "obsidian_vault_master_key_v1",

    @ColumnInfo(name = "chunk_size_bytes", defaultValue = "262144")
    val chunkSizeBytes: Int = 256 * 1024,

    @ColumnInfo(name = "integrity_sha256", defaultValue = "''")
    val integritySha256: String = "",

    @ColumnInfo(name = "is_verified", defaultValue = "0")
    val isVerified: Boolean = false,

    @ColumnInfo(name = "original_deleted", defaultValue = "0")
    val originalDeleted: Boolean = false,

    @ColumnInfo(name = "import_status", defaultValue = "'COMPLETED'")
    val importStatus: String = ImportItemStatus.COMPLETED.name,

    @ColumnInfo(name = "original_relative_path", defaultValue = "''")
    val originalRelativePath: String = "",

    @ColumnInfo(name = "original_volume_name", defaultValue = "''")
    val originalVolumeName: String = ""
) {
    fun toDomain(): VaultMediaItem = VaultMediaItem(
        id = id,
        displayName = displayName,
        mimeType = mimeType,
        mediaType = MediaType.valueOf(mediaType),
        sizeBytes = sizeBytes,
        durationMs = durationMs,
        width = width,
        height = height,
        dateAddedMs = dateAddedMs,
        encryptedFilePath = encryptedFilePath,
        encryptedThumbPath = encryptedThumbPath,
        encryptionAlgo = encryptionAlgo,
        keyAlias = keyAlias,
        chunkSizeBytes = chunkSizeBytes,
        integritySha256 = integritySha256,
        isVerified = isVerified,
        originalDeleted = originalDeleted,
        importStatus = importStatus,
        originalRelativePath = originalRelativePath,
        originalVolumeName = originalVolumeName
    )
}
