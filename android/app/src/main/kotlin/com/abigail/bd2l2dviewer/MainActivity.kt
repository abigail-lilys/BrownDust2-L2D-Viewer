package com.abigail.bd2l2dviewer

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.widget.TextView
import android.view.Gravity
import android.graphics.drawable.GradientDrawable
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class MainActivity : ComponentActivity() {
    private val rawAssetCache by lazy {
        RawAssetCache(File(cacheDir, "raw-assets-v2")) { kind, path, size ->
            runOnUiThread {
                when (kind) {
                    "HIT" -> cacheHits++
                    "SAVED" -> cacheSaved++
                    "FAIL" -> cacheFails++
                }

                val ext = path.substringBefore('?')
                    .substringAfterLast('.', "").lowercase()
                when (ext) {
                    "skel" -> cacheSkel++
                    "atlas" -> cacheAtlas++
                    "png", "jpg", "jpeg", "webp" -> cacheImages++
                    else -> cacheOther++
                }

                val name = path.substringBefore('?').substringAfterLast('/')
                cacheRecentEvents.add(0, "$kind · $name · ${size}B")
                while (cacheRecentEvents.size > 8) {
                    cacheRecentEvents.removeAt(cacheRecentEvents.lastIndex)
                }

                if (::cacheStatus.isInitialized) {
                    cacheStatus.text =
                        "CACHE  HIT $cacheHits  SAVED $cacheSaved  FAIL $cacheFails\n" +
                        "SKEL $cacheSkel  ATLAS $cacheAtlas  IMG $cacheImages  OTHER $cacheOther\n" +
                        cacheRecentEvents.joinToString("\n")
                }
            }
        }
    }

    private lateinit var webView: WebView
    private lateinit var pageProgress: ProgressBar
    private lateinit var fileBridge: AndroidFileBridge
    private var pendingFileCallback: ValueCallback<Array<Uri>>? = null

    private lateinit var cacheStatus: TextView
    private lateinit var cacheToggle: TextView
    private var cacheHits = 0
    private var cacheSaved = 0
    private var cacheFails = 0
    private var cacheSkel = 0
    private var cacheAtlas = 0
    private var cacheImages = 0
    private var cacheOther = 0
    private val cacheRecentEvents = mutableListOf<String>()


    private val assetLoader by lazy {
        WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
    }

    private val filePicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val callback = pendingFileCallback
        pendingFileCallback = null
        if (callback != null) {
            val selected = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            callback.onReceiveValue(selected)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(17, 17, 22)
        window.navigationBarColor = Color.rgb(17, 17, 22)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.rgb(17, 17, 22))
        }
        webView = WebView(this).apply {
            setBackgroundColor(Color.rgb(17, 17, 22))
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        pageProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.VISIBLE
            isIndeterminate = false
        }
        root.addView(webView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        root.addView(pageProgress, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            dp(3)
        ))

        cacheStatus = TextView(this).apply {
            text = "CACHE  HIT 0  SAVED 0  FAIL 0\n" +
                "SKEL 0  ATLAS 0  IMG 0  OTHER 0\n等待资源请求"
            textSize = 11f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(11), dp(8), dp(11), dp(8))
            maxLines = 10
            background = GradientDrawable().apply {
                setColor(Color.argb(220, 28, 30, 42))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.argb(100, 255, 255, 255))
            }
            elevation = dp(6).toFloat()
        }

        root.addView(
            cacheStatus,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(48)
                marginEnd = dp(12)
            }
        )

        cacheToggle = TextView(this).apply {
            text = "×"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = GradientDrawable().apply {
                setColor(Color.argb(225, 28, 30, 42))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.argb(100, 255, 255, 255))
            }
            elevation = dp(6).toFloat()

            setOnClickListener {
                if (cacheStatus.visibility == android.view.View.VISIBLE) {
                    cacheStatus.visibility = android.view.View.GONE
                    text = "CACHE"
                    textSize = 11f
                } else {
                    cacheStatus.visibility = android.view.View.VISIBLE
                    text = "×"
                    textSize = 16f
                }
            }
        }

        root.addView(
            cacheToggle,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(12)
                marginEnd = dp(12)
            }
        )

        setContentView(root)

        fileBridge = AndroidFileBridge(this)
        webView.addJavascriptInterface(fileBridge, "AndroidFiles")

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            allowFileAccess = false
            allowContentAccess = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
        }
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest
            ): WebResourceResponse? {
                return rawAssetCache.intercept(request)
                    ?: assetLoader.shouldInterceptRequest(request.url)
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest): Boolean {
                val uri = request.url
                if (isTrustedAppUrl(uri.toString())) return false
                if (uri.scheme == "https") {
                    return try {
                        startActivity(Intent(Intent.ACTION_VIEW, uri))
                        true
                    } catch (error: Exception) {
                        Log.w(TAG, "Could not open external link", error)
                        true
                    }
                }
                // Block HTTP and all other non-app URL schemes.
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pageProgress.visibility = View.GONE
                if (isTrustedAppUrl(url)) {
                    webView.evaluateJavascript(ANDROID_WEB_BRIDGE_SCRIPT, null)
                } else {
                    Log.w(TAG, "Skipped Android bridge injection for untrusted URL: $url")
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                pageProgress.progress = newProgress
                pageProgress.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
            }

            override fun onShowFileChooser(
                view: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: WebChromeClient.FileChooserParams
            ): Boolean {
                pendingFileCallback?.onReceiveValue(null)
                pendingFileCallback = filePathCallback
                return try {
                    val intent = fileChooserParams.createIntent().apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        if (fileChooserParams.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        }
                    }
                    filePicker.launch(intent)
                    true
                } catch (error: Exception) {
                    Log.e(TAG, "Unable to launch file picker", error)
                    pendingFileCallback?.onReceiveValue(null)
                    pendingFileCallback = null
                    false
                }
            }

            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                Log.d(TAG, "WebView ${message.messageLevel()}: ${message.message()} (${message.sourceId()}:${message.lineNumber()})")
                return true
            }
        }

        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            handleHttpDownload(url, userAgent, contentDisposition, mimeType)
        }

        webView.loadUrl(APP_START_URL)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (::webView.isInitialized && webView.canGoBack()) {
                    webView.goBack()
                } else {
                    finish()
                }
            }
        })
    }

    private fun isTrustedAppUrl(rawUrl: String?): Boolean {
        val uri = rawUrl?.let { runCatching { Uri.parse(it) }.getOrNull() } ?: return false
        return uri.scheme == "https" &&
            uri.host == APP_ASSET_HOST &&
            (uri.path == "/assets/www/index.html" ||
                uri.path?.startsWith("/assets/www/") == true)
    }

    private fun handleHttpDownload(url: String, userAgent: String?, contentDisposition: String?, mimeType: String?) {
        try {
            val uri = Uri.parse(url)
            if (uri.scheme != "https" && uri.scheme != "http") return
            val filename = URLUtil.guessFileName(url, contentDisposition, mimeType)
            val request = DownloadManager.Request(uri).apply {
                setTitle(filename)
                setMimeType(mimeType ?: "application/octet-stream")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setAllowedOverMetered(true)
                }
                setAllowedOverRoaming(false)
                userAgent?.let { addRequestHeader("User-Agent", it) }
            }
            (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
            Toast.makeText(this, "Download started", Toast.LENGTH_SHORT).show()
        } catch (error: Exception) {
            Log.e(TAG, "Download request failed", error)
            Toast.makeText(this, "Download failed", Toast.LENGTH_LONG).show()
        }
    }

    private fun setViewerFullscreen(enabled: Boolean) {
        runOnUiThread {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            if (enabled) {
                controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        pendingFileCallback?.onReceiveValue(null)
        pendingFileCallback = null
        if (::fileBridge.isInitialized) {
            fileBridge.closeAll()
        }
        if (::webView.isInitialized) {
            webView.removeJavascriptInterface("AndroidFiles")
            webView.stopLoading()
            webView.loadUrl("about:blank")
            webView.destroy()
        }
        super.onDestroy()
    }

    private class AndroidFileBridge(private val activity: MainActivity) {
        private data class PendingFile(
            val stream: OutputStream,
            val uri: Uri? = null,
            val file: File? = null
        )

        private val pending = ConcurrentHashMap<String, PendingFile>()

        @JavascriptInterface
        fun beginDownload(requestedName: String, requestedMime: String): String {
            var createdUri: Uri? = null
            return try {
                val name = safeFileName(requestedName)
                val mime = requestedMime.takeIf { it.isNotBlank() } ?: "application/octet-stream"
                val id = UUID.randomUUID().toString()
                val target = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                        put(MediaStore.MediaColumns.MIME_TYPE, mime)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/BrownDust2-L2D-Viewer")
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val uri = activity.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: throw IllegalStateException("Could not create a Downloads entry")
                    createdUri = uri
                    val stream = activity.contentResolver.openOutputStream(uri, "w")
                        ?: throw IllegalStateException("Could not open the output file")
                    PendingFile(stream = stream, uri = uri)
                } else {
                    val directory = File(
                        activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: activity.filesDir,
                        "BrownDust2-L2D-Viewer"
                    )
                    if (!directory.exists() && !directory.mkdirs()) {
                        throw IllegalStateException("Could not create the app Downloads folder")
                    }
                    val file = uniqueFile(directory, name)
                    PendingFile(stream = FileOutputStream(file), file = file)
                }
                pending[id] = target
                id
            } catch (error: Exception) {
                createdUri?.let { uri ->
                    runCatching { activity.contentResolver.delete(uri, null, null) }
                }
                Log.e(TAG, "Could not start exported file", error)
                activity.notifyUser("Could not save the exported file")
                ""
            }
        }

        @JavascriptInterface
        fun appendDownload(id: String, base64Chunk: String): Boolean {
            val target = pending[id] ?: return false
            return try {
                val bytes = Base64.decode(base64Chunk, Base64.DEFAULT)
                synchronized(target) { target.stream.write(bytes) }
                true
            } catch (error: Exception) {
                Log.e(TAG, "Could not write exported file", error)
                false
            }
        }

        @JavascriptInterface
        fun finishDownload(id: String): Boolean {
            val target = pending.remove(id) ?: return false
            return try {
                synchronized(target) {
                    target.stream.flush()
                    target.stream.close()
                }
                target.uri?.let { uri ->
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }
                    val updatedRows = activity.contentResolver.update(uri, values, null, null)
                    if (updatedRows <= 0) {
                        throw IllegalStateException("MediaStore did not finalize the exported file")
                    }
                }
                activity.notifyUser(
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        "Saved to Downloads/BrownDust2-L2D-Viewer"
                    } else {
                        "Saved to the app-specific Downloads folder"
                    }
                )
                true
            } catch (error: Exception) {
                Log.e(TAG, "Could not finish exported file", error)
                target.uri?.let { uri ->
                    runCatching { activity.contentResolver.delete(uri, null, null) }
                }
                target.file?.let { file -> runCatching { file.delete() } }
                activity.notifyUser("Could not finish saving the file")
                false
            }
        }

        @JavascriptInterface
        fun failDownload(id: String) {
            val target = pending.remove(id) ?: return
            runCatching { synchronized(target) { target.stream.close() } }
            target.uri?.let { activity.contentResolver.delete(it, null, null) }
            target.file?.delete()
        }

        @JavascriptInterface
        fun closeAll() {
            for ((id, target) in pending.entries.toList()) {
                if (pending.remove(id, target)) {
                    runCatching {
                        synchronized(target) { target.stream.close() }
                    }
                    target.uri?.let { uri ->
                        runCatching { activity.contentResolver.delete(uri, null, null) }
                    }
                    target.file?.delete()
                }
            }
        }

        fun notifyError(message: String) {
            val readable = message.take(150).ifBlank { "Export failed" }
            activity.notifyUser(readable)
        }

        @JavascriptInterface
        fun setFullscreen(enabled: Boolean) {
            activity.setViewerFullscreen(enabled)
        }

        private fun safeFileName(value: String): String {
            val cleaned = value
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .map { character ->
                    if (character.code < 32 || character in charArrayOf('/', '\\', ':', '*', '?', '\"', '<', '>', '|')) '_' else character
                }
                .joinToString("")
                .trim()
                .take(120)
            return cleaned.ifBlank { "BrownDust2-export.bin" }
        }

        private fun uniqueFile(directory: File, requestedName: String): File {
            val extension = requestedName.substringAfterLast('.', "").takeIf { it.isNotBlank() }
            val stem = if (extension == null) requestedName else requestedName.removeSuffix(".$extension")
            var candidate = File(directory, requestedName)
            var index = 1
            while (candidate.exists()) {
                val suffix = if (extension == null) "_$index" else "_$index.$extension"
                candidate = File(directory, stem + suffix)
                index++
            }
            return candidate
        }
    }

    private fun notifyUser(message: String) {
        runOnUiThread {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        private const val TAG = "BD2L2DViewer"
        private const val APP_ASSET_HOST = "appassets.androidplatform.net"
        private const val APP_START_URL = "https://appassets.androidplatform.net/assets/www/index.html"

        private const val ANDROID_WEB_BRIDGE_SCRIPT = """
            (function () {
              if (window.__bd2AndroidBridgeInstalled || !window.AndroidFiles) return;
              window.__bd2AndroidBridgeInstalled = true;

              const originalAnchorClick = HTMLAnchorElement.prototype.click;
              HTMLAnchorElement.prototype.click = function () {
                const href = this.href || '';
                const filename = this.getAttribute('download') || '';
                if (!filename || !href.startsWith('blob:')) {
                  return originalAnchorClick.apply(this, arguments);
                }

                (async function () {
                  let id = '';
                  try {
                    const blob = await fetch(href).then(function (response) {
                      if (!response.ok) throw new Error('Could not read the generated file');
                      return response.blob();
                    });
                    id = AndroidFiles.beginDownload(filename, blob.type || 'application/octet-stream');
                    if (!id) throw new Error('Android could not create the output file');

                    const chunkSize = 96 * 1024;
                    for (let offset = 0; offset < blob.size; offset += chunkSize) {
                      const bytes = new Uint8Array(await blob.slice(offset, offset + chunkSize).arrayBuffer());
                      let binary = '';
                      for (let i = 0; i < bytes.length; i += 0x8000) {
                        binary += String.fromCharCode.apply(null, bytes.subarray(i, i + 0x8000));
                      }
                      if (!AndroidFiles.appendDownload(id, btoa(binary))) {
                        throw new Error('Writing the output file failed');
                      }
                    }
                    if (!AndroidFiles.finishDownload(id)) throw new Error('Finishing the output file failed');
                    id = '';
                  } catch (error) {
                    if (id) AndroidFiles.failDownload(id);
                    AndroidFiles.notifyError(String(error && error.message || error));
                  }
                })();
              };

              const syncFullscreen = function () {
                try {
                  const mobileStage = document.querySelector('.stage-panel.mobile-fullscreen');
                  AndroidFiles.setFullscreen(Boolean(mobileStage || document.fullscreenElement));
                } catch (_) {}
              };
              new MutationObserver(syncFullscreen).observe(document.documentElement, {
                subtree: true,
                attributes: true,
                attributeFilter: ['class']
              });
              document.addEventListener('fullscreenchange', syncFullscreen);
              syncFullscreen();
            })();
        """
    }
}
