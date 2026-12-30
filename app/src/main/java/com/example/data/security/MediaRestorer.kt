package com.example.data.security

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import com.example.domain.model.MediaType
import com.example.domain.model.VaultMediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import javax.crypto.AEADBadTagException

/**
 * Restores encrypted vault photos & videos back to device storage using their EXACT original
 * filename and EXACT original relative folder path (e.g. `DCIM/Camera/`, `Pictures/Screenshots/`,
 * `Movies/Telegram/`, `Download/`).
 *
 * Security & durability guarantees:
 *  - Decrypts via streaming [KeystoreCryptoManager.DecryptSession] (safe for >4 GB videos).
 *  - Uses `IS_PENDING = 1` on Android 10+ so Gallery never exposes partially decrypted files.
 *  - Authenticates every AES-256-GCM chunk and verifies SHA-256 integrity BEFORE publishing the
 *    restored file or allowing vault deletion.
 *  - Cleans up incomplete output files immediately on any error or corruption.
 */
class MediaRestorer(
    private val context: Context,
    private val cryptoManager: KeystoreCryptoManager
) {

    sealed class RestoreResult {
        data class Success(
            val restoredFileName: String,
            val restoredRelativePath: String,
            val restoredBytes: Long,
            val contentUri: Uri?
        ) : RestoreResult()

        data object RequiresLegacyPermission : RestoreResult()

        data class Failure(val message: String) : RestoreResult()
    }

    companion object {
        fun normalizeRelativePath(raw: String): String {
            var cleaned = raw.trim().replace('\\', '/')
            if (cleaned.isBlank()) return ""
            // Strip leading slashes and any path traversal segments.
            cleaned = cleaned.split('/')
                .filter { it.isNotBlank() && it != "." && it != ".." }
                .joinToString("/")
            return if (cleaned.isEmpty()) "" else "$cleaned/"
        }

        fun defaultRelativePathFor(mediaType: MediaType): String =
            if (mediaType == MediaType.VIDEO) {
                "${Environment.DIRECTORY_MOVIES}/"
            } else {
                "${Environment.DIRECTORY_PICTURES}/"
            }

        fun sanitizeRestoreFileName(raw: String, mimeType: String, mediaType: MediaType): String {
            val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|\\r\\n]"), "_").trim()
            if (cleaned.isNotBlank() && cleaned != "." && cleaned != "..") {
                return cleaned.take(120)
            }
            val ext = when (mimeType.lowercase()) {
                "image/jpeg", "image/jpg" -> "jpg"
                "image/png" -> "png"
                "image/webp" -> "webp"
                "image/heic" -> "heic"
                "image/heif" -> "heif"
                "image/gif" -> "gif"
                "video/mp4" -> "mp4"
                "video/x-matroska" -> "mkv"
                "video/x-msvideo" -> "avi"
                "video/quicktime" -> "mov"
                "video/webm" -> "webm"
                "video/3gpp" -> "3gp"
                else -> if (mediaType == MediaType.VIDEO) "mp4" else "jpg"
            }
            return "restored_${System.currentTimeMillis()}.$ext"
        }

        /**
         * Extracts a MediaStore-compatible relative folder (e.g. `DCIM/Camera/`) from a full path
         * like `/storage/emulated/0/DCIM/Camera/IMG_2026.jpg`.
         */
        fun relativePathFromAbsolutePath(absolutePath: String): String {
            val normalized = absolutePath.trim().replace('\\', '/')
            if (normalized.isBlank()) return ""
            val parent = normalized.substringBeforeLast('/', missingDelimiterValue = "")
            if (parent.isBlank()) return ""

            val markers = listOf(
                "/storage/emulated/0/",
                "/sdcard/",
                runCatching {
                    Environment.getExternalStorageDirectory().absolutePath.replace('\\', '/').trimEnd('/') + "/"
                }.getOrDefault("")
            ).filter { it.isNotBlank() }

            for (marker in markers) {
                val idx = parent.indexOf(marker.trimEnd('/'), ignoreCase = true)
                if (idx >= 0) {
                    val after = parent.substring(idx + marker.trimEnd('/').length)
                    return normalizeRelativePath(after)
                }
            }
            // Secondary SD card pattern: /storage/XXXX-XXXX/DCIM/Camera
            val storageRegex = Regex("^/storage/[^/]+/(.+)$")
            val match = storageRegex.find(parent)
            if (match != null) {
                return normalizeRelativePath(match.groupValues[1])
            }
            return ""
        }
    }

    suspend fun restoreToOriginalLocation(
        item: VaultMediaItem,
        vaultMediaDir: File
    ): RestoreResult = withContext(Dispatchers.IO) {
        val encryptedFile = File(item.encryptedFilePath)
        val expectedBase = runCatching { vaultMediaDir.canonicalPath + File.separator }.getOrNull()
            ?: return@withContext RestoreResult.Failure("Vault directory unavailable.")
        val canonicalCandidate = runCatching { encryptedFile.canonicalPath }.getOrNull()
            ?: return@withContext RestoreResult.Failure("Encrypted file path invalid.")
        if (!canonicalCandidate.startsWith(expectedBase) || !encryptedFile.exists()) {
            return@withContext RestoreResult.Failure("Encrypted vault file could not be found.")
        }

        val targetFileName = sanitizeRestoreFileName(item.displayName, item.mimeType, item.mediaType)
        val targetRelativePath = normalizeRelativePath(item.originalRelativePath)
            .ifBlank { defaultRelativePathFor(item.mediaType) }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            restoreViaMediaStoreApi29Plus(
                item = item,
                encryptedFile = encryptedFile,
                fileName = targetFileName,
                relativePath = targetRelativePath
            )
        } else {
            restoreViaLegacyStorageApi24To28(
                item = item,
                encryptedFile = encryptedFile,
                fileName = targetFileName,
                relativePath = targetRelativePath
            )
        }
    }

    private fun restoreViaMediaStoreApi29Plus(
        item: VaultMediaItem,
        encryptedFile: File,
        fileName: String,
        relativePath: String
    ): RestoreResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return RestoreResult.Failure("Unsupported API path")
        }
        val resolver = context.contentResolver
        val safeMime = item.mimeType.ifBlank {
            if (item.mediaType == MediaType.VIDEO) "video/mp4" else "image/jpeg"
        }

        // Try exact original MediaStore collection & path first; fall back cleanly if Scoped Storage
        // disallows a non-standard directory (e.g. custom root folder or Download/ for media).
        val primaryCollection = if (item.mediaType == MediaType.VIDEO) {
            if (item.originalVolumeName.isNotBlank()) {
                runCatching { MediaStore.Video.Media.getContentUri(item.originalVolumeName) }
                    .getOrDefault(MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            } else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            if (item.originalVolumeName.isNotBlank()) {
                runCatching { MediaStore.Images.Media.getContentUri(item.originalVolumeName) }
                    .getOrDefault(MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
            } else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }

        val attempts = buildList {
            // 1. Exact original folder inside matching media collection.
            add(primaryCollection to relativePath)
            // 2. If original folder was under Download/..., use MediaStore.Downloads.
            if (relativePath.startsWith("Download", ignoreCase = true)) {
                add(MediaStore.Downloads.EXTERNAL_CONTENT_URI to relativePath)
            }
            // 3. Fallback to default collection directory if OEM rejects custom path.
            val defaultPath = defaultRelativePathFor(item.mediaType)
            if (!defaultPath.equals(relativePath, ignoreCase = true)) {
                add(primaryCollection to defaultPath)
            }
        }

        var insertedUri: Uri? = null
        var chosenRelativePath = relativePath
        var insertError: String? = null

        for ((collection, candidatePath) in attempts) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, safeMime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, candidatePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = try {
                resolver.insert(collection, values)
            } catch (t: Throwable) {
                insertError = t.message
                null
            }
            if (uri != null) {
                insertedUri = uri
                chosenRelativePath = candidatePath
                break
            }
        }

        val destUri = insertedUri ?: return RestoreResult.Failure(
            insertError ?: "Could not create destination file in device storage."
        )

        val digest = MessageDigest.getInstance("SHA-256")
        var totalRestored = 0L

        return try {
            cryptoManager.openDecryptSession(encryptedFile).use { session ->
                val header = session.header
                if (header.plaintextLength <= 0L) {
                    throw IllegalStateException("Encrypted file contains no data")
                }
                val ioBufSize = maxOf(header.chunkSize, 1024 * 1024).coerceAtMost(2 * 1024 * 1024)
                val scratch = ByteArray(header.chunkSize)
                try {
                    val outStream = resolver.openOutputStream(destUri, "w")
                        ?: throw IllegalStateException("Cannot open destination output stream")
                    BufferedOutputStream(outStream, ioBufSize).use { bos ->
                        for (i in 0 until header.chunkCount) {
                            val len = session.decryptChunkInto(i, scratch)
                            digest.update(scratch, 0, len)
                            bos.write(scratch, 0, len)
                            totalRestored += len.toLong()
                        }
                        bos.flush()
                    }
                } finally {
                    scratch.fill(0)
                }

                if (totalRestored != header.plaintextLength) {
                    throw IllegalStateException("Restored file size mismatch")
                }
            }

            val recomputedSha = digest.digest().toHexString()
            if (item.integritySha256.isNotBlank() &&
                !recomputedSha.equals(item.integritySha256, ignoreCase = true)
            ) {
                throw AEADBadTagException("SHA-256 integrity mismatch during restore")
            }

            val publishValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(destUri, publishValues, null, null)

            // Read back the actual saved DISPLAY_NAME and RELATIVE_PATH reported by MediaStore.
            var actualName = fileName
            var actualPath = chosenRelativePath
            runCatching {
                resolver.query(
                    destUri,
                    arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                        if (nIdx >= 0 && !cursor.isNull(nIdx)) {
                            actualName = cursor.getString(nIdx).orEmpty().ifBlank { actualName }
                        }
                        val pIdx = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                        if (pIdx >= 0 && !cursor.isNull(pIdx)) {
                            actualPath = normalizeRelativePath(cursor.getString(pIdx).orEmpty())
                                .ifBlank { actualPath }
                        }
                    }
                }
            }

            RestoreResult.Success(
                restoredFileName = actualName,
                restoredRelativePath = actualPath,
                restoredBytes = totalRestored,
                contentUri = destUri
            )
        } catch (_: VaultKeyInvalidatedException) {
            runCatching { resolver.delete(destUri, null, null) }
            RestoreResult.Failure("Vault master key was invalidated by Android Keystore. Cannot decrypt.")
        } catch (_: AEADBadTagException) {
            runCatching { resolver.delete(destUri, null, null) }
            RestoreResult.Failure("Encrypted media failed authentication. Restore aborted; vault copy kept.")
        } catch (t: Throwable) {
            runCatching { resolver.delete(destUri, null, null) }
            RestoreResult.Failure(t.message ?: "Restore failed. Vault copy is safe.")
        }
    }

    @Suppress("DEPRECATION")
    private fun restoreViaLegacyStorageApi24To28(
        item: VaultMediaItem,
        encryptedFile: File,
        fileName: String,
        relativePath: String
    ): RestoreResult {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            return RestoreResult.RequiresLegacyPermission
        }

        val rootDir = Environment.getExternalStorageDirectory()
        val destDir = File(rootDir, relativePath).apply { mkdirs() }
        var destFile = File(destDir, fileName)
        if (destFile.exists()) {
            val stem = fileName.substringBeforeLast('.', missingDelimiterValue = fileName)
            val ext = fileName.substringAfterLast('.', missingDelimiterValue = "")
            val suffix = if (ext.isNotEmpty() && fileName.contains('.')) ".$ext" else ""
            var counter = 1
            while (destFile.exists()) {
                destFile = File(destDir, "$stem ($counter)$suffix")
                counter++
            }
        }
        val tempFile = File(destDir, ".${destFile.name}.ovault_restore.tmp")
        val digest = MessageDigest.getInstance("SHA-256")
        var totalRestored = 0L

        return try {
            cryptoManager.openDecryptSession(encryptedFile).use { session ->
                val header = session.header
                val scratch = ByteArray(header.chunkSize)
                val ioBufSize = maxOf(header.chunkSize, 1024 * 1024).coerceAtMost(2 * 1024 * 1024)
                try {
                    FileOutputStream(tempFile).use { fos ->
                        BufferedOutputStream(fos, ioBufSize).use { bos ->
                            for (i in 0 until header.chunkCount) {
                                val len = session.decryptChunkInto(i, scratch)
                                digest.update(scratch, 0, len)
                                bos.write(scratch, 0, len)
                                totalRestored += len.toLong()
                            }
                            bos.flush()
                            fos.fd.sync()
                        }
                    }
                } finally {
                    scratch.fill(0)
                }

                if (totalRestored != header.plaintextLength) {
                    throw IllegalStateException("Restored file size mismatch")
                }
            }

            val recomputedSha = digest.digest().toHexString()
            if (item.integritySha256.isNotBlank() &&
                !recomputedSha.equals(item.integritySha256, ignoreCase = true)
            ) {
                throw AEADBadTagException("SHA-256 integrity mismatch during restore")
            }

            if (!tempFile.renameTo(destFile)) {
                tempFile.copyTo(destFile, overwrite = false)
                tempFile.delete()
            }

            MediaScannerConnection.scanFile(
                context,
                arrayOf(destFile.absolutePath),
                arrayOf(item.mimeType),
                null
            )

            RestoreResult.Success(
                restoredFileName = destFile.name,
                restoredRelativePath = relativePath,
                restoredBytes = totalRestored,
                contentUri = Uri.fromFile(destFile)
            )
        } catch (_: VaultKeyInvalidatedException) {
            tempFile.delete()
            RestoreResult.Failure("Vault master key was invalidated by Android Keystore.")
        } catch (_: AEADBadTagException) {
            tempFile.delete()
            RestoreResult.Failure("Encrypted media failed authentication. Restore aborted; vault copy kept.")
        } catch (t: Throwable) {
            tempFile.delete()
            RestoreResult.Failure(t.message ?: "Restore failed. Vault copy is safe.")
        }
    }

    private fun ByteArray.toHexString(): String {
        val hex = CharArray(size * 2)
        val digits = "0123456789abcdef"
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            hex[i * 2] = digits[v ushr 4]
            hex[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hex)
    }
}
