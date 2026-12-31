package com.abigail.bd2l2dviewer

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class RawAssetCache(
    private val root: File,
    private val onEvent: (kind: String, path: String) -> Unit = { _, _ -> }
) {
    private fun emit(kind: String, path: String) {
        runCatching { onEvent(kind, path) }
    }
    companion object {
        private const val PREFIX =
            "https://raw.githubusercontent.com/mirasaveher/BrownDust2-L2D-Viewer/88e617473f41d9134fbb449f6ae538d6d297038e/public_final/"

        private const val MAX_CACHE = 1024L * 1024 * 1024
        private const val MAX_FILE = 256L * 1024 * 1024
    }

    // One lock per URL: prevents concurrent requests corrupting the same cache file.
    private val locks = ConcurrentHashMap<String, Any>()

    fun intercept(request: WebResourceRequest): WebResourceResponse? {
        if (request.method != "GET") return null
        if (request.requestHeaders.keys.any { it.equals("Range", true) }) return null

        val url = request.url.toString()
        if (!url.startsWith(PREFIX)) return null

        val path = url.removePrefix(PREFIX)
        if (path.isBlank() || path.startsWith("/") ||
            path.split('/').any { it == ".." || it == "." }) return null

        val ext = path.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext !in setOf("skel", "atlas", "png", "json", "jpg", "jpeg", "webp")) {
            return null
        }

        val key = MessageDigest.getInstance("SHA-256")
            .digest(url.toByteArray())
            .joinToString("") { "%02x".format(it) }

        val lock = locks.computeIfAbsent(key) { Any() }

        return synchronized(lock) {
            val file = File(root, "$key.bin")

            if (file.isFile && file.length() > 0) {
                file.setLastModified(System.currentTimeMillis())
                android.util.Log.d("RawAssetCache", "HIT $ext $path")
                emit("HIT", path)
                return@synchronized response(file, ext)
            }

            val temp = File(root, "$key.part")
            var connection: HttpURLConnection? = null

            try {
                root.mkdirs()

                connection = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 45000
                    instanceFollowRedirects = true
                    requestMethod = "GET"
                    setRequestProperty("Accept-Encoding", "identity")
                }

                val code = connection.responseCode
                if (code != 200) {
                    android.util.Log.w("RawAssetCache", "HTTP $code $path")
                    emit("FAIL", path)
                    return@synchronized null
                }

                val expectedSize = connection.contentLengthLong
                if (expectedSize > MAX_FILE) {
                    emit("FAIL", path)
                    return@synchronized null
                }

                connection.inputStream.use { input ->
                    temp.outputStream().buffered().use { output ->
                        input.copyTo(output)
                    }
                }

                val actualSize = temp.length()
                if (!temp.isFile || actualSize <= 0 ||
                    actualSize > MAX_FILE ||
                    (expectedSize >= 0 && actualSize != expectedSize)) {
                    temp.delete()
                    android.util.Log.w("RawAssetCache", "Invalid download $path")
                    emit("FAIL", path)
                    return@synchronized null
                }

                // Atomic rename: never expose a partially downloaded file.
                if (!temp.renameTo(file)) {
                    temp.delete()
                    android.util.Log.w("RawAssetCache", "Cache rename failed $path")
                    emit("FAIL", path)
                    return@synchronized null
                }

                android.util.Log.d("RawAssetCache", "MISS+SAVED $ext $path ($actualSize bytes)")
                emit("SAVED", path)
                prune(file)
                response(file, ext)
            } catch (error: Exception) {
                temp.delete()
                android.util.Log.w("RawAssetCache", "Download failed $path", error)
                emit("FAIL", path)

                if (file.isFile && file.length() > 0) {
                    response(file, ext)
                } else {
                    null
                }
            } finally {
                connection?.disconnect()
            }
        }
    }

    private fun response(file: File, ext: String): WebResourceResponse {
        val mime = when (ext) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "json" -> "application/json"
            "atlas" -> "text/plain"
            else -> "application/octet-stream"
        }

        val encoding = if (ext == "atlas" || ext == "json") "UTF-8" else null

        return WebResourceResponse(
            mime,
            encoding,
            200,
            "OK",
            mapOf("Cache-Control" to "public, max-age=31536000, immutable"),
            FileInputStream(file)
        )
    }

    private fun prune(keep: File) {
        val files = root.listFiles()?.filter {
            it.isFile && it.extension == "bin" && it != keep
        } ?: return

        var total = files.sumOf { it.length() } + keep.length()
        if (total <= MAX_CACHE) return

        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= MAX_CACHE) break
            total -= file.length()
            file.delete()
        }
    }
}
