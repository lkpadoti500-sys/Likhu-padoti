package com.example.data.security

import com.example.domain.model.MediaType

/**
 * Strict media validator ensuring Obsidian Vault ONLY accepts photo/image and video formats.
 * Explicitly blocks audio, documents, APKs, archives, and unknown binaries.
 */
object MediaFormatValidator {

    private val SUPPORTED_IMAGE_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp", "dng", "avif"
    )

    private val SUPPORTED_VIDEO_EXTENSIONS = setOf(
        "mp4", "mkv", "avi", "mov", "webm", "3gp", "3gpp", "m4v", "ts", "flv", "wmv"
    )

    private val BLOCKED_PREFIXES = listOf(
        "audio/",
        "text/",
        "application/",
        "font/",
        "model/",
        "multipart/"
    )

    data class ValidationResult(
        val mediaType: MediaType,
        val normalizedMimeType: String
    )

    fun validate(mimeType: String?, displayName: String?): ValidationResult? {
        val cleanMime = mimeType?.trim()?.lowercase()?.substringBefore(';').orEmpty()

        // Explicitly reject non-visual MIME categories first
        if (cleanMime.isNotEmpty() && BLOCKED_PREFIXES.any { cleanMime.startsWith(it) }) {
            // Only allow generic octet-stream to fall through to extension verification
            if (cleanMime != "application/octet-stream") return null
        }

        if (cleanMime.startsWith("image/")) {
            return ValidationResult(MediaType.PHOTO, cleanMime)
        }
        if (cleanMime.startsWith("video/")) {
            return ValidationResult(MediaType.VIDEO, cleanMime)
        }

        // Fallback when provider reports empty or application/octet-stream MIME type
        val ext = displayName?.substringAfterLast('.', missingDelimiterValue = "")
            ?.lowercase()
            .orEmpty()
        return when {
            ext in SUPPORTED_IMAGE_EXTENSIONS -> ValidationResult(
                MediaType.PHOTO,
                mimeForImageExtension(ext)
            )
            ext in SUPPORTED_VIDEO_EXTENSIONS -> ValidationResult(
                MediaType.VIDEO,
                mimeForVideoExtension(ext)
            )
            else -> null
        }
    }

    private fun mimeForImageExtension(ext: String): String = when (ext) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "heic" -> "image/heic"
        "heif" -> "image/heif"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        "avif" -> "image/avif"
        "dng" -> "image/x-adobe-dng"
        else -> "image/$ext"
    }

    private fun mimeForVideoExtension(ext: String): String = when (ext) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "avi" -> "video/x-msvideo"
        "mov" -> "video/quicktime"
        "webm" -> "video/webm"
        "3gp", "3gpp" -> "video/3gpp"
        "ts" -> "video/mp2t"
        "wmv" -> "video/x-ms-wmv"
        else -> "video/$ext"
    }
}
