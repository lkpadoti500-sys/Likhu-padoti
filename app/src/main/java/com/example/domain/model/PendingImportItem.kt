package com.example.domain.model

import android.net.Uri

data class PendingImportItem(
    val uri: Uri,
    val displayName: String,
    val mimeType: String,
    val mediaType: MediaType,
    val sizeBytes: Long,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val selected: Boolean = true,
    val status: ImportItemStatus = ImportItemStatus.WAITING,
    val progress: Float = 0f,
    val bytesProcessed: Long = 0L,
    val vaultMediaId: Long? = null,
    val integritySha256: String? = null,
    val originalDeleted: Boolean = false,
    val errorMessage: String? = null,
    val originalRelativePath: String = "",
    val originalVolumeName: String = ""
)
