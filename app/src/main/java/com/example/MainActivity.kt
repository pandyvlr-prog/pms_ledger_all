package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import com.example.ui.theme.MyApplicationTheme
import com.example.ui.theme.SoftNavGrey
import com.example.ui.theme.WarmCreamHeader
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

class MainActivity : ComponentActivity() {

  private var webViewRef: WebView? = null
  private var filePathCallback: ValueCallback<Array<Uri>>? = null
  private var pendingSaveData: PendingFileSave? = null
  private var pendingOpenReminders: Boolean = false
  private var pageLoadedOnce: Boolean = false
  private var triedCacheFallback: Boolean = false
  private var fellBackToLocalAsset: Boolean = false

  private data class PendingFileSave(
    val fileName: String,
    val mimeType: String,
    val bytes: ByteArray
  )

  private val openFileLauncher =
    registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      val callback = filePathCallback
      filePathCallback = null
      callback?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
    }

  private val pickImageLauncher =
    registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
      val callback = filePathCallback
      filePathCallback = null
      callback?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
    }

  private val notificationPermissionLauncher =
    registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
      ReminderNotificationManager.refreshAllNotifications(applicationContext, forceAlert = granted)
      if (!granted) {
        Toast.makeText(this, getString(R.string.notif_permission_denied), Toast.LENGTH_LONG).show()
      }
      notifyWebNotificationStatus(granted)
    }

  private val createDocumentLauncher =
    registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
      val pending = pendingSaveData
      pendingSaveData = null
      if (uri == null || pending == null) return@registerForActivityResult
      runCatching {
        contentResolver.openOutputStream(uri)?.use { out ->
          out.write(pending.bytes)
          out.flush()
        }
        Toast.makeText(
          this,
          getString(R.string.saved_to_downloads, pending.fileName),
          Toast.LENGTH_SHORT
        ).show()
      }.onFailure {
        Toast.makeText(this, getString(R.string.save_failed), Toast.LENGTH_SHORT).show()
      }
    }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    clearStaleWebViewVariationsSeed()
    ReminderNotificationManager.ensureChannel(applicationContext)
    pendingOpenReminders = intent?.getBooleanExtra(ReminderNotificationManager.EXTRA_OPEN_REMINDERS, false) == true

    ReminderNotificationManager.liveActionListener = { reminderId, action, snoozeMode ->
      runOnUiThread {
        if (pageLoadedOnce && webViewRef != null) {
          ReminderNotificationManager.clearPendingAction(applicationContext, reminderId)
          webViewRef?.evaluateJavascript(
            "window.__applyNativeReminderAction && window.__applyNativeReminderAction(${JSONObject.quote(reminderId)}, ${JSONObject.quote(action)}, ${JSONObject.quote(snoozeMode)});",
            null
          )
        }
      }
    }

    enableEdgeToEdge(
      statusBarStyle = SystemBarStyle.light(
        android.graphics.Color.TRANSPARENT,
        android.graphics.Color.TRANSPARENT
      ),
      navigationBarStyle = SystemBarStyle.light(
        android.graphics.Color.TRANSPARENT,
        android.graphics.Color.TRANSPARENT
      )
    )

    setContent {
      MyApplicationTheme {
        PmsLedgerWebViewScreen(
          onBackPress = { handleSystemBack() },
          createWebView = { ctx -> createConfiguredWebView(ctx) }
        )
      }
    }

    maybePromptNotificationPermissionOnce()
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    if (intent.getBooleanExtra(ReminderNotificationManager.EXTRA_OPEN_REMINDERS, false)) {
      if (pageLoadedOnce && webViewRef != null) {
        focusSmartRemindersInWeb()
      } else {
        pendingOpenReminders = true
      }
    }
  }

  override fun onResume() {
    super.onResume()
    if (pageLoadedOnce && webViewRef != null) {
      flushPendingNativeReminderActions()
      notifyWebNotificationStatus(ReminderNotificationManager.hasNotificationPermission(applicationContext))
    }
  }

  private fun maybePromptNotificationPermissionOnce() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    if (ReminderNotificationManager.hasNotificationPermission(applicationContext)) return
    val prefs = getSharedPreferences("pms_reminder_notifications", Context.MODE_PRIVATE)
    if (!prefs.getBoolean("prompted_once", false)) {
      prefs.edit().putBoolean("prompted_once", true).apply()
      notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
  }

  private fun requestNotificationPermissionFlow() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
      !ReminderNotificationManager.hasNotificationPermission(applicationContext)
    ) {
      notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    } else {
      val granted = ReminderNotificationManager.hasNotificationPermission(applicationContext)
      ReminderNotificationManager.refreshAllNotifications(applicationContext, forceAlert = granted)
      notifyWebNotificationStatus(granted)
    }
  }

  private fun notifyWebNotificationStatus(granted: Boolean) {
    val statusJson = ReminderNotificationManager.getStatusJson(applicationContext)
    runOnUiThread {
      webViewRef?.evaluateJavascript(
        "window.__onNotificationPermissionResult && window.__onNotificationPermissionResult($granted, ${JSONObject.quote(statusJson)});",
        null
      )
    }
  }

  private fun flushPendingNativeReminderActions() {
    val batchJson = ReminderNotificationManager.consumePendingActionsJson(applicationContext)
    if (batchJson != "[]" && batchJson.isNotBlank()) {
      runOnUiThread {
        webViewRef?.evaluateJavascript(
          "window.__applyNativeReminderActionsBatch && window.__applyNativeReminderActionsBatch(${JSONObject.quote(batchJson)});",
          null
        )
      }
    }
  }

  private fun focusSmartRemindersInWeb() {
    runOnUiThread {
      webViewRef?.evaluateJavascript(
        "window.__focusSmartRemindersFromNotification && window.__focusSmartRemindersFromNotification();",
        null
      )
    }
  }

  private fun clearStaleWebViewVariationsSeed() {
    runCatching {
      val webViewDir = File(applicationInfo.dataDir, "app_webview")
      if (webViewDir.isDirectory) {
        listOf("variations_seed", "variations_seed_new", "variations_stamp").forEach { name ->
          val seedFile = File(webViewDir, name)
          if (seedFile.isFile) {
            seedFile.delete()
          }
        }
      }
    }
  }

  private fun handleSystemBack() {
    val webView = webViewRef
    if (webView == null) {
      finish()
      return
    }
    webView.evaluateJavascript(BACK_NAV_JS) { result ->
      val handled = result?.trim('"') == "handled"
      if (!handled) {
        if (webView.canGoBack()) {
          webView.goBack()
        } else {
          finish()
        }
      }
    }
  }

  @SuppressLint("SetJavaScriptEnabled")
  private fun createConfiguredWebView(context: Context): WebView {
    return WebView(context).apply {
      layoutParams = ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT
      )
      setBackgroundColor(android.graphics.Color.parseColor("#FBF8EE"))
      overScrollMode = View.OVER_SCROLL_NEVER
      isVerticalScrollBarEnabled = false
      isHorizontalScrollBarEnabled = false

      settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        allowFileAccess = true
        allowContentAccess = true
        useWideViewPort = true
        loadWithOverviewMode = false
        setSupportZoom(false)
        builtInZoomControls = false
        displayZoomControls = false
        javaScriptCanOpenWindowsAutomatically = true
        setSupportMultipleWindows(false)
        cacheMode = WebSettings.LOAD_NO_CACHE
      }

      addJavascriptInterface(AndroidWebBridge(), "AndroidBridge")

      webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(
          view: WebView?,
          request: WebResourceRequest?
        ): Boolean {
          val uri = request?.url ?: return false
          val url = uri.toString()
          if (url.startsWith(ASSET_BASE_PREFIX) || url.startsWith(LIVE_WEB_BASE_PREFIX)) {
            return false
          }
          val scheme = uri.scheme?.lowercase().orEmpty()
          if (scheme in ALLOWED_EXTERNAL_SCHEMES) {
            val action = if (scheme == "tel") Intent.ACTION_DIAL else Intent.ACTION_VIEW
            runCatching {
              startActivity(Intent(action, uri))
            }
          }
          return true
        }

        override fun onReceivedError(
          view: WebView?,
          request: WebResourceRequest?,
          error: WebResourceError?
        ) {
          super.onReceivedError(view, request, error)
          if (request?.isForMainFrame != true) return
          val failedUrl = request.url?.toString().orEmpty()
          if (failedUrl.startsWith(LIVE_WEB_BASE_PREFIX)) {
            if (!triedCacheFallback) {
              triedCacheFallback = true
              view?.settings?.cacheMode = WebSettings.LOAD_CACHE_ELSE_NETWORK
              view?.loadUrl(LIVE_WEB_URL)
            } else if (!fellBackToLocalAsset) {
              fellBackToLocalAsset = true
              view?.settings?.cacheMode = WebSettings.LOAD_DEFAULT
              view?.loadUrl(INDEX_ASSET_URL)
            }
          }
        }

        override fun onReceivedHttpError(
          view: WebView?,
          request: WebResourceRequest?,
          errorResponse: WebResourceResponse?
        ) {
          super.onReceivedHttpError(view, request, errorResponse)
          if (request?.isForMainFrame != true) return
          val failedUrl = request.url?.toString().orEmpty()
          val statusCode = errorResponse?.statusCode ?: 0
          if (failedUrl.startsWith(LIVE_WEB_BASE_PREFIX) && statusCode >= 400 && !fellBackToLocalAsset) {
            fellBackToLocalAsset = true
            view?.settings?.cacheMode = WebSettings.LOAD_DEFAULT
            view?.loadUrl(INDEX_ASSET_URL)
          }
        }

        override fun onPageFinished(view: WebView?, url: String?) {
          super.onPageFinished(view, url)
          pageLoadedOnce = true
          if (url?.startsWith(LIVE_WEB_BASE_PREFIX) == true) {
            view?.settings?.cacheMode = WebSettings.LOAD_DEFAULT
          }
          view?.evaluateJavascript(NATIVE_BRIDGE_SHIM_JS, null)
          flushPendingNativeReminderActions()
          notifyWebNotificationStatus(ReminderNotificationManager.hasNotificationPermission(applicationContext))
          if (pendingOpenReminders) {
            pendingOpenReminders = false
            focusSmartRemindersInWeb()
          }
        }

        override fun onRenderProcessGone(
          view: WebView?,
          detail: android.webkit.RenderProcessGoneDetail?
        ): Boolean {
          if (view == webViewRef) {
            view?.reload()
            return true
          }
          return super.onRenderProcessGone(view, detail)
        }
      }

      webChromeClient = object : WebChromeClient() {
        override fun onShowFileChooser(
          webView: WebView?,
          callback: ValueCallback<Array<Uri>>?,
          fileChooserParams: FileChooserParams?
        ): Boolean {
          filePathCallback?.onReceiveValue(null)
          filePathCallback = callback
          val acceptsImage = fileChooserParams?.acceptTypes?.any {
            it.contains("image", ignoreCase = true)
          } == true
          return runCatching {
            if (acceptsImage) {
              pickImageLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
              )
            } else {
              openFileLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
            }
            true
          }.getOrElse {
            filePathCallback = null
            false
          }
        }
      }

      setDownloadListener { url, _, _, mimeType, _ ->
        if (url.startsWith("data:")) {
          val fallbackName = when {
            mimeType.contains("png", ignoreCase = true) -> "pms-ledger-bill.png"
            mimeType.contains("csv", ignoreCase = true) -> "pms-ledger-export.csv"
            else -> "pms-ledger-backup.json"
          }
          saveDataUrlFile(fallbackName, url)
        }
      }

      webViewRef = this
      post { loadUrl(LIVE_WEB_URL) }
    }
  }

  private inner class AndroidWebBridge {
    @JavascriptInterface
    fun print() {
      runOnUiThread {
        val webView = webViewRef ?: return@runOnUiThread
        val printManager = getSystemService(Context.PRINT_SERVICE) as? PrintManager ?: return@runOnUiThread
        val jobName = getString(R.string.print_job_name)
        val adapter = webView.createPrintDocumentAdapter(jobName)
        printManager.print(jobName, adapter, PrintAttributes.Builder().build())
      }
    }

    @JavascriptInterface
    fun saveDataUrl(fileName: String, dataUrl: String) {
      runOnUiThread {
        saveDataUrlFile(fileName, dataUrl)
      }
    }

    @JavascriptInterface
    fun shareImage(fileName: String, dataUrl: String) {
      runOnUiThread {
        shareDataUrlImage(fileName, dataUrl)
      }
    }

    @JavascriptInterface
    fun shareMultipleImages(itemsJson: String) {
      runOnUiThread {
        shareMultipleDataUrlImages(itemsJson)
      }
    }

    @JavascriptInterface
    fun readBundledAssetDataUrl(fileName: String): String {
      if (fileName !in ALLOWED_STARTER_ASSETS) return ""
      return runCatching {
        val bytes = assets.open(fileName).use { it.readBytes() }
        val mime = if (fileName.endsWith(".png", ignoreCase = true)) "image/png" else "image/jpeg"
        "data:$mime;base64,${Base64.encodeToString(bytes, Base64.NO_WRAP)}"
      }.getOrDefault("")
    }

    @JavascriptInterface
    fun openExternalUrl(url: String) {
      runOnUiThread {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return@runOnUiThread
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme in ALLOWED_EXTERNAL_SCHEMES) {
          val action = if (scheme == "tel") Intent.ACTION_DIAL else Intent.ACTION_VIEW
          runCatching {
            startActivity(Intent(action, uri))
          }
        }
      }
    }

    @JavascriptInterface
    fun copyText(text: String) {
      runOnUiThread {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@runOnUiThread
        cm.setPrimaryClip(ClipData.newPlainText("PMS Gift Mart Link", text))
      }
    }

    @JavascriptInterface
    fun syncReminderNotifications(payloadJson: String, forceAlert: Boolean) {
      ReminderNotificationManager.syncFromWeb(applicationContext, payloadJson, forceAlert)
    }

    @JavascriptInterface
    fun getNotificationStatus(): String {
      return ReminderNotificationManager.getStatusJson(applicationContext)
    }

    @JavascriptInterface
    fun requestNotificationPermission() {
      runOnUiThread {
        requestNotificationPermissionFlow()
      }
    }

    @JavascriptInterface
    fun openNotificationSettings() {
      runOnUiThread {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
          }
        } else {
          Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", packageName, null)
          }
        }
        runCatching { startActivity(intent) }
      }
    }

    @JavascriptInterface
    fun ledgerSyncRequest(
      requestId: String,
      method: String,
      pathAndQuery: String,
      syncKey: String,
      bodyJson: String
    ) {
      val safeMethod = method.uppercase()
      if (safeMethod != "GET" && safeMethod != "POST") {
        deliverLedgerSyncResult(requestId, false, 0, "", "Unsupported HTTP method")
        return
      }
      if (pathAndQuery !in setOf("", "?action=status", "?action=ping")) {
        deliverLedgerSyncResult(requestId, false, 0, "", "Invalid endpoint query")
        return
      }
      Thread {
        var conn: HttpURLConnection? = null
        try {
          val url = URL(LEDGER_SYNC_ENDPOINT + pathAndQuery)
          conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = safeMethod
            connectTimeout = 12000
            readTimeout = 15000
            setRequestProperty("Accept", "application/json")
            setRequestProperty("X-Ledger-Api-Key", syncKey)
            if (safeMethod == "POST") {
              doOutput = true
              setRequestProperty("Content-Type", "application/json; charset=utf-8")
              outputStream.use { out ->
                out.write(bodyJson.toByteArray(Charsets.UTF_8))
                out.flush()
              }
            }
          }
          val status = conn.responseCode
          val stream = if (status in 200..299) conn.inputStream else conn.errorStream
          val responseBody = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
          deliverLedgerSyncResult(requestId, status in 200..299, status, responseBody, "")
        } catch (e: Exception) {
          deliverLedgerSyncResult(requestId, false, 0, "", e.message ?: "Network error")
        } finally {
          conn?.disconnect()
        }
      }.start()
    }

    @JavascriptInterface
    fun getAppVersionInfo(): String {
      return JSONObject().apply {
        put("versionName", BuildConfig.VERSION_NAME)
        put("versionCode", BuildConfig.VERSION_CODE)
        put("packageName", packageName)
      }.toString()
    }

    @JavascriptInterface
    fun reloadLiveApp() {
      runOnUiThread {
        val webView = webViewRef ?: return@runOnUiThread
        triedCacheFallback = false
        fellBackToLocalAsset = false
        webView.settings.cacheMode = WebSettings.LOAD_NO_CACHE
        webView.loadUrl(LIVE_WEB_URL)
      }
    }

    @JavascriptInterface
    fun checkGitHubRelease(requestId: String, rawRepoSlug: String) {
      val repoSlug = rawRepoSlug.trim()
      if (!GITHUB_REPO_REGEX.matches(repoSlug)) {
        deliverAppUpdateResult(requestId, false, 0, "", "Invalid GitHub repo format (use owner/repo)")
        return
      }
      Thread {
        var conn: HttpURLConnection? = null
        try {
          val url = URL("https://api.github.com/repos/$repoSlug/releases/latest")
          conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10000
            readTimeout = 12000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "PMS-Ledger-Android/${BuildConfig.VERSION_NAME}")
          }
          val status = conn.responseCode
          val stream = if (status in 200..299) conn.inputStream else conn.errorStream
          val responseBody = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
          if (status in 200..299) {
            deliverAppUpdateResult(requestId, true, status, responseBody, "")
            return@Thread
          }
          if (status == 404) {
            deliverAppUpdateResult(requestId, false, 404, responseBody, "No release published yet")
            return@Thread
          }
          // Fallback for GitHub API rate limits (e.g. HTTP 403 on shared 5G CGNAT IPs)
          val webFallback = checkGitHubReleaseViaWebRedirect(repoSlug)
          if (webFallback != null) {
            deliverAppUpdateResult(requestId, webFallback.first, webFallback.second, webFallback.third, if (webFallback.first) "" else "No release published yet")
          } else {
            deliverAppUpdateResult(requestId, false, status, responseBody, "HTTP $status")
          }
        } catch (e: Exception) {
          val webFallback = runCatching { checkGitHubReleaseViaWebRedirect(repoSlug) }.getOrNull()
          if (webFallback != null && webFallback.first) {
            deliverAppUpdateResult(requestId, true, 200, webFallback.third, "")
          } else {
            deliverAppUpdateResult(requestId, false, 0, "", e.message ?: "Network error")
          }
        } finally {
          conn?.disconnect()
        }
      }.start()
    }
  }

  private fun checkGitHubReleaseViaWebRedirect(repoSlug: String): Triple<Boolean, Int, String>? {
    var webConn: HttpURLConnection? = null
    return try {
      val webUrl = URL("https://github.com/$repoSlug/releases/latest")
      webConn = (webUrl.openConnection() as HttpURLConnection).apply {
        requestMethod = "GET"
        instanceFollowRedirects = false
        connectTimeout = 10000
        readTimeout = 10000
        setRequestProperty("User-Agent", "PMS-Ledger-Android/${BuildConfig.VERSION_NAME}")
      }
      val code = webConn.responseCode
      val location = webConn.getHeaderField("Location").orEmpty()
      val tagMarker = "/releases/tag/"
      val tagIdx = location.indexOf(tagMarker)
      if (code in 300..399 && tagIdx >= 0) {
        val tag = location.substring(tagIdx + tagMarker.length).substringBefore('?').substringBefore('#').trim()
        if (tag.isNotEmpty()) {
          val apkName = "PMS-Ledger-$tag.apk"
          val apkUrl = "https://github.com/$repoSlug/releases/download/$tag/$apkName"
          val assetObj = JSONObject().apply {
            put("name", apkName)
            put("browser_download_url", apkUrl)
          }
          val synthetic = JSONObject().apply {
            put("tag_name", tag)
            put("name", "PMS Ledger $tag")
            put("body", "New PMS Ledger update ($tag) is ready to install.")
            put("html_url", location)
            put("assets", org.json.JSONArray().put(assetObj))
          }.toString()
          Triple(true, 200, synthetic)
        } else null
      } else if (code in 300..399 && location.endsWith("/releases")) {
        Triple(false, 404, "")
      } else {
        null
      }
    } catch (_: Exception) {
      null
    } finally {
      webConn?.disconnect()
    }
  }

  private fun deliverAppUpdateResult(
    requestId: String,
    ok: Boolean,
    status: Int,
    body: String,
    error: String
  ) {
    val payload = JSONObject().apply {
      put("ok", ok)
      put("status", status)
      put("body", body)
      put("error", error)
    }.toString()
    runOnUiThread {
      webViewRef?.evaluateJavascript(
        "window.__onAppUpdateCheckResult && window.__onAppUpdateCheckResult(${JSONObject.quote(requestId)}, ${JSONObject.quote(payload)});",
        null
      )
    }
  }

  private fun deliverLedgerSyncResult(
    requestId: String,
    ok: Boolean,
    status: Int,
    body: String,
    error: String
  ) {
    val payload = JSONObject().apply {
      put("ok", ok)
      put("status", status)
      put("body", body)
      put("error", error)
    }.toString()
    runOnUiThread {
      webViewRef?.evaluateJavascript(
        "window.__onLedgerSyncResult && window.__onLedgerSyncResult(${JSONObject.quote(requestId)}, ${JSONObject.quote(payload)});",
        null
      )
    }
  }

  private fun shareDataUrlImage(rawFileName: String, dataUrl: String) {
    val commaIndex = dataUrl.indexOf(',')
    if (commaIndex <= 0) {
      Toast.makeText(this, getString(R.string.save_failed), Toast.LENGTH_SHORT).show()
      return
    }
    val header = dataUrl.substring(0, commaIndex)
    val mimeType = header.removePrefix("data:").substringBefore(';').ifBlank { "image/png" }
    val payload = dataUrl.substring(commaIndex + 1)
    val bytes = runCatching { Base64.decode(payload, Base64.DEFAULT) }.getOrNull()
    if (bytes == null) {
      Toast.makeText(this, getString(R.string.save_failed), Toast.LENGTH_SHORT).show()
      return
    }
    val safeName = rawFileName
      .replace(Regex("[\\\\/:*?\"<>|]"), "_")
      .trim()
      .ifBlank { "PMS-Ledger-Image.png" }

    runCatching {
      val dir = File(cacheDir, "shared_bills").apply { mkdirs() }
      val outFile = File(dir, safeName)
      outFile.writeBytes(bytes)
      val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", outFile)
      val shareIntent = Intent(Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newUri(contentResolver, safeName, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      }
      startActivity(Intent.createChooser(shareIntent, getString(R.string.share_images_title)))
    }.onFailure {
      Toast.makeText(this, getString(R.string.save_failed), Toast.LENGTH_SHORT).show()
    }
  }

  private fun shareMultipleDataUrlImages(itemsJson: String) {
    val items = runCatching { org.json.JSONArray(itemsJson) }.getOrNull()
    if (items == null || items.length() == 0) {
      Toast.makeText(this, getString(R.string.save_failed), Toast.LENGTH_SHORT).show()
      return
    }
    if (items.length() == 1) {
      val first = items.optJSONObject(0)
      if (first != null) {
        shareDataUrlImage(first.optString("fileName", "PMS-Ledger-Image.jpg"), first.optString("dataUrl", ""))
      }
      return
    }

    runCatching {
      val dir = File(cacheDir, "shared_bills").apply { mkdirs() }
      val uris = ArrayList<Uri>()
      for (i in 0 until items.length()) {
        val obj = items.optJSONObject(i) ?: continue
        val dataUrl = obj.optString("dataUrl", "")
        val commaIndex = dataUrl.indexOf(',')
        if (commaIndex <= 0) continue
        val payload = dataUrl.substring(commaIndex + 1)
        val bytes = runCatching { Base64.decode(payload, Base64.DEFAULT) }.getOrNull() ?: continue
        val rawName = obj.optString("fileName", "PMS-Scheme-${i + 1}.jpg")
        val safeName = rawName.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifBlank { "PMS-Scheme-${i + 1}.jpg" }
        val outFile = File(dir, "${System.currentTimeMillis()}_${i}_$safeName")
        outFile.writeBytes(bytes)
        uris.add(FileProvider.getUriForFile(this, "$packageName.fileprovider", outFile))
      }
      if (uris.isEmpty()) {
        Toast.makeText(this, getString(R.string.save_failed), Toast.LENGTH_SHORT).show()
        return
      }
      val clip = ClipData.newUri(contentResolver, "PMS Ledger Photos", uris[0])
      for (i in 1 until uris.size) {
        clip.addItem(ClipData.Item(uris[i]))
      }
      val shareIntent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
        type = "image/*"
        putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        clipData = clip
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      }
      startActivity(Intent.createChooser(shareIntent, getString(R.string.share_images_title)))
    }.onFailure {
      Toast.makeText(this, getString(R.string.save_failed), Toast.LENGTH_SHORT).show()
    }
  }

  private fun saveDataUrlFile(rawFileName: String, dataUrl: String) {
    val commaIndex = dataUrl.indexOf(',')
    if (commaIndex <= 0) {
      Toast.makeText(this, getString(R.string.save_failed), Toast.LENGTH_SHORT).show()
      return
    }
    val header = dataUrl.substring(0, commaIndex)
    val payload = dataUrl.substring(commaIndex + 1)
    val mimeType = header
      .removePrefix("data:")
      .substringBefore(';')
      .ifBlank { "application/octet-stream" }

    val bytes = runCatching {
      if (header.contains(";base64", ignoreCase = true)) {
        Base64.decode(payload, Base64.DEFAULT)
      } else {
        Uri.decode(payload).toByteArray(Charsets.UTF_8)
      }
    }.getOrNull()

    if (bytes == null) {
      Toast.makeText(this, getString(R.string.save_failed), Toast.LENGTH_SHORT).show()
      return
    }

    val safeName = rawFileName
      .replace(Regex("[\\\\/:*?\"<>|]"), "_")
      .trim()
      .ifBlank { "pms-ledger-file" }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      runCatching {
        val values = ContentValues().apply {
          put(MediaStore.Downloads.DISPLAY_NAME, safeName)
          put(MediaStore.Downloads.MIME_TYPE, mimeType)
          put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
          put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
          ?: error("Insert returned null")
        contentResolver.openOutputStream(uri)?.use { out ->
          out.write(bytes)
          out.flush()
        } ?: error("OutputStream null")
        values.clear()
        values.put(MediaStore.Downloads.IS_PENDING, 0)
        contentResolver.update(uri, values, null, null)
        Toast.makeText(
          this,
          getString(R.string.saved_to_downloads, safeName),
          Toast.LENGTH_SHORT
        ).show()
      }.onFailure {
        launchCreateDocumentFallback(safeName, mimeType, bytes)
      }
    } else {
      launchCreateDocumentFallback(safeName, mimeType, bytes)
    }
  }

  private fun launchCreateDocumentFallback(fileName: String, mimeType: String, bytes: ByteArray) {
    pendingSaveData = PendingFileSave(fileName, mimeType, bytes)
    runCatching {
      createDocumentLauncher.launch(fileName)
    }.onFailure {
      pendingSaveData = null
      Toast.makeText(this, getString(R.string.save_failed), Toast.LENGTH_SHORT).show()
    }
  }

  override fun onDestroy() {
    ReminderNotificationManager.liveActionListener = null
    filePathCallback?.onReceiveValue(null)
    filePathCallback = null
    webViewRef?.apply {
      stopLoading()
      destroy()
    }
    webViewRef = null
    super.onDestroy()
  }

  companion object {
    private const val ASSET_BASE_PREFIX = "file:///android_asset/"
    private const val INDEX_ASSET_URL = "file:///android_asset/index_aae0703e.html"
    private const val LIVE_WEB_BASE_PREFIX = "https://pandyvlr-prog.github.io/pms_ledger_all"
    private const val LIVE_WEB_URL = "https://pandyvlr-prog.github.io/pms_ledger_all/"
    private const val LEDGER_SYNC_ENDPOINT = "https://pms-gift-manager.vercel.app/api/ledger-sync"
    private val GITHUB_REPO_REGEX = Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")
    private val ALLOWED_EXTERNAL_SCHEMES = setOf("https", "http", "tel", "mailto", "whatsapp")
    private val ALLOWED_STARTER_ASSETS = setOf(
      "image_8373da24.png",
      "WhatsApp_Image_2026-12-15_at_11.53.07_AM_ddb3bac2.jpeg",
      "image_37e859a3.png",
      "WhatsApp_Image_2026-12-15_at_5.13.30_PM_63710457.jpeg",
      "WhatsApp_Image_2026-12-15_at_5.13.29_PM_7cb95035.jpeg"
    )

    private const val BACK_NAV_JS = """
      (function() {
        var openModals = document.querySelectorAll('.modal-backdrop.open');
        if (openModals && openModals.length > 0) {
          openModals[openModals.length - 1].classList.remove('open');
          return 'handled';
        }
        var homePanel = document.getElementById('view-home');
        if (homePanel && !homePanel.classList.contains('active') && typeof switchView === 'function') {
          switchView('home');
          return 'handled';
        }
        return 'exit';
      })();
    """

    private const val NATIVE_BRIDGE_SHIM_JS = """
      (function() {
        if (window.__pmsAndroidBridgeReady) return;
        window.__pmsAndroidBridgeReady = true;
        var shell = document.querySelector('.app-shell');
        if (shell && shell.getBoundingClientRect().height < 100) {
          var fixStyle = document.createElement('style');
          fixStyle.textContent = 'html, body, .app-shell { height: 100% !important; min-height: 100% !important; }';
          document.head.appendChild(fixStyle);
        }
        window.print = function() {
          if (window.AndroidBridge && window.AndroidBridge.print) {
            window.AndroidBridge.print();
          }
        };
        var blobRegistry = new Map();
        if (window.URL && typeof URL.createObjectURL === 'function') {
          var origCreateObjectURL = URL.createObjectURL.bind(URL);
          URL.createObjectURL = function(obj) {
            var url = origCreateObjectURL(obj);
            if (obj instanceof Blob) {
              blobRegistry.set(url, obj);
            }
            return url;
          };
        }
        var origAnchorClick = HTMLAnchorElement.prototype.click;
        HTMLAnchorElement.prototype.click = function() {
          var downloadName = this.getAttribute('download');
          var href = this.getAttribute('href') || this.href || '';
          if (downloadName && window.AndroidBridge && window.AndroidBridge.saveDataUrl) {
            if (href.indexOf('data:') === 0) {
              window.AndroidBridge.saveDataUrl(downloadName, href);
              return;
            }
            if (href.indexOf('blob:') === 0 && blobRegistry.has(href)) {
              var blob = blobRegistry.get(href);
              var reader = new FileReader();
              reader.onloadend = function() {
                if (typeof reader.result === 'string') {
                  window.AndroidBridge.saveDataUrl(downloadName, reader.result);
                }
              };
              reader.readAsDataURL(blob);
              return;
            }
          }
          return origAnchorClick.apply(this, arguments);
        };
      })();
    """
  }
}

@Composable
private fun PmsLedgerWebViewScreen(
  onBackPress: () -> Unit,
  createWebView: (Context) -> WebView
) {
  BackHandler(onBack = onBackPress)

  val bottomInsets = WindowInsets.navigationBars.union(WindowInsets.ime)

  Column(
    modifier = Modifier
      .fillMaxSize()
      .background(WarmCreamHeader)
      .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
  ) {
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .windowInsetsTopHeight(WindowInsets.safeDrawing)
        .background(WarmCreamHeader)
    )
    Box(
      modifier = Modifier
        .weight(1f)
        .fillMaxWidth()
    ) {
      AndroidView(
        modifier = Modifier
          .fillMaxSize()
          .testTag("pms_ledger_webview"),
        factory = createWebView
      )
    }
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .windowInsetsBottomHeight(bottomInsets)
        .background(SoftNavGrey)
    )
  }
}
