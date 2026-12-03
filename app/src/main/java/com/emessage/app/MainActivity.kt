package com.emessage.app

import android.Manifest
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Message
import android.view.View
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.SslErrorHandler
import android.net.http.SslError
import android.widget.Button
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var progress: android.widget.ProgressBar
    private lateinit var errorView: View
    private lateinit var errorText: android.widget.TextView

    private val prefs by lazy { getSharedPreferences("emessage", MODE_PRIVATE) }
    private var serverMode: String = MODE_PRIMARY
    private var serverUrl: String = PRIMARY_URL
    private var loadFailed = false

    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPermission: PermissionRequest? = null
    private var pendingWebResources: Array<String> = emptyArray()
    private var pendingDownload: PendingDownload? = null

    private data class PendingDownload(
        val url: String,
        val userAgent: String?,
        val contentDisposition: String?,
        val mimeType: String?
    )

    private val fileLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            fileCallback?.onReceiveValue(uris)
            fileCallback = null
        }

    private val mediaPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val request = pendingPermission
            val resources = pendingWebResources
            pendingPermission = null
            pendingWebResources = emptyArray()
            if (request != null) {
                val allGranted = result.values.all { it }
                if (allGranted && isTrustedOrigin(request.origin)) {
                    request.grant(resources)
                } else {
                    request.deny()
                }
            }
        }

    private val storagePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val download = pendingDownload
            pendingDownload = null
            if (granted && download != null) {
                enqueueDownload(download)
            } else if (!granted) {
                Toast.makeText(this, "Нет разрешения на сохранение файла", Toast.LENGTH_SHORT).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webView)
        progress = findViewById(R.id.progress)
        errorView = findViewById(R.id.errorView)
        errorText = findViewById(R.id.errorText)

        findViewById<Button>(R.id.retryBtn).setOnClickListener { loadServer() }
        findViewById<Button>(R.id.changeServerBtn).setOnClickListener { showServerDialog() }
        findViewById<Button>(R.id.serverMenuBtn).setOnClickListener { showServerDialog() }

        val hadSavedServer = prefs.contains(KEY_SERVER_MODE) || prefs.contains("server_url")
        loadSavedServerMode()
        setupWebView()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        if (intent?.action == ACTION_CHANGE_SERVER || !hadSavedServer) {
            showServerDialog(allowCancel = hadSavedServer)
        } else {
            loadServer()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == ACTION_CHANGE_SERVER) showServerDialog()
    }

    override fun onDestroy() {
        fileCallback?.onReceiveValue(null)
        fileCallback = null
        pendingPermission?.deny()
        pendingPermission = null
        webView.destroy()
        super.onDestroy()
    }

    // ---------- WebView ----------

    private fun setupWebView() {
        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            allowFileAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = userAgentString + " EMessageAndroid/1.0"
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                if (isServerUri(uri)) return false
                openExternal(uri)
                return true
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                loadFailed = false
                progress.visibility = View.VISIBLE
            }

            override fun onPageFinished(view: WebView, url: String?) {
                progress.visibility = View.GONE
                if (!loadFailed) errorView.visibility = View.GONE
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                if (request.isForMainFrame) {
                    loadFailed = true
                    showError("Не удалось загрузить приложение. Проверьте подключение к выбранному серверу.")
                }
            }

            override fun onReceivedSslError(
                view: WebView,
                handler: SslErrorHandler,
                error: SslError
            ) {
                val isMainFrame = error.url == view.url
                handler.cancel()
                if (isMainFrame) {
                    loadFailed = true
                    progress.visibility = View.GONE
                    showError("Не удалось проверить защищённое соединение. Подключение отменено.")
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                progress.progress = newProgress
            }

            // <input type="file"> — вложения в чате, посты, истории, аватар
            override fun onShowFileChooser(
                webView: WebView,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                if (filePathCallback == null || fileChooserParams == null) return false
                fileCallback?.onReceiveValue(null)
                fileCallback = filePathCallback
                return try {
                    fileLauncher.launch(fileChooserParams.createIntent())
                    true
                } catch (e: Exception) {
                    fileCallback = null
                    Toast.makeText(this@MainActivity, "Не удалось открыть выбор файла", Toast.LENGTH_SHORT).show()
                    false
                }
            }

            // Микрофон и камера доступны только доверенному origin выбранного сервера.
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val requested = request.resources.toSet()
                    val allowed = setOf(
                        PermissionRequest.RESOURCE_AUDIO_CAPTURE,
                        PermissionRequest.RESOURCE_VIDEO_CAPTURE
                    )
                    if (!isTrustedOrigin(request.origin) || requested.isEmpty() || !allowed.containsAll(requested)) {
                        request.deny()
                        return@runOnUiThread
                    }

                    val androidPermissions = mutableListOf<String>()
                    if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in requested) {
                        androidPermissions += Manifest.permission.RECORD_AUDIO
                    }
                    if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in requested) {
                        androidPermissions += Manifest.permission.CAMERA
                    }

                    val missing = androidPermissions.filter {
                        ContextCompat.checkSelfPermission(this@MainActivity, it) != PackageManager.PERMISSION_GRANTED
                    }
                    if (missing.isEmpty()) {
                        request.grant(requested.toTypedArray())
                    } else {
                        pendingPermission?.deny()
                        pendingPermission = request
                        pendingWebResources = requested.toTypedArray()
                        mediaPermissionLauncher.launch(missing.toTypedArray())
                    }
                }
            }

            // window.open(url, "_blank") — открываем во внешнем приложении/браузере
            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message
            ): Boolean {
                val temp = WebView(view.context)
                temp.webViewClient = object : WebViewClient() {
                    private var handled = false
                    private fun handle(uri: Uri?) {
                        if (handled || uri == null || uri.toString() == "about:blank") return
                        handled = true
                        openExternal(uri)
                        temp.post { temp.destroy() }
                    }
                    override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                        handle(r.url)
                        return true
                    }
                    override fun onPageStarted(v: WebView, url: String?, favicon: Bitmap?) {
                        handle(url?.let { Uri.parse(it) })
                    }
                }
                val transport = resultMsg.obj as WebView.WebViewTransport
                transport.webView = temp
                resultMsg.sendToTarget()
                return true
            }
        }

        // Скачивание документов из чата с передачей cookie авторизованной WebView-сессии.
        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            val download = PendingDownload(url, userAgent, contentDisposition, mimeType)
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
            ) {
                pendingDownload = download
                storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            } else {
                enqueueDownload(download)
            }
        }
    }

    // ---------- сервер ----------

    private fun loadSavedServerMode() {
        val savedMode = prefs.getString(KEY_SERVER_MODE, null)
        if (savedMode == MODE_PRIMARY || savedMode == MODE_LOCAL) {
            serverMode = savedMode
        } else {
            // Миграция старой настройки: сохраняем только один из двух разрешённых вариантов.
            val oldUrl = prefs.getString("server_url", null)?.trimEnd('/')
            serverMode = when (oldUrl) {
                PRIMARY_URL, LOCAL_URL -> if (oldUrl == LOCAL_URL) MODE_LOCAL else MODE_PRIMARY
                else -> MODE_PRIMARY
            }
            prefs.edit().putString(KEY_SERVER_MODE, serverMode).remove("server_url").apply()
        }
        applyServerMode()
    }

    private fun applyServerMode() {
        serverUrl = if (serverMode == MODE_LOCAL) LOCAL_URL else PRIMARY_URL
    }

    private fun showServerDialog(allowCancel: Boolean = true) {
        val labels = arrayOf("Основной", "Сервер")
        val selected = if (serverMode == MODE_LOCAL) 1 else 0
        var chosenMode = serverMode
        val dialog = AlertDialog.Builder(this)
            .setTitle("Выбор сервера")
            .setSingleChoiceItems(labels, selected) { _, which ->
                chosenMode = if (which == 1) MODE_LOCAL else MODE_PRIMARY
            }
            .setPositiveButton("Подключиться") { d, _ ->
                serverMode = chosenMode
                applyServerMode()
                prefs.edit().putString(KEY_SERVER_MODE, serverMode).remove("server_url").apply()
                webView.clearHistory()
                loadServer()
                d.dismiss()
            }
            .setCancelable(allowCancel)
            .apply {
                if (allowCancel) setNegativeButton("Отмена", null)
            }
            .create()
        dialog.show()
    }

    private fun loadServer() {
        applyServerMode()
        loadFailed = false
        errorView.visibility = View.GONE
        webView.loadUrl(serverUrl)
    }

    private fun isServerUri(uri: Uri): Boolean = isSameOrigin(uri, Uri.parse(serverUrl))

    private fun isTrustedOrigin(origin: Uri): Boolean {
        return isSameOrigin(origin, Uri.parse(serverUrl))
    }

    private fun isSameOrigin(first: Uri, second: Uri): Boolean {
        val firstScheme = first.scheme?.lowercase() ?: return false
        val secondScheme = second.scheme?.lowercase() ?: return false
        if (firstScheme != secondScheme || firstScheme !in setOf("http", "https")) return false
        if (!first.host.equals(second.host, ignoreCase = true)) return false
        return effectivePort(first) == effectivePort(second)
    }

    private fun effectivePort(uri: Uri): Int {
        if (uri.port != -1) return uri.port
        return if (uri.scheme.equals("https", true)) 443 else 80
    }

    private fun enqueueDownload(download: PendingDownload) {
        try {
            val uri = Uri.parse(download.url)
            val name = URLUtil.guessFileName(download.url, download.contentDisposition, download.mimeType)
            val request = DownloadManager.Request(uri)
                .setMimeType(download.mimeType)
                .setTitle(name)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            download.userAgent?.let { request.addRequestHeader("User-Agent", it) }

            // Не передаём cookies сторонним доменам.
            if (isServerUri(uri)) {
                CookieManager.getInstance().getCookie(download.url)?.let {
                    request.addRequestHeader("Cookie", it)
                }
            }

            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
            Toast.makeText(this, "Загрузка: $name", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Не удалось скачать файл", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openExternal(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "Нет приложения для открытия ссылки", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showError(message: String) {
        // Технические адреса намеренно не выводятся в интерфейс.
        errorText.text = message
        errorView.visibility = View.VISIBLE
    }

    companion object {
        const val ACTION_CHANGE_SERVER = "com.emessage.app.CHANGE_SERVER"
        private const val MODE_PRIMARY = "primary"
        private const val MODE_LOCAL = "local"
        private const val KEY_SERVER_MODE = "server_mode"
        private const val PRIMARY_URL = "http://192.168.1.114:4000"
        private const val LOCAL_URL = "http://localhost:4000"
    }
}
