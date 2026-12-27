package com.pego.music.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.ListeningExecutorService
import com.google.common.util.concurrent.MoreExecutors
import com.pego.music.core.network.OkHttpDownloader
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

/**
 * Custom Media3 [BitmapLoader] that decodes private `file://` offline covers, `content://` URIs,
 * and `http(s)://` thumbnails directly into scaled [Bitmap] instances so Android's floating top
 * media window, lock screen, and Bluetooth AVRCP always receive real artwork pixels.
 */
@UnstableApi
class PegoBitmapLoader(
    private val context: Context
) : BitmapLoader {

    private val executor: ListeningExecutorService =
        MoreExecutors.listeningDecorator(Executors.newFixedThreadPool(2))

    private val cache = object : LruCache<String, Bitmap>(24) {}

    override fun supportsMimeType(mimeType: String): Boolean {
        return mimeType.startsWith("image/", ignoreCase = true)
    }

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> {
        return executor.submit<Bitmap> {
            decodeScaledBytes(data) ?: throw IOException("No se pudo decodificar la portada")
        }
    }

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> {
        val key = uri.toString()
        cache.get(key)?.let { cached ->
            if (!cached.isRecycled) {
                return com.google.common.util.concurrent.Futures.immediateFuture(cached)
            }
        }

        return executor.submit<Bitmap> {
            val bytes = when (uri.scheme?.lowercase()) {
                "file" -> {
                    val path = uri.path ?: throw IOException("Ruta de portada inválida")
                    val f = File(path)
                    if (!f.exists() || f.length() == 0L) throw IOException("Portada no encontrada")
                    f.readBytes()
                }
                "content" -> {
                    context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IOException("No se pudo leer portada content://")
                }
                "http", "https" -> {
                    val req = Request.Builder()
                        .url(key)
                        .header("User-Agent", OkHttpDownloader.USER_AGENT)
                        .get()
                        .build()
                    OkHttpDownloader.getInstance().client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} cargando portada")
                        resp.body?.bytes() ?: throw IOException("Respuesta vacía")
                    }
                }
                else -> throw IOException("Esquema de portada no soportado: ${uri.scheme}")
            }

            val bitmap = decodeScaledBytes(bytes)
                ?: throw IOException("No se pudo decodificar la imagen de portada")
            cache.put(key, bitmap)
            bitmap
        }
    }

    private fun decodeScaledBytes(bytes: ByteArray): Bitmap? {
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
        var sampleSize = 1
        while (maxDim / sampleSize > MAX_NOTIFICATION_ART_PX) {
            sampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    companion object {
        private const val MAX_NOTIFICATION_ART_PX = 512
    }
}
