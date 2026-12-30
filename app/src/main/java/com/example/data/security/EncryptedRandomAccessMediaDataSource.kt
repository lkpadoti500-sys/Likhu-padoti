package com.example.data.security

import android.media.MediaDataSource
import java.io.File
import kotlin.math.min

/**
 * Random-access [MediaDataSource] for [android.media.MediaMetadataRetriever] that decrypts ONLY
 * the exact AES-256-GCM chunks requested to extract a video frame or metadata — never decrypting
 * the full video file into RAM or writing plaintext to disk.
 *
 * Uses [KeystoreCryptoManager.DecryptSession] so v2 envelope DEKs are unwrapped only ONCE.
 */
class EncryptedRandomAccessMediaDataSource(
    encryptedFile: File,
    cryptoManager: KeystoreCryptoManager
) : MediaDataSource() {

    private val session = cryptoManager.openDecryptSession(encryptedFile)
    private val header = session.header

    // Bounded 3-chunk LRU cache strictly in RAM; zeroed on close().
    private val chunkCache = object : LinkedHashMap<Int, ByteArray>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, ByteArray>?): Boolean {
            if (size > 3) {
                eldest?.value?.fill(0)
                return true
            }
            return false
        }
    }

    override fun getSize(): Long = header.plaintextLength

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size <= 0) return 0
        if (position < 0L || position >= header.plaintextLength) return -1

        val available = (header.plaintextLength - position).coerceAtLeast(0L)
        val totalToRead = min(size.toLong(), available).toInt()
        if (totalToRead <= 0) return -1

        var remaining = totalToRead
        var currentPos = position
        var destOffset = offset

        while (remaining > 0) {
            val chunkIndex = (currentPos / header.chunkSize.toLong()).toInt()
            val offsetInChunk = (currentPos % header.chunkSize.toLong()).toInt()

            val chunkBytes = synchronized(chunkCache) {
                chunkCache[chunkIndex] ?: session.decryptChunk(chunkIndex).also {
                    chunkCache[chunkIndex] = it
                }
            }

            val copyLen = min(remaining, chunkBytes.size - offsetInChunk)
            if (copyLen <= 0) break

            System.arraycopy(chunkBytes, offsetInChunk, buffer, destOffset, copyLen)
            currentPos += copyLen.toLong()
            destOffset += copyLen
            remaining -= copyLen
        }

        return totalToRead - remaining
    }

    override fun close() {
        synchronized(chunkCache) {
            chunkCache.values.forEach { it.fill(0) }
            chunkCache.clear()
        }
        session.close()
    }
}
