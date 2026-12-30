package com.example.data.security

import android.util.LruCache

/**
 * Volatile RAM-only cache for decrypted thumbnail bytes. Wiped immediately when the vault locks
 * so sensitive images never remain in memory while locked.
 */
class InMemoryThumbnailCache(maxSizeBytes: Int = 24 * 1024 * 1024) {

    private val cache = object : LruCache<Long, ByteArray>(maxSizeBytes) {
        override fun sizeOf(key: Long, value: ByteArray): Int = value.size.coerceAtLeast(1)
    }

    fun get(id: Long): ByteArray? = cache.get(id)

    fun put(id: Long, bytes: ByteArray) {
        cache.put(id, bytes)
    }

    fun remove(id: Long) {
        cache.remove(id)?.fill(0)
    }

    fun clear() {
        val snapshot = cache.snapshot()
        cache.evictAll()
        snapshot.values.forEach { it.fill(0) }
    }
}
