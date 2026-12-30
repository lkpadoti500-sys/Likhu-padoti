package com.example.domain.model

enum class MediaType {
    PHOTO,
    VIDEO;

    companion object {
        fun fromMimeType(mimeType: String?): MediaType? = when {
            mimeType == null -> null
            mimeType.startsWith("image/", ignoreCase = true) -> PHOTO
            mimeType.startsWith("video/", ignoreCase = true) -> VIDEO
            else -> null
        }
    }
}
