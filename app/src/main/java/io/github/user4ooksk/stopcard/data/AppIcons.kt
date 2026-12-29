package io.github.user4ooksk.stopcard.data

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.util.LruCache
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Loads app icons off the main thread and shares concurrent requests for the same bitmap. */
class AppIcons(context: Context, private val scope: CoroutineScope) {
    private data class Key(val packageName: String, val sizePx: Int)
    private data class Pending(val token: Any, val bitmap: Deferred<Bitmap?>)

    private val pm = context.packageManager
    private val lock = Any()
    private val pending = mutableMapOf<Key, Pending>()
    private val cache = object : LruCache<Key, Bitmap>(CACHE_BYTES) {
        override fun sizeOf(key: Key, value: Bitmap) = value.allocationByteCount
    }
    private val versions = mutableMapOf<String, MutableStateFlow<Long>>()
    fun version(packageName: String): StateFlow<Long> = synchronized(lock) {
        versions.getOrPut(packageName) { MutableStateFlow(0L) }
    }

    fun cached(packageName: String, sizePx: Int): Bitmap? = synchronized(lock) {
        cache.get(Key(packageName, sizePx))
    }

    suspend fun load(packageName: String, sizePx: Int): Bitmap? {
        val key = Key(packageName, sizePx)
        val bitmap = synchronized(lock) {
            cache.get(key)?.let { return it }
            pending[key]?.bitmap ?: startLoad(key)
        }
        return bitmap.await()
    }

    private fun startLoad(key: Key): Deferred<Bitmap?> {
        val token = Any()
        val bitmap = scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val decoded = try {
                pm.getApplicationIcon(key.packageName).toBitmap(key.sizePx, key.sizePx)
            } catch (_: PackageManager.NameNotFoundException) {
                null
            }
            synchronized(lock) {
                if (pending[key]?.token !== token) return@synchronized null
                if (decoded != null) cache.put(key, decoded)
                decoded
            }
        }
        pending[key] = Pending(token, bitmap)
        bitmap.invokeOnCompletion {
            synchronized(lock) { if (pending[key]?.token === token) pending.remove(key) }
        }
        return bitmap
    }

    fun invalidate(packageName: String) {
        synchronized(lock) {
            val removed = pending.keys.filter { it.packageName == packageName }
            removed.forEach { pending.remove(it)?.bitmap?.cancel() }
            cache.snapshot().keys.filter { it.packageName == packageName }.forEach { cache.remove(it) }
            versions[packageName]?.let { it.value++ }
        }
    }

    @Suppress("DEPRECATION")
    fun trimMemory(level: Int) {
        synchronized(lock) {
            when {
                level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> {
                    val removed = pending.toMap()
                    pending.clear()
                    removed.forEach { (key, load) ->
                        load.bitmap.cancel()
                        versions[key.packageName]?.let { it.value++ }
                    }
                    cache.evictAll()
                }
                level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> cache.trimToSize(CACHE_BYTES / 2)
            }
        }
    }

    private companion object {
        const val CACHE_BYTES = 24 * 1024 * 1024
    }
}
