package com.example.data.security

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.File
import java.io.IOException
import javax.crypto.AEADBadTagException
import kotlin.math.min

/**
 * Custom seekable Media3 [DataSource] that reads and authenticates AES-256-GCM chunks on the fly
 * directly into RAM without ever decrypting the full video file or writing plaintext to disk.
 *
 * Uses [KeystoreCryptoManager.DecryptSession] so v2 envelope DEKs are unwrapped from Android
 * Keystore ONCE per playback session rather than per chunk. Includes a bounded 4-chunk LRU cache
 * (≤ 4 MB max RAM) wiped with zeros immediately on [close].
 */
@UnstableApi
class EncryptedMediaDataSource(
    private val cryptoManager: KeystoreCryptoManager,
    private val allowedBaseDir: File? = null
) : BaseDataSource(/* isNetwork = */ false) {

    class Factory(
        private val cryptoManager: KeystoreCryptoManager,
        private val allowedBaseDir: File? = null
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            EncryptedMediaDataSource(cryptoManager, allowedBaseDir)
    }

    companion object {
        private const val MAX_CACHED_CHUNKS = 4
    }

    private var session: KeystoreCryptoManager.DecryptSession? = null
    private var header: KeystoreCryptoManager.VaultFileHeader? = null
    private var uri: Uri? = null
    private var readPosition: Long = 0L
    private var bytesRemaining: Long = 0L
    private var opened = false

    private val chunkCache = object : LinkedHashMap<Int, ByteArray>(MAX_CACHED_CHUNKS + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, ByteArray>?): Boolean {
            if (size > MAX_CACHED_CHUNKS) {
                eldest?.value?.fill(0)
                return true
            }
            return false
        }
    }

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val fileUri = dataSpec.uri
        this.uri = fileUri
        val path = fileUri.path ?: throw IOException("Encrypted media URI missing path")
        val file = File(path)
        if (allowedBaseDir != null) {
            val basePrefix = allowedBaseDir.canonicalPath + File.separator
            if (!file.canonicalPath.startsWith(basePrefix)) {
                throw IOException("Blocked access outside private vault storage directory")
            }
        }
        if (!file.exists()) {
            throw IOException("Encrypted media file not found in vault")
        }

        val openedSession = try {
            cryptoManager.openDecryptSession(file)
        } catch (keyError: VaultKeyInvalidatedException) {
            throw IOException(
                "Android Keystore invalidated the vault master key. Playback blocked.",
                keyError
            )
        } catch (authError: AEADBadTagException) {
            throw IOException(
                "Encrypted vault container failed authentication. Playback blocked.",
                authError
            )
        } catch (t: Throwable) {
            throw IOException("Invalid or corrupted vault container header", t)
        }

        val parsedHeader = openedSession.header
        session = openedSession
        header = parsedHeader

        readPosition = dataSpec.position.coerceAtLeast(0L)
        if (readPosition > parsedHeader.plaintextLength) {
            openedSession.close()
            session = null
            header = null
            throw IOException("Seek position beyond encrypted media bounds")
        }
        val available = (parsedHeader.plaintextLength - readPosition).coerceAtLeast(0L)
        bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            min(dataSpec.length, available)
        } else {
            available
        }

        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT

        val activeSession = session ?: return C.RESULT_END_OF_INPUT
        val activeHeader = header ?: return C.RESULT_END_OF_INPUT

        val chunkSizeLong = activeHeader.chunkSize.toLong()
        val chunkIndex = (readPosition / chunkSizeLong).toInt()
        val offsetInChunk = (readPosition % chunkSizeLong).toInt()

        val chunkBytes = chunkCache[chunkIndex] ?: try {
            activeSession.decryptChunk(chunkIndex).also { decrypted ->
                chunkCache[chunkIndex] = decrypted
            }
        } catch (keyError: VaultKeyInvalidatedException) {
            throw IOException(
                "Android Keystore invalidated the vault master key. Playback blocked.",
                keyError
            )
        } catch (authError: AEADBadTagException) {
            // Strictly block unauthenticated or tampered chunk playback.
            throw IOException(
                "Encrypted chunk #$chunkIndex failed AES-256-GCM authentication. Playback blocked.",
                authError
            )
        } catch (t: Throwable) {
            throw IOException("Failed to decrypt chunk #$chunkIndex", t)
        }

        val toCopy = min(
            min(length.toLong(), bytesRemaining),
            (chunkBytes.size - offsetInChunk).toLong()
        ).toInt()

        if (toCopy <= 0) return C.RESULT_END_OF_INPUT

        System.arraycopy(chunkBytes, offsetInChunk, buffer, offset, toCopy)
        readPosition += toCopy.toLong()
        bytesRemaining -= toCopy.toLong()
        bytesTransferred(toCopy)
        return toCopy
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        chunkCache.values.forEach { it.fill(0) }
        chunkCache.clear()
        header = null
        try {
            session?.close()
        } finally {
            session = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }
}
