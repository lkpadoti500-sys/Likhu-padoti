package com.example.data.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.io.BufferedInputStream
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
import java.util.ArrayDeque
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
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
 * Format Version 2 (default — high-speed parallel envelope encryption):
 *   - Hardware-backed Android Keystore AES-256-GCM Master Key (KEK) never leaves TEE/Keystore.
 *   - A fresh random 256-bit Data Encryption Key (DEK) is generated per file and wrapped ONCE by
 *     the hardware KEK (1 Keystore IPC call per file instead of hundreds/thousands per video).
 *   - Large files (>= 4 MB) stream through a bounded multi-core AES-256-GCM worker pool
 *     (<= 24 MB RAM cap regardless of video size) with deterministic unique per-chunk nonces
 *     (random 8-byte file salt || 4-byte chunk counter, NIST SP 800-38D §8.2.1), direct
 *     FileChannel bulk writes, and overlapped SHA-256 hashing.
 *   - Legacy v1 files (24-byte header, direct KEK per chunk) remain 100% readable & verifiable.
 */
class KeystoreCryptoManager {

    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "obsidian_vault_master_key_v1"
        const val ALGORITHM_LABEL = "AES-256-GCM"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_LENGTH = 12
        private const val NONCE_PREFIX_BYTES = 8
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
        private const val MAX_IO_BUFFER = 4 * 1024 * 1024 // 4 MB sequential buffered I/O
        private const val PARALLEL_THRESHOLD_BYTES = 4L * 1024L * 1024L // >= 4 MB uses worker pool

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
            maxOf(chunkSize, if (chunkSize >= CHUNK_LARGE) MAX_IO_BUFFER else chunkSize * 4)
                .coerceAtMost(MAX_IO_BUFFER)

        private fun workerCount(): Int =
            Runtime.getRuntime().availableProcessors().coerceIn(2, 4)

        private fun writeIntBigEndian(target: ByteArray, offset: Int, value: Int) {
            target[offset] = (value ushr 24).toByte()
            target[offset + 1] = (value ushr 16).toByte()
            target[offset + 2] = (value ushr 8).toByte()
            target[offset + 3] = value.toByte()
        }

