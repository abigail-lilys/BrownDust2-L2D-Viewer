package com.abigail.bd2l2dviewer

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

class RawAssetCache(private val root: File) {
    companion object {
        private const val PREFIX =
            "https://raw.githubusercontent.com/mirasaveher/BrownDust2-L2D-Viewer/88e617473f41d9134fbb449f6ae538d6d297038e/public_final/"
        private const val MAX_CACHE = 1024L * 1024 * 1024
        private const val MAX_FILE = 256L * 1024 * 1024
    }

    fun intercept(request: WebResourceRequest): WebResourceResponse? {
        if (request.method != "GET") return null
        if (request.requestHeaders.keys.any { it.equals("Range", true) }) return null

        val url = request.url.toString()
        if (!url.startsWith(PREFIX)) return null

        val path = url.removePrefix(PREFIX)
        if (path.isBlank() || path.contains("..") || path.startsWith("/")) return null

        val ext = path.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext !in setOf("skel", "atlas", "png", "json", "jpg", "jpeg", "webp")) {
            return null
        }

        val key = MessageDigest.getInstance("SHA-256")
            .digest(url.toByteArray())
            .joinToString("") { "%02x".format(it) }

        val file = File(root, "$key.bin")
        if (file.isFile && file.length() > 0) {
            file.setLastModified(System.currentTimeMillis())
            return response(file, ext)
        }

        val temp = File(root, "$key.tmp")
        try {
            root.mkdirs()
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 45000
                instanceFollowRedirects = true
                requestMethod = "GET"
            }

            try {
                if (connection.responseCode != 200) return null
                val size = connection.contentLengthLong
                if (size > MAX_FILE) return null

                connection.inputStream.use { input ->
                    temp.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }

                if (!temp.isFile || temp.length() == 0L) return null
                if (temp.length() > MAX_FILE) return null

                if (!temp.renameTo(file)) {
                    temp.copyTo(file, overwrite = true)
                    temp.delete()
                }
                prune(file)
                return response(file, ext)
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            temp.delete()
            if (file.isFile && file.length() > 0) return response(file, ext)
            return null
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
            mime, encoding, 200, "OK",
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
