package com.example.data.security

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.StatFs
import androidx.core.content.FileProvider
import com.example.domain.model.MediaType
import com.example.domain.model.VaultMediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.AEADBadTagException

/**
 * Secure bridge enabling playback of AES-256-GCM encrypted vault videos in external Android
 * video players (e.g. MX Player, VLC) without exposing vault encryption keys or writing to
 * public storage folders.
 *
 * Security & lifecycle guarantees:
 *  - Streams decrypted chunks one-by-one into restricted app-private `cacheDir/external_playback/`.
 *  - Checks available storage headroom via [StatFs] before decrypting.
 *  - Authenticates every AES-256-GCM chunk and verifies SHA-256 integrity before sharing the URI.
 *  - Shares a temporary read-only `content://` URI via [FileProvider] with `FLAG_GRANT_READ_URI_PERMISSION`.
 *  - Deletes incomplete temp files immediately on failure or cancellation.
 *  - Automatically cleans all temporary files on app launch, process recovery, vault lock, and TTL expiry.
 *  - Never deletes encrypted vault originals.
 */
class ExternalPlaybackManager(
    private val context: Context,
    private val cryptoManager: KeystoreCryptoManager
) {

    companion object {
        private const val SUBDIR_NAME = "external_playback"
        private const val AUTHORITY_SUFFIX = ".external_playback_provider"
        private const val STORAGE_SAFETY_MARGIN_BYTES = 32L * 1024L * 1024L // 32 MB buffer
        const val TEMP_FILE_TTL_MS = 15L * 60L * 1000L // 15-minute max lifetime
    }

    private val tempDir: File = File(context.cacheDir, SUBDIR_NAME).apply { mkdirs() }
    private val activeUris = mutableSetOf<Uri>()
    private val activeFiles = mutableMapOf<Uri, Pair<File, Long>>() // uri -> (file, createdAtMs)

    sealed class PreparationResult {
        data class Ready(
            val contentUri: Uri,
            val chooserIntent: Intent,
            val mimeType: String,
            val tempFile: File
        ) : PreparationResult()

        data class Error(
            val title: String,
            val message: String,
            val canUseInternalPlayer: Boolean = true
        ) : PreparationResult()
    }

    /**
     * Checks whether at least one compatible external video player exists on this device.
     */
    fun getInstalledExternalPlayerCount(mimeType: String = "video/*"): Int {
        val safeMime = mimeType.takeIf { it.startsWith("video/", ignoreCase = true) } ?: "video/*"
        val probe = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse("content://probe/video"), safeMime)
        }
        return queryCompatiblePlayers(probe).size
    }

    private fun queryCompatiblePlayers(intent: Intent) = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.queryIntentActivities(
                intent,
                PackageManager.ResolveInfoFlags.of(0L)
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.queryIntentActivities(intent, 0)
        }
    }.getOrDefault(emptyList())

    /**
     * Streams decrypted chunks from the encrypted `.ovault` file into a private temp cache file,
     * verifies AES-256-GCM authentication + SHA-256 digest, creates a read-only `content://` URI,
     * and builds a native Android `ACTION_VIEW` player chooser intent.
     */
    suspend fun prepareExternalPlayback(
        item: VaultMediaItem,
        isCancelled: () -> Boolean,
        onProgress: (progress: Float, bytesDecrypted: Long, totalBytes: Long) -> Unit
    ): PreparationResult = withContext(Dispatchers.IO) {
        if (item.mediaType != MediaType.VIDEO) {
            return@withContext PreparationResult.Error(
                title = "Invalid Media Format",
                message = "External video playback is only available for video items.",
                canUseInternalPlayer = false
            )
        }

        val encryptedFile = File(item.encryptedFilePath)
        val expectedVaultBase = File(context.filesDir, "vault_media").canonicalPath + File.separator
        if (!encryptedFile.exists() || !encryptedFile.canonicalPath.startsWith(expectedVaultBase)) {
            return@withContext PreparationResult.Error(
                title = "Vault Media Unavailable",
                message = "The encrypted vault video file could not be accessed."
            )
        }

        val safeMime = item.mimeType.takeIf { it.startsWith("video/", ignoreCase = true) }
            ?: "video/mp4"

        // Fail fast if no compatible external player exists before spending I/O decrypting large videos.
        val probeIntent = Intent(Intent.ACTION_VIEW).apply {
            val probeUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}$AUTHORITY_SUFFIX",
                File(tempDir, "probe.${extensionForMime(safeMime)}")
            )
            setDataAndType(probeUri, safeMime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val compatiblePlayers = queryCompatiblePlayers(probeIntent)

        if (compatiblePlayers.isEmpty()) {
            return@withContext PreparationResult.Error(
                title = "No External Player Found",
                message = "No compatible video player app (such as VLC or MX Player) is installed on this device. You can play this video with the built-in encrypted player instead."
            )
        }

        // Ensure cache subdirectory exists before querying StatFs headroom
        tempDir.mkdirs()
        cleanupExpiredTempFiles()

        // Verify storage space before creating temporary decrypted copy
        val availableBytes = runCatching {
            StatFs(tempDir.absolutePath).availableBytes
        }.getOrDefault(Long.MAX_VALUE)
        val requiredBytes = item.sizeBytes + STORAGE_SAFETY_MARGIN_BYTES
        if (availableBytes < requiredBytes) {
            return@withContext PreparationResult.Error(
                title = "Insufficient Storage",
                message = "At least ${formatSimpleBytes(requiredBytes)} of free device storage is required to prepare temporary external playback."
            )
        }

        val extension = extensionForMime(safeMime)
        val tempFile = File(tempDir, "vault_play_${UUID.randomUUID()}.$extension")
        val digest = MessageDigest.getInstance("SHA-256")

        try {
            var totalDecrypted = 0L
            cryptoManager.openDecryptSession(encryptedFile).use { session ->
                val header = session.header
                if (header.plaintextLength <= 0L) {
                    throw IllegalStateException("Encrypted video contains no playable data")
                }

                val ioBufSize = maxOf(header.chunkSize, 1024 * 1024).coerceAtMost(2 * 1024 * 1024)
                val plainBuffer = ByteArray(header.chunkSize)
                var lastProgressMs = 0L

                try {
                    FileOutputStream(tempFile).use { fos ->
                        BufferedOutputStream(fos, ioBufSize).use { bos ->
                            for (i in 0 until header.chunkCount) {
                                if (isCancelled()) {
                                    throw CancellationException("External playback preparation cancelled")
                                }
                                val plainLen = session.decryptChunkInto(i, plainBuffer)
                                digest.update(plainBuffer, 0, plainLen)
                                bos.write(plainBuffer, 0, plainLen)
                                totalDecrypted += plainLen.toLong()

                                val now = System.currentTimeMillis()
                                if (i == header.chunkCount - 1 || now - lastProgressMs >= 50L) {
                                    lastProgressMs = now
                                    val fraction = (totalDecrypted.toFloat() / header.plaintextLength.toFloat())
                                        .coerceIn(0f, 1f)
                                    onProgress(fraction, totalDecrypted, header.plaintextLength)
                                }
                            }
                            bos.flush()
                            // Sync BEFORE BufferedOutputStream.close() cascades and closes fos.
                            fos.fd.sync()
                        }
                    }
                } finally {
                    plainBuffer.fill(0)
                }

                if (totalDecrypted != header.plaintextLength) {
                    throw IllegalStateException("Decrypted output size mismatch")
                }
            }

            // Verify SHA-256 integrity against Room metadata when recorded
            val computedSha = digest.digest().toHexString()
            if (item.integritySha256.isNotBlank() &&
                !computedSha.equals(item.integritySha256, ignoreCase = true)
            ) {
                throw AEADBadTagException("SHA-256 verification mismatch before external launch")
            }

            if (!tempFile.exists() || tempFile.length() <= 0L) {
                throw IllegalStateException("Temporary playback file unavailable")
            }

            val contentUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}$AUTHORITY_SUFFIX",
                tempFile
            )

            synchronized(activeFiles) {
                activeUris.add(contentUri)
                activeFiles[contentUri] = tempFile to System.currentTimeMillis()
            }

            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, safeMime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooserIntent = Intent.createChooser(viewIntent, "Open with Video Player").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }

            PreparationResult.Ready(
                contentUri = contentUri,
                chooserIntent = chooserIntent,
                mimeType = safeMime,
                tempFile = tempFile
            )
        } catch (ce: CancellationException) {
            securelyRemoveFile(tempFile)
            throw ce
        } catch (_: VaultKeyInvalidatedException) {
            securelyRemoveFile(tempFile)
            PreparationResult.Error(
                title = "Encryption Key Invalidated",
                message = "Android Keystore invalidated the vault master key. Encrypted media cannot be decrypted. Use Recovery Policy in Settings to reset the vault.",
                canUseInternalPlayer = false
            )
        } catch (_: AEADBadTagException) {
            securelyRemoveFile(tempFile)
            PreparationResult.Error(
                title = "Integrity Verification Failed",
                message = "The encrypted video failed authentication. External playback was blocked to protect your data.",
                canUseInternalPlayer = false
            )
        } catch (t: Throwable) {
            securelyRemoveFile(tempFile)
            PreparationResult.Error(
                title = "External Playback Failed",
                message = t.message ?: "Unable to prepare video for external playback."
            )
        }
    }

    /**
     * Deletes any expired temporary playback files exceeding [TEMP_FILE_TTL_MS].
     */
    fun cleanupExpiredTempFiles() {
        val now = System.currentTimeMillis()
        synchronized(activeFiles) {
            val expired = activeFiles.entries.filter { (_, meta) ->
                now - meta.second >= TEMP_FILE_TTL_MS
            }
            expired.forEach { (uri, meta) ->
                runCatching { context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                securelyRemoveFile(meta.first)
                activeUris.remove(uri)
                activeFiles.remove(uri)
            }
        }
    }

    /**
     * Immediately revokes all granted URIs and purges every temporary decrypted playback file.
     * Called on app startup (crash recovery), vault lock, and user-initiated cleanup.
     */
    fun cleanupAllTempFiles() {
        synchronized(activeFiles) {
            activeUris.forEach { uri ->
                runCatching { context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            }
            activeUris.clear()
            activeFiles.clear()
        }
        runCatching {
            tempDir.listFiles()?.forEach { file ->
                securelyRemoveFile(file)
            }
        }
    }

    fun hasActiveTempFiles(): Boolean = runCatching {
        tempDir.listFiles()?.isNotEmpty() == true
    }.getOrDefault(false)

    private fun securelyRemoveFile(file: File) {
        runCatching {
            if (file.exists()) {
                // Overwrite head bytes quickly so container headers cannot be trivially recovered
                runCatching {
                    RandomAccessFile(file, "rw").use { raf ->
                        val overwriteSize = minOf(raf.length(), 64L * 1024L).toInt()
                        if (overwriteSize > 0) {
                            raf.seek(0L)
                            raf.write(ByteArray(overwriteSize))
                        }
                    }
                }
                file.delete()
            }
        }
    }

    private fun extensionForMime(mimeType: String): String = when (mimeType.lowercase()) {
        "video/mp4" -> "mp4"
        "video/x-matroska" -> "mkv"
        "video/x-msvideo" -> "avi"
        "video/quicktime" -> "mov"
        "video/webm" -> "webm"
        "video/3gpp" -> "3gp"
        "video/mp2t" -> "ts"
        "video/x-ms-wmv" -> "wmv"
        else -> "mp4"
    }

    private fun formatSimpleBytes(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) {
            String.format(java.util.Locale.US, "%.1f GB", mb / 1024.0)
        } else {
            String.format(java.util.Locale.US, "%.0f MB", mb)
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