        private fun buildChunkIv(prefix: ByteArray, chunkIndex: Int, outIv: ByteArray) {
            System.arraycopy(prefix, 0, outIv, 0, NONCE_PREFIX_BYTES)
            writeIntBigEndian(outIv, NONCE_PREFIX_BYTES, chunkIndex)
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

    private class EncryptSlot(chunkSize: Int) {
        val plain = ByteArray(chunkSize)
        val frame = ByteArray(GCM_IV_LENGTH + chunkSize + GCM_TAG_BYTES)
        val frameBuf: ByteBuffer = ByteBuffer.wrap(frame)
        fun clear() {
            plain.fill(0)
            frame.fill(0)
        }
    }

    private class VerifySlot(chunkSize: Int) {
        val iv = ByteArray(GCM_IV_LENGTH)
        val cipher = ByteArray(chunkSize + GCM_TAG_BYTES)
        val plain = ByteArray(chunkSize)
        fun clear() {
            iv.fill(0)
            cipher.fill(0)
            plain.fill(0)
        }
    }

    private class PendingEncryptChunk(
        val slot: EncryptSlot,
        val chunkIndex: Int,
        val plainLen: Int,
        val encryptFuture: Future<Int>,
        val hashFuture: Future<Unit>
    )

    private class PendingVerifyChunk(
        val slot: VerifySlot,
        val plainLen: Int,
        val decryptFuture: Future<Int>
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
            writeIntBigEndian(aadBuffer, 0, chunkIndex)
            cipher.updateAAD(aadBuffer)
            val output = ByteArray(plainLen)
            cipher.doFinal(cipherBuffer, 0, cipherLen, output, 0)
            output
        }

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
            writeIntBigEndian(aadBuffer, 0, chunkIndex)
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
        val noncePrefix = ByteArray(NONCE_PREFIX_BYTES)
        secureRandom.nextBytes(rawDek)
        secureRandom.nextBytes(noncePrefix)
        val (wrappedDekIv, wrappedDek) = try {
            wrapDek(secretKey, rawDek)
        } catch (t: Throwable) {
            rawDek.fill(0)
            noncePrefix.fill(0)
            throw t
        }
        val dekKey = try {
            SecretKeySpec(rawDek, "AES")
        } finally {
            rawDek.fill(0)
        }

        val useParallel = expectedSizeBytes >= PARALLEL_THRESHOLD_BYTES || expectedSizeBytes <= 0L && chunkSize >= CHUNK_MEDIUM
        return try {
            if (useParallel) {
                encryptParallelPipeline(
                    inputStream = inputStream,
                    tempFile = tempFile,
                    destFile = destFile,
                    dekKey = dekKey,
                    noncePrefix = noncePrefix,
                    wrappedDekIv = wrappedDekIv,
                    wrappedDek = wrappedDek,
                    chunkSize = chunkSize,
                    ioBufSize = ioBufSize,
                    expectedSizeBytes = expectedSizeBytes,
                    syncToDisk = syncToDisk,
                    isCancelled = isCancelled,
                    onBytesProcessed = onBytesProcessed
                )
            } else {
                encryptSingleThread(
                    inputStream = inputStream,
                    tempFile = tempFile,
                    destFile = destFile,
                    dekKey = dekKey,
                    noncePrefix = noncePrefix,
                    wrappedDekIv = wrappedDekIv,
                    wrappedDek = wrappedDek,
                    chunkSize = chunkSize,
                    ioBufSize = ioBufSize,
                    expectedSizeBytes = expectedSizeBytes,
                    syncToDisk = syncToDisk,
                    isCancelled = isCancelled,
                    onBytesProcessed = onBytesProcessed
                )
            }
        } catch (t: Throwable) {
            if (tempFile.exists()) tempFile.delete()
            if (destFile.exists()) destFile.delete()
            throw t
        } finally {
            noncePrefix.fill(0)
        }
    }

    private fun encryptSingleThread(
        inputStream: InputStream,
        tempFile: File,
        destFile: File,
        dekKey: SecretKey,
        noncePrefix: ByteArray,
        wrappedDekIv: ByteArray,
        wrappedDek: ByteArray,
        chunkSize: Int,
        ioBufSize: Int,
        expectedSizeBytes: Long,
        syncToDisk: Boolean,
        isCancelled: () -> Boolean,
        onBytesProcessed: (bytesWritten: Long, totalExpected: Long) -> Unit
    ): EncryptionOutcome {
        val plainBuffer = ByteArray(chunkSize)
        val frameBuffer = ByteArray(GCM_IV_LENGTH + chunkSize + GCM_TAG_BYTES)
        val frameByteBuf = ByteBuffer.wrap(frameBuffer)
        val ivBuffer = ByteArray(GCM_IV_LENGTH)
        val aadBuffer = ByteArray(4)
        val digest = MessageDigest.getInstance("SHA-256")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        var totalPlaintext = 0L
        var chunkIndex = 0

        try {
            BufferedInputStream(inputStream, ioBufSize).use { bufferedIn ->
                FileOutputStream(tempFile).use { fos ->
                    val channel = fos.channel
                    // Reserve 88-byte v2 header; patched via positional FileChannel write.
                    val reservedHeader = ByteBuffer.allocate(V2_HEADER_SIZE)
                    while (reservedHeader.hasRemaining()) channel.write(reservedHeader)

                    while (true) {
                        if (isCancelled()) throw CancellationException("Encryption cancelled")
                        val bytesRead = readChunkFully(bufferedIn, plainBuffer)
                        if (bytesRead <= 0) break

                        digest.update(plainBuffer, 0, bytesRead)

                        buildChunkIv(noncePrefix, chunkIndex, ivBuffer)
                        System.arraycopy(ivBuffer, 0, frameBuffer, 0, GCM_IV_LENGTH)
                        cipher.init(
                            Cipher.ENCRYPT_MODE,
                            dekKey,
                            GCMParameterSpec(GCM_TAG_BITS, ivBuffer)
                        )
                        writeIntBigEndian(aadBuffer, 0, chunkIndex)
                        cipher.updateAAD(aadBuffer)
                        val cipherLen = cipher.doFinal(plainBuffer, 0, bytesRead, frameBuffer, GCM_IV_LENGTH)

                        frameByteBuf.clear()
                        frameByteBuf.limit(GCM_IV_LENGTH + cipherLen)
                        while (frameByteBuf.hasRemaining()) channel.write(frameByteBuf)

                        totalPlaintext += bytesRead.toLong()
                        chunkIndex++
                        onBytesProcessed(totalPlaintext, expectedSizeBytes)
                    }

                    if (totalPlaintext <= 0L || chunkIndex <= 0) {
                        throw IllegalStateException("Source media stream was empty")
                    }

                    writeV2Header(channel, chunkSize, totalPlaintext, chunkIndex, wrappedDekIv, wrappedDek)
                    if (syncToDisk) fos.fd.sync()
                }
            }
            return finalizeEncryptedFile(
                tempFile, destFile, totalPlaintext, chunkSize, chunkIndex, digest.digest().toHexString()
            )
        } finally {
            plainBuffer.fill(0)
            frameBuffer.fill(0)
            ivBuffer.fill(0)
            aadBuffer.fill(0)
        }
    }

