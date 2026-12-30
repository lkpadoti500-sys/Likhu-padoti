package com.example.data.security

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build

/**
 * Inspects actual device MediaCodec capabilities so Obsidian Vault accurately reports
 * hardware vs software support without misclassifying container MIME types (like MKV/MOV/MP4)
 * as unsupported video codecs.
 */
object CodecCapabilityInspector {

    data class CodecSupportInfo(
        val mimeType: String,
        val isSupported: Boolean,
        val preferredDecoderName: String? = null,
        val isHardwareAccelerated: Boolean = false,
        val isContainerMime: Boolean = false
    )

    private val CONTAINER_MIMES = setOf(
        "video/mp4",
        "video/x-matroska",
        "video/quicktime",
        "video/x-msvideo",
        "video/webm",
        "video/3gpp",
        "video/mp2t",
        "video/x-ms-wmv"
    )

    /**
     * Checks device decoders for an elementary codec MIME type (e.g. `video/avc`, `video/hevc`).
     * When passed a container MIME (e.g. `video/x-matroska`), reports the container capability
     * honestly without falsely claiming the device lacks a decoder.
     */
    fun inspectVideoDecoder(mimeType: String?): CodecSupportInfo {
        val cleanMime = mimeType?.trim()?.lowercase()?.substringBefore(';').orEmpty()
        if (cleanMime.isEmpty()) {
            return CodecSupportInfo(mimeType = "unknown", isSupported = false)
        }

        if (cleanMime in CONTAINER_MIMES) {
            return CodecSupportInfo(
                mimeType = cleanMime,
                isSupported = true,
                isContainerMime = true,
                preferredDecoderName = friendlyCodecLabel(cleanMime)
            )
        }

        val codecList = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS)
        }.getOrNull() ?: return CodecSupportInfo(cleanMime, isSupported = false)

        val candidates = mutableListOf<MediaCodecInfo>()
        for (info in codecList.codecInfos) {
            if (info.isEncoder) continue
            val supportsMime = info.supportedTypes.any { it.equals(cleanMime, ignoreCase = true) }
            if (supportsMime) {
                candidates.add(info)
            }
        }

        if (candidates.isEmpty()) {
            return CodecSupportInfo(mimeType = cleanMime, isSupported = false)
        }

        val hardwareDecoder = candidates.firstOrNull { isHardwareCodec(it) }
        val chosen = hardwareDecoder ?: candidates.first()

        return CodecSupportInfo(
            mimeType = cleanMime,
            isSupported = true,
            preferredDecoderName = chosen.name,
            isHardwareAccelerated = hardwareDecoder != null,
            isContainerMime = false
        )
    }

    private fun isHardwareCodec(info: MediaCodecInfo): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            info.isHardwareAccelerated
        } else {
            val lower = info.name.lowercase()
            !lower.startsWith("omx.google.") &&
                !lower.startsWith("c2.android.") &&
                !lower.contains(".sw.")
        }
    }

    fun friendlyCodecLabel(mimeType: String?): String = when (
        mimeType?.trim()?.lowercase()?.substringBefore(';')
    ) {
        "video/avc" -> "H.264 (AVC)"
        "video/hevc" -> "H.265 (HEVC)"
        "video/x-vnd.on2.vp8" -> "VP8"
        "video/x-vnd.on2.vp9" -> "VP9"
        "video/av01" -> "AV1"
        "video/mp4v-es" -> "MPEG-4"
        "video/3gpp" -> "3GP Container"
        "video/mp4" -> "MP4 Container"
        "video/x-matroska" -> "Matroska (MKV)"
        "video/x-msvideo" -> "AVI Container"
        "video/quicktime" -> "QuickTime (MOV)"
        "video/webm" -> "WebM Container"
        "video/mp2t" -> "MPEG-TS"
        "video/x-ms-wmv" -> "WMV Container"
        null, "" -> "Unknown codec"
        else -> mimeType.substringAfter('/').uppercase()
    }
}
