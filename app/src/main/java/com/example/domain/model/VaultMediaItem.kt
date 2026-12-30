package com.example.domain.model

data class VaultMediaItem(
    val id: Long,
    val displayName: String,
    val mimeType: String,
    val mediaType: MediaType,
    val sizeBytes: Long,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val dateAddedMs: Long,
    val encryptedFilePath: String,
    val encryptedThumbPath: String,
    val encryptionAlgo: String = "AES-256-GCM",
    val keyAlias: String = "obsidian_vault_master_key_v1",
    val chunkSizeBytes: Int = 256 * 1024,
    val integritySha256: String = "",
    val isVerified: Boolean = true,
    val originalDeleted: Boolean = false,
    val importStatus: String = ImportItemStatus.COMPLETED.name,
    val originalRelativePath: String = "",
    val originalVolumeName: String = ""
)
