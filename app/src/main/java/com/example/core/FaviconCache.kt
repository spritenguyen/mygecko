package com.example.core

import android.graphics.Bitmap
import android.util.LruCache

/**
 * Lightweight 4MB in-memory LruCache for 48dp favicons without adding Glide/Coil bloat.
 */
class FaviconCache {

    companion object {
        private const val MAX_CACHE_BYTES = 4 * 1024 * 1024 // 4 MB
    }

    private val cache = object : LruCache<String, Bitmap>(MAX_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    fun get(host: String): Bitmap? = if (host.isBlank()) null else cache.get(host)

    fun put(host: String, bitmap: Bitmap) {
        if (host.isBlank()) return
        val scaled = if (bitmap.width > 128 || bitmap.height > 128) {
            Bitmap.createScaledBitmap(bitmap, 96, 96, true)
        } else {
            bitmap
        }
        cache.put(host, scaled)
    }

    fun clear() {
        cache.evictAll()
    }
}
