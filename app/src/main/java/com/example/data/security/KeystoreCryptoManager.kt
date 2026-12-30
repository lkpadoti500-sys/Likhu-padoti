package com.example.data.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException

/**
 * Thrown when the Android Keystore master key has been permanently invalidated or cannot be
 * recovered (e.g., keystore reset or hardware security state change).
 */
class VaultKeyInvalidatedException(
    message: String,
    cause: Throwable? = null
) : GeneralSecurityException(message, cause)

/**
 * Hardware-backed Android Keystore AES-256-GCM streaming encryption manager using a seekable,
 * authenticated chunked envelope container format (.ovault) capable of handling files larger than
 * 4 GB without loading entire files into RAM.
 *
 * Format Version 2 (default — high-speed envelope encryption):
 *   - Hardware-backed Android Keystore AES-256-GCM Master Key (KEK) never leaves TEE/Keystore.
 *   - A fresh random 256-bit Data Encryption Key (DEK) is generated per file and wrapped ONCE by
 *     the hardware KEK (1 Keystore IPC call per file instead of hundreds/thousands per video).
 *   - All video/photo chunks are encrypted/authenticated with native BoringSSL AES-256-GCM using
 *     the per-file DEK, unique random 12-byte IVs, and 4-byte chunk index AAD.
 *
 * Binary header v2 (88 bytes, big-endian):
 *   - Magic: 4 bytes ("OVLT")
 *   - Format version: 4 bytes (2)
 *   - Adaptive chunk plaintext size: 4 bytes (64 KB / 256 KB / 1 MB)
 *   - Total plaintext length: 8 bytes (Long — supports multi-GB / TB files)
 *   - Total chunk count: 4 bytes (Int)
 *   - Wrapped DEK IV: 12 bytes
 *   - Wrapped DEK length: 4 bytes (48 = 32-byte key + 16-byte GCM tag)
 *   - Wrapped DEK bytes: 48 bytes
 *
 * Binary header v1 (24 bytes, big-endian — read/verify/decrypt backward compatibility):
 *   - Magic ("OVLT"), version (1), chunkSize, plaintextLength (Long), chunkCount (Int)
 */
class KeystoreCryptoManager {

    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "obsidian_vault_master_key_v1"
        const val ALGORITHM_LABEL = "AES-256-GCM"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_LENGTH = 12
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = GCM_TAG_BITS / 8

        private val MAGIC = byteArrayOf(
            'O'.code.toByte(),
            'V'.code.toByte(),
            'L'.code.toByte(),
            'T'.code.toByte()
        )
        const val FORMAT_VERSION_V1 = 1
        const val FORMAT_VERSION_V2 = 2
        const val HEADER_SIZE = 24 // Legacy v1 header size
        private const val DEK_BYTES = 32
        private const val WRAPPED_DEK_BYTES = DEK_BYTES + GCM_TAG_BYTES // 48
        const val V2_HEADER_SIZE = HEADER_SIZE + GCM_IV_LENGTH + 4 + WRAPPED_DEK_BYTES // 88
        private val V2_WRAP_AAD = byteArrayOf(
            'O'.code.toByte(),
            'V'.code.toByte(),
            'L'.code.toByte(),
            'T'.code.toByte(),
            FORMAT_VERSION_V2.toByte()
        )
        private const val CHUNK_OVERHEAD = GCM_IV_LENGTH + GCM_TAG_BYTES
        private const val MAX_IO_BUFFER = 2 * 1024 * 1024 // 2 MB buffered sequential I/O

        // Adaptive chunk sizing to balance throughput, RAM footprint, and ExoPlayer seek latency
        const val CHUNK_SMALL = 64 * 1024       // < 2 MB
        const val CHUNK_MEDIUM = 256 * 1024     // 2 MB .. 64 MB
        const val CHUNK_LARGE = 1024 * 1024     // >= 64 MB (large videos, > 4 GB capable)