    /**
     * Bounded multi-core encryption pipeline: overlaps stream reading, ordered SHA-256 hashing,
     * parallel AES-256-GCM encryption across 2–4 worker threads, and direct FileChannel writes.
     * Memory stays strictly bounded to `(workerCount + 2)` chunk slots (<= ~12 MB for 1 MB chunks).
     */
    private fun encryptParallelPipeline(
        inputStream: InputStream,
        tempFile: File,
        destFile: File,
        dekKey: SecretKey,
        noncePrefix: ByteArray,
        wrappedDekIv: ByteArray,
        wrappedDek: ByteArray,
        chunkSize: Int,
        ioBufSize: Int,
        expectedSizeBytes: Long,
        syncToDisk: Boolean,
        isCancelled: () -> Boolean,
        onBytesProcessed: (bytesWritten: Long, totalExpected: Long) -> Unit
    ): EncryptionOutcome {
        val workers = workerCount()
        val poolSize = workers + 2
        val freeSlots = ArrayBlockingQueue<EncryptSlot>(poolSize)
        val allSlots = ArrayList<EncryptSlot>(poolSize)
        repeat(poolSize) {
            val slot = EncryptSlot(chunkSize)
            allSlots.add(slot)
            freeSlots.put(slot)
        }

        val workerCipher = ThreadLocal.withInitial { Cipher.getInstance(TRANSFORMATION) }
        val workerIv = ThreadLocal.withInitial { ByteArray(GCM_IV_LENGTH) }
        val workerAad = ThreadLocal.withInitial { ByteArray(4) }
        val encryptExecutor = Executors.newFixedThreadPool(workers)
        val hashExecutor = Executors.newSingleThreadExecutor()
        val digest = MessageDigest.getInstance("SHA-256")
        val inFlight = ArrayDeque<PendingEncryptChunk>(poolSize)
        var totalPlaintext = 0L
        var chunkIndex = 0

        try {
            BufferedInputStream(inputStream, ioBufSize).use { bufferedIn ->
                FileOutputStream(tempFile).use { fos ->
                    val channel = fos.channel
                    val reservedHeader = ByteBuffer.allocate(V2_HEADER_SIZE)
                    while (reservedHeader.hasRemaining()) channel.write(reservedHeader)

                    fun drainOne() {
                        val pending = inFlight.removeFirst()
                        val frameLen = unwrapFuture { pending.encryptFuture.get() }
                        unwrapFuture { pending.hashFuture.get() }
                        val buf = pending.slot.frameBuf
                        buf.clear()
                        buf.limit(frameLen)
                        while (buf.hasRemaining()) channel.write(buf)
                        totalPlaintext += pending.plainLen.toLong()
                        freeSlots.put(pending.slot)
                        onBytesProcessed(totalPlaintext, expectedSizeBytes)
                    }

                    while (true) {
                        if (isCancelled()) throw CancellationException("Encryption cancelled")
                        if (inFlight.size >= poolSize) {
                            drainOne()
                        }
                        val slot = freeSlots.take()
                        val bytesRead = readChunkFully(bufferedIn, slot.plain)
                        if (bytesRead <= 0) {
                            freeSlots.put(slot)
                            break
                        }

                        val currentIndex = chunkIndex++
                        val hashFuture = hashExecutor.submit<Unit> {
                            digest.update(slot.plain, 0, bytesRead)
                        }
                        val encryptFuture = encryptExecutor.submit<Int> {
                            val cipher = workerCipher.get()!!
                            val iv = workerIv.get()!!
                            val aad = workerAad.get()!!
                            buildChunkIv(noncePrefix, currentIndex, iv)
                            System.arraycopy(iv, 0, slot.frame, 0, GCM_IV_LENGTH)
                            cipher.init(
                                Cipher.ENCRYPT_MODE,
                                dekKey,
                                GCMParameterSpec(GCM_TAG_BITS, iv)
                            )
                            writeIntBigEndian(aad, 0, currentIndex)
                            cipher.updateAAD(aad)
                            val cipherLen = cipher.doFinal(slot.plain, 0, bytesRead, slot.frame, GCM_IV_LENGTH)
                            GCM_IV_LENGTH + cipherLen
                        }
                        inFlight.addLast(
                            PendingEncryptChunk(slot, currentIndex, bytesRead, encryptFuture, hashFuture)
                        )
                    }

                    while (inFlight.isNotEmpty()) {
                        if (isCancelled()) throw CancellationException("Encryption cancelled")
                        drainOne()
                    }

                    if (totalPlaintext <= 0L || chunkIndex <= 0) {
                        throw IllegalStateException("Source media stream was empty")
                    }

                    writeV2Header(channel, chunkSize, totalPlaintext, chunkIndex, wrappedDekIv, wrappedDek)
                    if (syncToDisk) fos.fd.sync()
                }
            }
            return finalizeEncryptedFile(
                tempFile, destFile, totalPlaintext, chunkSize, chunkIndex, digest.digest().toHexString()
            )
        } finally {
            encryptExecutor.shutdownNow()
            hashExecutor.shutdownNow()
            allSlots.forEach { it.clear() }
        }
    }

