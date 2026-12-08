package kz.sakishov.kinopulse.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.View
import android.widget.ImageView
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Loads official movie poster images and keeps a small memory and disk cache. */
internal class MoviePosterLoader(context: Context) {
    private val cacheDirectory = File(context.cacheDir, "movie-posters").apply { mkdirs() }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val workers: ExecutorService = Executors.newFixedThreadPool(3) { task ->
        Thread(task, "movie-poster-loader").apply { isDaemon = true }
    }
    private val memoryCache = object : LruCache<String, Bitmap>(memoryCacheSizeKb()) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    fun load(posterPath: String, image: ImageView, fallback: View) {
        val path = posterPath.trim().trimStart('/')
        if (path.isEmpty()) return
        image.tag = path
        memoryCache.get(path)?.let { bitmap ->
            image.setImageBitmap(bitmap)
            fallback.visibility = View.GONE
            return
        }

        workers.execute {
            val bitmap = loadFromDisk(path) ?: download(path)
            if (bitmap != null) memoryCache.put(path, bitmap)
            mainHandler.post {
                if (image.tag == path && bitmap != null) {
                    image.setImageBitmap(bitmap)
                    fallback.visibility = View.GONE
                }
            }
        }
    }

    fun close() {
        workers.shutdown()
    }

    private fun loadFromDisk(path: String): Bitmap? {
        val cachedFile = cacheFile(path)
        if (!cachedFile.isFile) return null
        val bitmap = BitmapFactory.decodeFile(cachedFile.absolutePath)
        if (bitmap == null) cachedFile.delete()
        return bitmap
    }

    private fun download(path: String): Bitmap? {
        val connection = try {
            (URL("https://image.tmdb.org/t/p/w500/$path").openConnection() as HttpURLConnection).apply {
                connectTimeout = NETWORK_TIMEOUT_MS
                readTimeout = NETWORK_TIMEOUT_MS
                instanceFollowRedirects = true
                requestMethod = "GET"
                setRequestProperty("Accept", "image/jpeg,image/*;q=0.8")
            }
        } catch (_: Exception) {
            return null
        }

        return try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            val bytes = connection.inputStream.use { readImageBytes(it) } ?: return null
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            writeCache(path, bytes)
            bitmap
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun readImageBytes(input: java.io.InputStream): ByteArray? {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > MAX_IMAGE_BYTES) return null
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun writeCache(path: String, bytes: ByteArray) {
        try {
            val cachedFile = cacheFile(path)
            val temporaryFile = File(cacheDirectory, "${cachedFile.name}.${Thread.currentThread().id}.tmp")
            temporaryFile.writeBytes(bytes)
            if (!temporaryFile.renameTo(cachedFile)) {
                temporaryFile.copyTo(cachedFile, overwrite = true)
                temporaryFile.delete()
            }
        } catch (_: Exception) {
            // The poster can still be displayed if the device refuses a cache write.
        }
    }

    private fun cacheFile(path: String): File {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(path.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(Locale.ROOT, byte.toInt() and 0xff) }
        return File(cacheDirectory, "$hash.jpg")
    }

    companion object {
        private const val NETWORK_TIMEOUT_MS = 7_000
        private const val MAX_IMAGE_BYTES = 4 * 1024 * 1024

        private fun memoryCacheSizeKb(): Int =
            (Runtime.getRuntime().maxMemory() / 1024 / 8).toInt().coerceIn(2 * 1024, 12 * 1024)
    }
}