        fun chooseAdaptiveChunkSize(expectedBytes: Long): Int = when {
            expectedBytes in 1L until 2L * 1024L * 1024L -> CHUNK_SMALL
            expectedBytes >= 64L * 1024L * 1024L -> CHUNK_LARGE
            else -> CHUNK_MEDIUM
        }

        private fun ioBufferFor(chunkSize: Int): Int =
            maxOf(chunkSize, if (chunkSize >= CHUNK_LARGE) MAX_IO_BUFFER else chunkSize * 2)
                .coerceAtMost(MAX_IO_BUFFER)

        private fun writeIntBigEndian(target: ByteArray, value: Int) {
            target[0] = (value ushr 24).toByte()
            target[1] = (value ushr 16).toByte()
            target[2] = (value ushr 8).toByte()
            target[3] = value.toByte()
        }
    }

    data class VaultFileHeader(
        val version: Int,
        val chunkSize: Int,
        val plaintextLength: Long,
        val chunkCount: Int,
        val wrappedDekIv: ByteArray? = null,
        val wrappedDek: ByteArray? = null
    ) {
        val dataOffset: Long
            get() = if (version == FORMAT_VERSION_V2 && wrappedDek != null) {
                (HEADER_SIZE + GCM_IV_LENGTH + 4 + wrappedDek.size).toLong()
            } else {
                HEADER_SIZE.toLong()
            }

        val isEnvelopeEncrypted: Boolean
            get() = version == FORMAT_VERSION_V2

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is VaultFileHeader) return false
            return version == other.version &&
                chunkSize == other.chunkSize &&
                plaintextLength == other.plaintextLength &&
                chunkCount == other.chunkCount &&
                wrappedDekIv.contentEquals(other.wrappedDekIv) &&
                wrappedDek.contentEquals(other.wrappedDek)
        }

        override fun hashCode(): Int {
            var result = version
            result = 31 * result + chunkSize
            result = 31 * result + plaintextLength.hashCode()
            result = 31 * result + chunkCount
            result = 31 * result + (wrappedDekIv?.contentHashCode() ?: 0)
            result = 31 * result + (wrappedDek?.contentHashCode() ?: 0)
            return result
        }
    }

    data class EncryptionOutcome(
        val plaintextBytes: Long,
        val encryptedFileBytes: Long,
        val chunkSize: Int,
        val chunkCount: Int,
        val plaintextSha256Hex: String,
        val keyAlias: String = KEY_ALIAS,
        val algorithm: String = ALGORITHM_LABEL,
        val formatVersion: Int = FORMAT_VERSION_V2
    )

    data class VerificationOutcome(
        val verified: Boolean,
        val verifiedBytes: Long,
        val verifiedChunks: Int,
        val sha256Hex: String
    )

    /**
     * Reusable authenticated chunk decryption session. For v2 envelope containers, the per-file
     * DEK is unwrapped from Android Keystore ONCE on creation, eliminating per-chunk TEE IPC
     * during ExoPlayer playback, seeking, thumbnail extraction, and external player export.
     */
    inner class DecryptSession internal constructor(
        private val raf: RandomAccessFile,
        val header: VaultFileHeader,
        private val contentKey: SecretKey
    ) : Closeable {
        private val lock = Any()
        private val cipher = Cipher.getInstance(TRANSFORMATION)
        private val aadBuffer = ByteArray(4)
        private val ivBuffer = ByteArray(GCM_IV_LENGTH)
        private var cipherBuffer = ByteArray(0)
        private var closed = false

        fun decryptChunk(chunkIndex: Int): ByteArray = synchronized(lock) {
            check(!closed) { "DecryptSession is closed" }
            require(chunkIndex in 0 until header.chunkCount) { "Chunk index out of bounds: $chunkIndex" }
            val chunkSizeLong = header.chunkSize.toLong()
            val plainLen = if (chunkIndex == header.chunkCount - 1) {
                (header.plaintextLength - chunkIndex.toLong() * chunkSizeLong).toInt()
            } else {
                header.chunkSize
            }
            require(plainLen > 0) { "Invalid chunk plaintext length: $plainLen" }

            val frameOffset = header.dataOffset +
                chunkIndex.toLong() * (chunkSizeLong + CHUNK_OVERHEAD.toLong())
            val cipherLen = plainLen + GCM_TAG_BYTES
            if (cipherBuffer.size < cipherLen) {
                cipherBuffer = ByteArray(cipherLen)
            }

            raf.seek(frameOffset)
            raf.readFully(ivBuffer, 0, GCM_IV_LENGTH)
            raf.readFully(cipherBuffer, 0, cipherLen)

            try {
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    contentKey,
                    GCMParameterSpec(GCM_TAG_BITS, ivBuffer)
                )
            } catch (e: KeyPermanentlyInvalidatedException) {
                throw VaultKeyInvalidatedException(
                    "Vault master key was permanently invalidated by Android Keystore.",
                    e
                )
            }
            writeIntBigEndian(aadBuffer, chunkIndex)
            cipher.updateAAD(aadBuffer)
            val output = ByteArray(plainLen)
            cipher.doFinal(cipherBuffer, 0, cipherLen, output, 0)
            output
        }

        /**
         * Decrypts [chunkIndex] directly into [target] (must have length >= chunk plaintext size)
         * to avoid per-chunk allocations during sequential streaming (e.g. external playback).
         * Returns the number of plaintext bytes written into [target].
         */
        fun decryptChunkInto(chunkIndex: Int, target: ByteArray): Int = synchronized(lock) {
            check(!closed) { "DecryptSession is closed" }
            require(chunkIndex in 0 until header.chunkCount) { "Chunk index out of bounds: $chunkIndex" }
            val chunkSizeLong = header.chunkSize.toLong()
            val plainLen = if (chunkIndex == header.chunkCount - 1) {
                (header.plaintextLength - chunkIndex.toLong() * chunkSizeLong).toInt()
            } else {
                header.chunkSize
            }
            require(plainLen > 0 && target.size >= plainLen) { "Invalid chunk target buffer" }

            val frameOffset = header.dataOffset +
                chunkIndex.toLong() * (chunkSizeLong + CHUNK_OVERHEAD.toLong())
            val cipherLen = plainLen + GCM_TAG_BYTES
            if (cipherBuffer.size < cipherLen) {
                cipherBuffer = ByteArray(cipherLen)
            }

            raf.seek(frameOffset)
            raf.readFully(ivBuffer, 0, GCM_IV_LENGTH)
            raf.readFully(cipherBuffer, 0, cipherLen)

            try {
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    contentKey,
                    GCMParameterSpec(GCM_TAG_BITS, ivBuffer)
                )
            } catch (e: KeyPermanentlyInvalidatedException) {
                throw VaultKeyInvalidatedException(
                    "Vault master key was permanently invalidated by Android Keystore.",
                    e
                )
            }
            writeIntBigEndian(aadBuffer, chunkIndex)
            cipher.updateAAD(aadBuffer)
            cipher.doFinal(cipherBuffer, 0, cipherLen, target, 0)
        }

        override fun close() = synchronized(lock) {
            if (!closed) {
                closed = true
                ivBuffer.fill(0)
                aadBuffer.fill(0)
                cipherBuffer.fill(0)
                runCatching { raf.close() }
            }
        }
    }

    private fun getOrCreateMasterKey(): SecretKey {
        try {
            val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val existing = keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
            if (existing != null) return existing.secretKey

            val keyGenerator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES,
                KEYSTORE_PROVIDER
            )
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
            keyGenerator.init(spec)
            return keyGenerator.generateKey()
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw VaultKeyInvalidatedException(
                "Vault master key was permanently invalidated by Android Keystore.",
                e
            )
        } catch (e: UnrecoverableKeyException) {
            throw VaultKeyInvalidatedException(
                "Vault master key could not be recovered from Android Keystore.",
                e
            )
        } catch (e: KeyStoreException) {
            throw VaultKeyInvalidatedException(
                "Android Keystore could not access the vault master key.",
                e
            )
        }
    }

    fun hasMasterKey(): Boolean {
        return runCatching {
            val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            keyStore.containsAlias(KEY_ALIAS)
        }.getOrDefault(false)
    }

    /**
     * Permanently destroys the hardware-backed master encryption key inside Android Keystore.
     * Used exclusively during an explicitly confirmed Vault Reset (cryptographic erasure).
     */
    fun destroyMasterKey() {
        runCatching {
            val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            if (keyStore.containsAlias(KEY_ALIAS)) {
                keyStore.deleteEntry(KEY_ALIAS)
            }
        }
    }

    private fun wrapDek(kek: SecretKey, rawDek: ByteArray): Pair<ByteArray, ByteArray> {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        try {
            cipher.init(Cipher.ENCRYPT_MODE, kek)
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw VaultKeyInvalidatedException(
                "Vault master key was permanently invalidated by Android Keystore.",
                e
            )
        }
        cipher.updateAAD(V2_WRAP_AAD)
        val iv = cipher.iv
        require(iv.size == GCM_IV_LENGTH) { "Unexpected wrapped DEK IV length: ${iv.size}" }
        val wrapped = cipher.doFinal(rawDek)
        return iv to wrapped
    }

    private fun unwrapDek(kek: SecretKey, header: VaultFileHeader): SecretKey {
        if (header.version != FORMAT_VERSION_V2) return kek
        val iv = header.wrappedDekIv
            ?: throw IllegalArgumentException("Missing wrapped DEK IV in v2 vault header")
        val wrapped = header.wrappedDek
            ?: throw IllegalArgumentException("Missing wrapped DEK in v2 vault header")

        val cipher = Cipher.getInstance(TRANSFORMATION)
        try {
            cipher.init(Cipher.DECRYPT_MODE, kek, GCMParameterSpec(GCM_TAG_BITS, iv))
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw VaultKeyInvalidatedException(
                "Vault master key was permanently invalidated by Android Keystore.",
                e
            )
        }
        cipher.updateAAD(V2_WRAP_AAD)
        val rawDek = cipher.doFinal(wrapped)
        return try {
            require(rawDek.size == DEK_BYTES) { "Invalid unwrapped DEK length: ${rawDek.size}" }
            SecretKeySpec(rawDek, "AES")
        } finally {
            rawDek.fill(0)
        }
    }

    fun openDecryptSession(file: File): DecryptSession {
        return openDecryptSessionWithKey(getOrCreateMasterKey(), file)
    }

    internal fun openDecryptSessionWithKey(kek: SecretKey, file: File): DecryptSession {
        val raf = RandomAccessFile(file, "r")
        return try {
            val header = readHeader(raf)
            val contentKey = unwrapDek(kek, header)
            DecryptSession(raf, header, contentKey)
        } catch (t: Throwable) {
            runCatching { raf.close() }
            throw t
        }
    }

    fun encryptBytesToFile(
        plaintext: ByteArray,
        destFile: File,
        syncToDisk: Boolean = true
    ): EncryptionOutcome {
        return plaintext.inputStream().use { input ->
            encryptStreamToFile(
                inputStream = input,
                destFile = destFile,
                expectedSizeBytes = plaintext.size.toLong(),
                syncToDisk = syncToDisk
            )
        }
    }

    /**
     * Streams plaintext from [inputStream] into an OVLT v2 envelope container using adaptive
     * buffered AES-256-GCM chunks, computes SHA-256 of the plaintext on the fly, patches the
     * header via positional `FileChannel.write`, executes a single optional fsync, and atomically
     * moves the file into place.
     */
    fun encryptStreamToFile(
        inputStream: InputStream,
        destFile: File,
        expectedSizeBytes: Long = -1L,
        syncToDisk: Boolean = true,
        isCancelled: () -> Boolean = { false },
        onBytesProcessed: (bytesWritten: Long, totalExpected: Long) -> Unit = { _, _ -> }
    ): EncryptionOutcome {
        return encryptStreamWithKey(
            secretKey = getOrCreateMasterKey(),
            inputStream = inputStream,
            destFile = destFile,
            expectedSizeBytes = expectedSizeBytes,
            syncToDisk = syncToDisk,
            isCancelled = isCancelled,
            onBytesProcessed = onBytesProcessed
        )
    }

    internal fun encryptStreamWithKey(
        secretKey: SecretKey,
        inputStream: InputStream,
        destFile: File,
        expectedSizeBytes: Long = -1L,
        syncToDisk: Boolean = true,
        isCancelled: () -> Boolean = { false },
        onBytesProcessed: (bytesWritten: Long, totalExpected: Long) -> Unit = { _, _ -> }
    ): EncryptionOutcome {
        destFile.parentFile?.mkdirs()
        val tempFile = File(destFile.parentFile, "${destFile.name}.tmp")
        val chunkSize = chooseAdaptiveChunkSize(expectedSizeBytes)
        val ioBufSize = ioBufferFor(chunkSize)

        val secureRandom = SecureRandom()
        val rawDek = ByteArray(DEK_BYTES)
        secureRandom.nextBytes(rawDek)
        val (wrappedDekIv, wrappedDek) = try {
            wrapDek(secretKey, rawDek)
        } catch (t: Throwable) {
            rawDek.fill(0)
            throw t
        }
        val dekKey = try {
            SecretKeySpec(rawDek, "AES")
        } finally {
            rawDek.fill(0)
        }

        val plainBuffer = ByteArray(chunkSize)
        val cipherBuffer = ByteArray(chunkSize + GCM_TAG_BYTES)
        val ivBuffer = ByteArray(GCM_IV_LENGTH)
        val aadBuffer = ByteArray(4)
        val digest = MessageDigest.getInstance("SHA-256")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        var totalPlaintext = 0L
        var chunkIndex = 0

        try {
            BufferedInputStream(inputStream, ioBufSize).use { bufferedIn ->
                FileOutputStream(tempFile).use { fos ->
                    BufferedOutputStream(fos, ioBufSize).use { bufferedOut ->
                        // Reserve 88-byte v2 header; patched via FileChannel before single fsync.
                        bufferedOut.write(ByteArray(V2_HEADER_SIZE))

                        while (true) {
                            if (isCancelled()) {
                                throw CancellationException("Encryption cancelled")
                            }

                            val bytesRead = readChunkFully(bufferedIn, plainBuffer)
                            if (bytesRead <= 0) break

                            digest.update(plainBuffer, 0, bytesRead)

                            secureRandom.nextBytes(ivBuffer)
                            cipher.init(
                                Cipher.ENCRYPT_MODE,
                                dekKey,
                                GCMParameterSpec(GCM_TAG_BITS, ivBuffer)
                            )
                            writeIntBigEndian(aadBuffer, chunkIndex)
                            cipher.updateAAD(aadBuffer)

                            val cipherLen = cipher.doFinal(plainBuffer, 0, bytesRead, cipherBuffer, 0)
                            bufferedOut.write(ivBuffer, 0, GCM_IV_LENGTH)
                            bufferedOut.write(cipherBuffer, 0, cipherLen)

                            totalPlaintext += bytesRead.toLong()
                            chunkIndex++
                            onBytesProcessed(totalPlaintext, expectedSizeBytes)
                        }
                        bufferedOut.flush()

                        if (totalPlaintext <= 0L || chunkIndex <= 0) {
                            throw IllegalStateException("Source media stream was empty")
                        }

                        // Patch final v2 header in-place via positional FileChannel write (no reopen).
                        val headerBuf = ByteBuffer.allocate(V2_HEADER_SIZE).apply {
                            put(MAGIC)
                            putInt(FORMAT_VERSION_V2)
                            putInt(chunkSize)
                            putLong(totalPlaintext)
                            putInt(chunkIndex)
                            put(wrappedDekIv)
                            putInt(wrappedDek.size)
                            put(wrappedDek)
                            flip()
                        }
                        val channel = fos.channel
                        while (headerBuf.hasRemaining()) {
                            channel.write(headerBuf, headerBuf.position().toLong())
                        }

                        // Single fsync BEFORE BufferedOutputStream.close() cascades and closes fos.
                        if (syncToDisk) {
                            fos.fd.sync()
                        }
                    }
                }
            }

            if (destFile.exists()) destFile.delete()
            if (!tempFile.renameTo(destFile)) {
                tempFile.copyTo(destFile, overwrite = true)
                tempFile.delete()
            }

            val shaHex = digest.digest().toHexString()
            return EncryptionOutcome(
                plaintextBytes = totalPlaintext,
                encryptedFileBytes = destFile.length(),
                chunkSize = chunkSize,
                chunkCount = chunkIndex,
                plaintextSha256Hex = shaHex,
                formatVersion = FORMAT_VERSION_V2
            )
        } catch (t: Throwable) {
            if (tempFile.exists()) tempFile.delete()
            if (destFile.exists()) destFile.delete()
            throw t
        } finally {
            plainBuffer.fill(0)
            cipherBuffer.fill(0)
            ivBuffer.fill(0)
            aadBuffer.fill(0)
        }
    }

    /**
     * Full sequential streaming integrity verification: reads every encrypted chunk from disk
     * in a single buffered pass, unwraps the v2 DEK ONCE from Android Keystore (or uses the KEK
     * directly for legacy v1 files), authenticates every AES-256-GCM tag and AAD index, confirms
     * exact file length, and verifies the recomputed plaintext SHA-256 matches [expectedSha256Hex].
     */
    fun verifyEncryptedFile(
        file: File,
        expectedPlaintextBytes: Long,
        expectedSha256Hex: String,
        isCancelled: () -> Boolean = { false },
        onBytesVerified: (verifiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): VerificationOutcome {
        return verifyEncryptedFileWithKey(
            secretKey = getOrCreateMasterKey(),
            file = file,
            expectedPlaintextBytes = expectedPlaintextBytes,
            expectedSha256Hex = expectedSha256Hex,
            isCancelled = isCancelled,
            onBytesVerified = onBytesVerified
        )
    }

    internal fun verifyEncryptedFileWithKey(
        secretKey: SecretKey,
        file: File,
        expectedPlaintextBytes: Long,
        expectedSha256Hex: String,
        isCancelled: () -> Boolean = { false },
        onBytesVerified: (verifiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): VerificationOutcome {
        val fileLength = file.length()
        require(file.exists() && fileLength >= HEADER_SIZE) {
            "Encrypted vault file missing or truncated"
        }

        val digest = MessageDigest.getInstance("SHA-256")
        var totalVerified = 0L

        BufferedInputStream(FileInputStream(file), MAX_IO_BUFFER).use { bufferedIn ->
            val dis = DataInputStream(bufferedIn)
            val header = readHeader(dis)
            require(header.plaintextLength == expectedPlaintextBytes) {
                "Header plaintext size mismatch (expected $expectedPlaintextBytes, got ${header.plaintextLength})"
            }
            val expectedFileBytes = header.dataOffset +
                header.plaintextLength +
                header.chunkCount.toLong() * CHUNK_OVERHEAD.toLong()
            require(fileLength == expectedFileBytes) {
                "Encrypted file size mismatch (expected $expectedFileBytes, got $fileLength)"
            }

            // Unwrap v2 DEK once via Keystore; legacy v1 files verify chunks directly with KEK.
            val contentKey = unwrapDek(secretKey, header)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val ivBuffer = ByteArray(GCM_IV_LENGTH)
            val aadBuffer = ByteArray(4)
            val cipherBuffer = ByteArray(header.chunkSize + GCM_TAG_BYTES)
            val plainBuffer = ByteArray(header.chunkSize)

            try {
                for (i in 0 until header.chunkCount) {
                    if (isCancelled()) {
                        throw CancellationException("Verification cancelled")
                    }
                    val expectedPlainLen = if (i == header.chunkCount - 1) {
                        (header.plaintextLength - i.toLong() * header.chunkSize.toLong()).toInt()
                    } else {
                        header.chunkSize
                    }
                    require(expectedPlainLen > 0) { "Invalid chunk plaintext length: $expectedPlainLen" }
                    val cipherLen = expectedPlainLen + GCM_TAG_BYTES

                    dis.readFully(ivBuffer, 0, GCM_IV_LENGTH)
                    dis.readFully(cipherBuffer, 0, cipherLen)

                    cipher.init(
                        Cipher.DECRYPT_MODE,
                        contentKey,
                        GCMParameterSpec(GCM_TAG_BITS, ivBuffer)
                    )
                    writeIntBigEndian(aadBuffer, i)
                    cipher.updateAAD(aadBuffer)
                    val decodedLen = cipher.doFinal(cipherBuffer, 0, cipherLen, plainBuffer, 0)
                    digest.update(plainBuffer, 0, decodedLen)
                    totalVerified += decodedLen.toLong()
                    onBytesVerified(totalVerified, header.plaintextLength)
                }
            } finally {
                ivBuffer.fill(0)
                aadBuffer.fill(0)
                cipherBuffer.fill(0)
                plainBuffer.fill(0)
            }

            require(totalVerified == expectedPlaintextBytes) {
                "Verified byte count mismatch"
            }
            val recomputedSha = digest.digest().toHexString()
            if (expectedSha256Hex.isNotBlank()) {
                require(recomputedSha.equals(expectedSha256Hex, ignoreCase = true)) {
                    "Cryptographic SHA-256 integrity check failed"
                }
            }
            return VerificationOutcome(
                verified = true,
                verifiedBytes = totalVerified,
                verifiedChunks = header.chunkCount,
                sha256Hex = recomputedSha
            )
        }
    }

    fun readHeader(file: File): VaultFileHeader {
        RandomAccessFile(file, "r").use { raf ->
            return readHeader(raf)
        }
    }

    fun readHeader(raf: RandomAccessFile): VaultFileHeader {
        raf.seek(0L)
        val magic = ByteArray(4)
        raf.readFully(magic)
        require(magic.contentEquals(MAGIC)) { "Invalid vault file header" }
        val version = raf.readInt()
        require(version == FORMAT_VERSION_V1 || version == FORMAT_VERSION_V2) {
            "Unsupported vault file version: $version"
        }
        val chunkSize = raf.readInt()
        require(chunkSize > 0 && chunkSize <= 4 * 1024 * 1024) { "Invalid chunk size: $chunkSize" }
        val plaintextLength = raf.readLong()
        require(plaintextLength >= 0L) { "Invalid plaintext length: $plaintextLength" }
        val chunkCount = raf.readInt()
        require(chunkCount >= 0) { "Invalid chunk count: $chunkCount" }

        return if (version == FORMAT_VERSION_V2) {
            val wrappedDekIv = ByteArray(GCM_IV_LENGTH)
            raf.readFully(wrappedDekIv)
            val wrappedDekLen = raf.readInt()
            require(wrappedDekLen == WRAPPED_DEK_BYTES) {
                "Invalid wrapped DEK length: $wrappedDekLen"
            }
            val wrappedDek = ByteArray(wrappedDekLen)
            raf.readFully(wrappedDek)
            VaultFileHeader(version, chunkSize, plaintextLength, chunkCount, wrappedDekIv, wrappedDek)
        } else {
            VaultFileHeader(version, chunkSize, plaintextLength, chunkCount)
        }
    }

    private fun readHeader(dis: DataInputStream): VaultFileHeader {
        val magic = ByteArray(4)
        dis.readFully(magic)
        require(magic.contentEquals(MAGIC)) { "Invalid vault file header" }
        val version = dis.readInt()
        require(version == FORMAT_VERSION_V1 || version == FORMAT_VERSION_V2) {
            "Unsupported vault file version: $version"
        }
        val chunkSize = dis.readInt()
        require(chunkSize > 0 && chunkSize <= 4 * 1024 * 1024) { "Invalid chunk size: $chunkSize" }
        val plaintextLength = dis.readLong()
        require(plaintextLength >= 0L) { "Invalid plaintext length: $plaintextLength" }
        val chunkCount = dis.readInt()
        require(chunkCount >= 0) { "Invalid chunk count: $chunkCount" }

        return if (version == FORMAT_VERSION_V2) {
            val wrappedDekIv = ByteArray(GCM_IV_LENGTH)
            dis.readFully(wrappedDekIv)
            val wrappedDekLen = dis.readInt()
            require(wrappedDekLen == WRAPPED_DEK_BYTES) {
                "Invalid wrapped DEK length: $wrappedDekLen"
            }
            val wrappedDek = ByteArray(wrappedDekLen)
            dis.readFully(wrappedDek)
            VaultFileHeader(version, chunkSize, plaintextLength, chunkCount, wrappedDekIv, wrappedDek)
        } else {
            VaultFileHeader(version, chunkSize, plaintextLength, chunkCount)
        }
    }

    /**
     * Decrypts a single chunk [chunkIndex] using 64-bit Long offset math (supports > 4 GB files)
     * and verifies the 128-bit AES-GCM authentication tag before returning bytes.
     * Prefer [openDecryptSession] when reading multiple chunks to unwrap v2 DEKs only once.
     */
    fun decryptChunk(raf: RandomAccessFile, header: VaultFileHeader, chunkIndex: Int): ByteArray {
        return decryptChunkWithKey(getOrCreateMasterKey(), raf, header, chunkIndex)
    }

    internal fun decryptChunkWithKey(
        secretKey: SecretKey,
        raf: RandomAccessFile,
        header: VaultFileHeader,
        chunkIndex: Int
    ): ByteArray {
        require(chunkIndex in 0 until header.chunkCount) { "Chunk index out of bounds: $chunkIndex" }
        val contentKey = unwrapDek(secretKey, header)
        val chunkSizeLong = header.chunkSize.toLong()
        val plainLen = if (chunkIndex == header.chunkCount - 1) {
            (header.plaintextLength - chunkIndex.toLong() * chunkSizeLong).toInt()
        } else {
            header.chunkSize
        }
        require(plainLen > 0) { "Invalid chunk plaintext length: $plainLen" }

        val frameOffset = header.dataOffset +
            chunkIndex.toLong() * (chunkSizeLong + CHUNK_OVERHEAD.toLong())
        val iv = ByteArray(GCM_IV_LENGTH)
        val ciphertext = ByteArray(plainLen + GCM_TAG_BYTES)

        synchronized(raf) {
            raf.seek(frameOffset)
            raf.readFully(iv)
            raf.readFully(ciphertext)
        }

        val cipher = Cipher.getInstance(TRANSFORMATION)
        try {
            cipher.init(
                Cipher.DECRYPT_MODE,
                contentKey,
                GCMParameterSpec(GCM_TAG_BITS, iv)
            )
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw VaultKeyInvalidatedException(
                "Vault master key was permanently invalidated by Android Keystore.",
                e
            )
        }
        val aad = ByteArray(4)
        writeIntBigEndian(aad, chunkIndex)
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext)
    }

    /**
     * Decrypts an entire encrypted file into RAM. Intended only for small images and thumbnails.
     */
    fun decryptFileToBytes(file: File): ByteArray {
        openDecryptSession(file).use { session ->
            val header = session.header
            if (header.plaintextLength <= 0L) return ByteArray(0)
            require(header.plaintextLength <= 100L * 1024L * 1024L) {
                "File too large for in-memory decrypt; use streaming DataSource"
            }
            val output = ByteArrayOutputStream(header.plaintextLength.toInt())
            val scratch = ByteArray(header.chunkSize)
            try {
                for (i in 0 until header.chunkCount) {
                    val len = session.decryptChunkInto(i, scratch)
                    output.write(scratch, 0, len)
                }
                return output.toByteArray()
            } finally {
                scratch.fill(0)
            }
        }
    }

    private fun readChunkFully(input: InputStream, target: ByteArray): Int {
        var total = 0
        while (total < target.size) {
            val read = input.read(target, total, target.size - total)
            if (read == -1) break
            total += read
        }
        return total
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