    private fun writeV2Header(
        channel: java.nio.channels.FileChannel,
        chunkSize: Int,
        totalPlaintext: Long,
        chunkCount: Int,
        wrappedDekIv: ByteArray,
        wrappedDek: ByteArray
    ) {
        val headerBuf = ByteBuffer.allocate(V2_HEADER_SIZE).apply {
            put(MAGIC)
            putInt(FORMAT_VERSION_V2)
            putInt(chunkSize)
            putLong(totalPlaintext)
            putInt(chunkCount)
            put(wrappedDekIv)
            putInt(wrappedDek.size)
            put(wrappedDek)
            flip()
        }
        while (headerBuf.hasRemaining()) {
            channel.write(headerBuf, headerBuf.position().toLong())
        }
    }

    private fun finalizeEncryptedFile(
        tempFile: File,
        destFile: File,
        totalPlaintext: Long,
        chunkSize: Int,
        chunkIndex: Int,
        shaHex: String
    ): EncryptionOutcome {
        if (destFile.exists()) destFile.delete()
        if (!tempFile.renameTo(destFile)) {
            tempFile.copyTo(destFile, overwrite = true)
            tempFile.delete()
        }
        return EncryptionOutcome(
            plaintextBytes = totalPlaintext,
            encryptedFileBytes = destFile.length(),
            chunkSize = chunkSize,
            chunkCount = chunkIndex,
            plaintextSha256Hex = shaHex,
            formatVersion = FORMAT_VERSION_V2
        )
    }

