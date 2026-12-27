package com.vibe.music

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import androidx.annotation.OptIn
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.Executors

object ArtLoader {
    private val cache = object : LruCache<String, ByteArray>(20 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size
    }
    // A miss is only remembered for a short while: a thumbnail that failed because the system was busy
    // (many covers requested at once while a list animates in) must be retried, not blanked until restart.
    private val missing = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private const val MISS_TTL_MS = 20_000L

    // At most three covers are decoded at the same time; the rest wait instead of starving each other.
    private val gate = java.util.concurrent.Semaphore(3)

    fun clearMissing() {
        missing.clear()
    }

    fun bytes(context: Context, id: String): ByteArray? {
        cache.get(id)?.let { return it }
        val missAt = missing[id]
        if (missAt != null) {
            if (System.currentTimeMillis() - missAt < MISS_TTL_MS) return null
            missing.remove(id)
        }
        val bmp = try {
            gate.acquire()
            try {
                cache.get(id)?.let { return it }
                load(context, id)
            } finally {
                gate.release()
            }
        } catch (_: InterruptedException) {
            null
        }
        if (bmp == null) {
            missing[id] = System.currentTimeMillis()
            return null
        }
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 88, out)
        val data = out.toByteArray()
        cache.put(id, data)
        return data
    }

    private fun load(context: Context, id: String): Bitmap? {
        val numeric = id.toLongOrNull()
        if (numeric != null) {
            val uri = ContentUris.withAppendedId(
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL),
                numeric
            )
            try {
                return context.contentResolver.loadThumbnail(uri, Size(512, 512), null)
            } catch (_: Exception) {
            }
            return embedded(context, uri)
        }
        val uri = Library.songs[id]?.uri ?: return null
        return embedded(context, uri)
    }

    private fun embedded(context: Context, uri: Uri): Bitmap? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(context, uri)
            val b = r.embeddedPicture ?: return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(b, 0, b.size, bounds)
            var sample = 1
            while (bounds.outWidth / sample > 1024 || bounds.outHeight / sample > 1024) sample *= 2
            BitmapFactory.decodeByteArray(b, 0, b.size, BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (_: Exception) {
            null
        } finally {
            try {
                r.release()
            } catch (_: Exception) {
            }
        }
    }
}

@OptIn(UnstableApi::class)
class ArtBitmapLoader(private val context: Context) : BitmapLoader {
    private val delegate = DataSourceBitmapLoader(context)
    private val executor = MoreExecutors.listeningDecorator(Executors.newFixedThreadPool(2))

    override fun supportsMimeType(mimeType: String): Boolean = delegate.supportsMimeType(mimeType)

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> = delegate.decodeBitmap(data)

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> {
        if (uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY) {
            return executor.submit(Callable<Bitmap> {
                val id = ContentUris.parseId(uri).toString()
                val data = ArtLoader.bytes(context, id) ?: throw IllegalStateException("no art")
                BitmapFactory.decodeByteArray(data, 0, data.size) ?: throw IllegalStateException("bad art")
            })
        }
        return delegate.loadBitmap(uri)
    }
}