    /**
     * Full integrity verification: reads every encrypted chunk sequentially from disk, unwraps the
     * v2 DEK ONCE from Android Keystore (or uses the KEK directly for legacy v1 files),
     * authenticates every AES-256-GCM tag and AAD index (in parallel for large files >= 4 MB),
     * confirms exact file length, and verifies recomputed plaintext SHA-256 matches [expectedSha256Hex].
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

            val contentKey = unwrapDek(secretKey, header)
            val useParallel = header.chunkCount >= 4 && header.plaintextLength >= PARALLEL_THRESHOLD_BYTES

            if (useParallel) {
                val workers = workerCount()
                val poolSize = workers + 2
                val freeSlots = ArrayBlockingQueue<VerifySlot>(poolSize)
                val allSlots = ArrayList<VerifySlot>(poolSize)
                repeat(poolSize) {
                    val slot = VerifySlot(header.chunkSize)
                    allSlots.add(slot)
                    freeSlots.put(slot)
                }
                val workerCipher = ThreadLocal.withInitial { Cipher.getInstance(TRANSFORMATION) }
                val workerAad = ThreadLocal.withInitial { ByteArray(4) }
                val executor = Executors.newFixedThreadPool(workers)
                val inFlight = ArrayDeque<PendingVerifyChunk>(poolSize)

                try {
                    fun drainOne() {
                        val pending = inFlight.removeFirst()
                        val decodedLen = unwrapFuture { pending.decryptFuture.get() }
                        digest.update(pending.slot.plain, 0, decodedLen)
                        totalVerified += decodedLen.toLong()
                        freeSlots.put(pending.slot)
                        onBytesVerified(totalVerified, header.plaintextLength)
                    }

                    for (i in 0 until header.chunkCount) {
                        if (isCancelled()) throw CancellationException("Verification cancelled")
                        if (inFlight.size >= poolSize) drainOne()

                        val expectedPlainLen = if (i == header.chunkCount - 1) {
                            (header.plaintextLength - i.toLong() * header.chunkSize.toLong()).toInt()
                        } else {
                            header.chunkSize
                        }
                        require(expectedPlainLen > 0) { "Invalid chunk plaintext length: $expectedPlainLen" }
                        val cipherLen = expectedPlainLen + GCM_TAG_BYTES

                        val slot = freeSlots.take()
                        dis.readFully(slot.iv, 0, GCM_IV_LENGTH)
                        dis.readFully(slot.cipher, 0, cipherLen)

                        val idx = i
                        val future = executor.submit<Int> {
                            val cipher = workerCipher.get()!!
                            val aad = workerAad.get()!!
                            cipher.init(
                                Cipher.DECRYPT_MODE,
                                contentKey,
                                GCMParameterSpec(GCM_TAG_BITS, slot.iv)
                            )
                            writeIntBigEndian(aad, 0, idx)
                            cipher.updateAAD(aad)
                            cipher.doFinal(slot.cipher, 0, cipherLen, slot.plain, 0)
                        }
                        inFlight.addLast(PendingVerifyChunk(slot, expectedPlainLen, future))
                    }

                    while (inFlight.isNotEmpty()) {
                        if (isCancelled()) throw CancellationException("Verification cancelled")
                        drainOne()
                    }
                } finally {
                    executor.shutdownNow()
                    allSlots.forEach { it.clear() }
                }
            } else {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                val ivBuffer = ByteArray(GCM_IV_LENGTH)
                val aadBuffer = ByteArray(4)
                val cipherBuffer = ByteArray(header.chunkSize + GCM_TAG_BYTES)
                val plainBuffer = ByteArray(header.chunkSize)

                try {
                    for (i in 0 until header.chunkCount) {
                        if (isCancelled()) throw CancellationException("Verification cancelled")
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
                        writeIntBigEndian(aadBuffer, 0, i)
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

    private inline fun <T> unwrapFuture(block: () -> T): T {
        return try {
            block()
        } catch (ee: ExecutionException) {
            throw ee.cause ?: ee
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
        writeIntBigEndian(aad, 0, chunkIndex)
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext)
    }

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
