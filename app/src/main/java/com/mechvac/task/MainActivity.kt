package com.mechvac.task

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.content.pm.PackageManager
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    companion object {
        const val EXTRA_PATH = "path"
        private const val REQ_NOTIF = 3
        private const val REQ_LAUNCH_NOTIF = 5
        private const val REQ_FILE = 9
        private const val REQ_GEO = 11
        private const val REQ_CAM = 13
        /** True while the app is on screen. */
        @Volatile var visible = false
        /** The page open in the app, so a chat you are already reading does not notify you. */
        @Volatile var currentUrl = ""
    }

    private var web: WebView? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var geoPending: Pair<String, GeolocationPermissions.Callback>? = null
    private var camPending: PermissionRequest? = null
    private var permStep = 99
    private var batteryPending = false
    private var settingsPending = false
    private var notifTried = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Notify.channels(this)
        if (Prefs(this).baseUrl.isBlank()) showSetup() else openWeb(intent?.getStringExtra(EXTRA_PATH))
        // Ask for notifications straight away (Android 13+), before sign-in
        if (Build.VERSION.SDK_INT >= 33 && !Perms.hasNotifications(this) && !Prefs(this).notifAskedAtLaunch) {
            Prefs(this).notifAskedAtLaunch = true
            notifTried = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_LAUNCH_NOTIF)
        }
    }

    // ---------- first launch, when no address was built into the app ----------
    private fun showSetup() {
        val pad = (24 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.parseColor("#EFF5F7"))
        }
        val title = TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 28f
            setTextColor(Color.parseColor("#0097B2"))
        }
        val hint = TextView(this).apply {
            text = "Enter your company’s MechVac Task website address."
            textSize = 16f
            setTextColor(Color.parseColor("#12303A"))
            setPadding(0, pad / 2, 0, pad / 2)
        }
        val input = EditText(this).apply {
            this.hint = "https://task.yourcompany.com"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
        }
        val go = Button(this).apply { text = "Continue" }
        go.setOnClickListener {
            var url = input.text.toString().trim().trimEnd('/')
            if (url.isNotEmpty() && !url.startsWith("http")) url = "https://$url"
            if (!Regex("^https?://[^\\s/]+.*$").matches(url)) {
                Toast.makeText(this, "Please enter a valid address", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            Prefs(this).baseUrl = url
            openWeb(null)
        }
        box.addView(title); box.addView(hint)
        box.addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        box.addView(go, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(box)
    }

    // ---------- the MechVac Task website inside the app ----------
    @SuppressLint("SetJavaScriptEnabled")
    private fun openWeb(path: String?) {
        val base = Prefs(this).baseUrl
        val baseHost = Uri.parse(base).host
        val w = WebView(this)
        web = w
        setContentView(w)
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            setGeolocationEnabled(true)
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            userAgentString = "$userAgentString MechVacTaskApp/${BuildConfig.VERSION_NAME}"
        }
        CookieManager.getInstance().setAcceptCookie(true)
        w.addJavascriptInterface(Bridge(this), "MechVacApp")

        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                // our own pages stay inside the app; WhatsApp, phone calls, maps etc. open in their apps
                if ((url.scheme == "https" || url.scheme == "http") && url.host == baseHost) return false
                try { startActivity(Intent(Intent.ACTION_VIEW, url)) } catch (e: Exception) { }
                return true
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                currentUrl = url ?: ""
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) view.loadDataWithBaseURL(null, offlinePage(base), "text/html", "utf-8", null)
            }
        }

        w.webChromeClient = object : WebChromeClient() {
            // the CRM's "Add my location" on a lead: only our own site, after Android's location permission
            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
                if (Uri.parse(origin).host != baseHost) { callback.invoke(origin, false, false); return }
                val fine = Manifest.permission.ACCESS_FINE_LOCATION
                val coarse = Manifest.permission.ACCESS_COARSE_LOCATION
                if (checkSelfPermission(fine) == PackageManager.PERMISSION_GRANTED || checkSelfPermission(coarse) == PackageManager.PERMISSION_GRANTED) {
                    callback.invoke(origin, true, false)
                } else {
                    geoPending = origin to callback
                    requestPermissions(arrayOf(fine, coarse), REQ_GEO)
                }
            }

            // chat camera: only our own site, after Android's camera (and microphone, for video) permission
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    if (request.origin.host != baseHost) { request.deny(); return@runOnUiThread }
                    val wanted = request.resources.filter { it == PermissionRequest.RESOURCE_VIDEO_CAPTURE || it == PermissionRequest.RESOURCE_AUDIO_CAPTURE }
                    if (wanted.isEmpty()) { request.deny(); return@runOnUiThread }
                    val need = mutableListOf<String>()
                    if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in wanted && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.CAMERA)
                    if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in wanted && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.RECORD_AUDIO)
                    if (need.isEmpty()) { request.grant(wanted.toTypedArray()); return@runOnUiThread }
                    camPending?.deny()
                    camPending = request
                    requestPermissions(need.toTypedArray(), REQ_CAM)
                }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                if (camPending == request) camPending = null
            }

            // profile photos, task attachments and chat files
            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                return try {
                    startActivityForResult(chooserIntent(params), REQ_FILE)
                    true
                } catch (e: Exception) {
                    fileCallback = null
                    Toast.makeText(this@MainActivity, "No app found to choose files", Toast.LENGTH_SHORT).show()
                    false
                }
            }
        }

        // documents and files from tasks and chat are saved to Downloads
        w.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            try {
                val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
                val req = DownloadManager.Request(Uri.parse(url))
                    .setTitle(name)
                    .setMimeType(mimeType)
                    .addRequestHeader("Cookie", CookieManager.getInstance().getCookie(url) ?: "")
                    .addRequestHeader("User-Agent", userAgent)
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                getSystemService(DownloadManager::class.java)?.enqueue(req)?.let { myDownloads.add(it) }
                watchDownloads()
                Toast.makeText(this, "Downloading $name", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e2: Exception) { }
            }
        }
        w.loadUrl(base + (path ?: "/dashboard.php"))
    }

    // a finished download (quotation PDF, Excel export, task file) opens by itself
    private val myDownloads = mutableSetOf<Long>()
    private var downloadWatcher: BroadcastReceiver? = null

    private fun watchDownloads() {
        if (downloadWatcher != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1)
                if (!myDownloads.remove(id)) return
                val dm = getSystemService(DownloadManager::class.java) ?: return
                val uri = try { dm.getUriForDownloadedFile(id) } catch (e: Exception) { null } ?: return
                Files.open(this@MainActivity, uri, dm.getMimeTypeForDownloadedFile(id))
            }
        }
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        // the "download finished" message comes from Android itself, so the receiver must accept outside broadcasts
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, filter, Context.RECEIVER_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(r, filter)
        downloadWatcher = r
    }

    override fun onDestroy() {
        downloadWatcher?.let { try { unregisterReceiver(it) } catch (e: Exception) { } }
        downloadWatcher = null
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FILE) {
            // every file chosen (several come back as ClipData), not only the first
            val uris = mutableListOf<Uri>()
            if (resultCode == RESULT_OK && data != null) {
                data.clipData?.let { c -> for (i in 0 until c.itemCount) c.getItemAt(i).uri?.let { uris.add(it) } }
                if (uris.isEmpty()) data.data?.let { uris.add(it) }
            }
            fileCallback?.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
            fileCallback = null
        }
    }

    private fun offlinePage(base: String) = """
        <html><head><meta name="viewport" content="width=device-width,initial-scale=1"></head>
        <body style="font-family:sans-serif;background:#EFF5F7;color:#12303A;display:flex;align-items:center;justify-content:center;height:90vh;text-align:center;padding:20px">
        <div><div style="font-size:48px">📶</div><h2>No internet</h2><p>Check your mobile data or Wi-Fi.</p>
        <a href="$base/dashboard.php" style="display:inline-block;margin-top:12px;background:#0097B2;color:#fff;padding:12px 24px;border-radius:10px;text-decoration:none;font-weight:bold">Try again</a></div></body></html>
    """.trimIndent()

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val path = intent.getStringExtra(EXTRA_PATH) ?: return
        web?.loadUrl(Prefs(this).baseUrl + path)
    }

    /**
     * Picker for the page's file box. Photos & videos open the phone's gallery (photo picker);
     * documents open the file picker. Both let you choose many when the page allows it.
     */
    private fun chooserIntent(params: WebChromeClient.FileChooserParams): Intent {
        val multi = params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
        val accepts = params.acceptTypes.flatMap { it.split(",") }.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val mediaOnly = accepts.isNotEmpty() && accepts.all { it.startsWith("image/") || it.startsWith("video/") }
        if (mediaOnly) {
            val images = accepts.all { it.startsWith("image/") }
            val videos = accepts.all { it.startsWith("video/") }
            if (Build.VERSION.SDK_INT >= 33) {
                return Intent(MediaStore.ACTION_PICK_IMAGES).apply {
                    if (images) type = "image/*" else if (videos) type = "video/*"
                    if (multi) putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, minOf(30, MediaStore.getPickImagesMaxLimit()))
                }
            }
            return Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = if (images) "image/*" else if (videos) "video/*" else "*/*"
                if (!images && !videos) putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multi)
            }
        }
        // documents: turn ".pdf" style entries into types; if any is unknown (e.g. .dwg) show every file
        val mimes = accepts.map { a -> if (a.startsWith(".")) MimeTypeMap.getSingleton().getMimeTypeFromExtension(a.substring(1)) else a }
        return Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            if (mimes.isNotEmpty() && mimes.none { it == null }) putExtra(Intent.EXTRA_MIME_TYPES, mimes.filterNotNull().distinct().toTypedArray())
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multi)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val w = web
        if (w != null && w.canGoBack()) w.goBack() else @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun onResume() {
        super.onResume()
        visible = true
        if (Prefs(this).token != null) {
            SyncJob.schedule(this)
            LiveService.start(this)   // only if the admin switched on the always-on check
            val app = applicationContext
            Thread { Feed.run(app) }.start()   // fresh settings, Firebase token, and anything missed
        }
        if (settingsPending) {
            settingsPending = false
            permStep++
            nextPermission()
        } else if (batteryPending) {
            batteryPending = false
            permStep = 2
            nextPermission()
        }
    }

    override fun onPause() {
        super.onPause()
        visible = false
        CookieManager.getInstance().flush()
    }

    // ---------- view-only chat files: block screenshots and screen recording, and report screenshot tries ----------
    /** Android 14 and newer tell the app when someone takes a screenshot of it. */
    private val screenshotCallback: Any? = if (Build.VERSION.SDK_INT >= 34) Activity.ScreenCaptureCallback {
        runOnUiThread { web?.evaluateJavascript("window.mvAppScreenshot && window.mvAppScreenshot()", null) }
    } else null

    override fun onStart() {
        super.onStart()
        if (Build.VERSION.SDK_INT >= 34) {
            try { registerScreenCaptureCallback(mainExecutor, screenshotCallback as Activity.ScreenCaptureCallback) } catch (e: Exception) { }
        }
    }

    override fun onStop() {
        if (Build.VERSION.SDK_INT >= 34) {
            try { unregisterScreenCaptureCallback(screenshotCallback as Activity.ScreenCaptureCallback) } catch (e: Exception) { }
        }
        super.onStop()
    }

    /** The page asks for this while view-only files are on screen: screenshots and recordings then come out black. */
    fun setSecure(on: Boolean) {
        runOnUiThread {
            if (on) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    // ---------- called when the website links this phone to the signed-in person ----------
    fun onLinked() {
        SyncJob.schedule(this)
        val app = applicationContext
        Thread { Feed.run(app) }.start()   // gets the Firebase settings and registers this phone for instant alerts
        askPermissions(force = false)
    }

    fun openNotificationSettings() {
        try {
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        } catch (e: Exception) { openAppSettings() }
    }

    fun openAppSettings() {
        try { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) } catch (e: Exception) { }
    }

    // ---------- notifications, battery, autostart: one step at a time with a short explanation ----------
    fun askPermissions(force: Boolean) {
        val p = Prefs(this)
        if (!force && p.permsAsked) return
        p.permsAsked = true
        if (force) { p.autostartShown = false; notifTried = false }
        permStep = 0
        nextPermission()
    }

    private fun nextPermission() {
        while (permStep < 3) {
            when (permStep) {
                0 -> if (!Perms.hasNotifications(this)) {
                    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED && !notifTried) {
                        notifTried = true
                        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
                    } else {
                        explain("Turn on notifications", "Notifications are off for this app. On the next screen, switch on “Allow notifications”, then come back.") {
                            settingsPending = true
                            openNotificationSettings()
                        }
                    }
                    return
                }
                1 -> if (!Perms.batteryOk(this)) {
                    explain("Get alerts without delay", "Some phones stop apps to save battery, which delays task and chat notifications. Tap “Allow” on the next screen.") {
                        batteryPending = true
                        try {
                            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                        } catch (e: Exception) {
                            try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (e2: Exception) { batteryPending = false; permStep = 2; nextPermission() }
                        }
                    }
                    return
                }
                2 -> if (Autostart.needed() && !Prefs(this).autostartShown) {
                    explain("Allow Autostart", Autostart.instructions()) {
                        Prefs(this).autostartShown = true
                        settingsPending = true
                        if (!Autostart.open(this)) { settingsPending = false; openAppSettings(); permStep++ }
                    }
                    return
                }
            }
            permStep++
        }
        finishPermissions()
    }

    private fun finishPermissions() {
        permStep = 99
        SyncJob.schedule(this)
        LiveService.start(this)
        if (Perms.hasNotifications(this)) Toast.makeText(this, "All set. You will get notifications even when the app is closed.", Toast.LENGTH_LONG).show()
        web?.evaluateJavascript("document.dispatchEvent(new Event('visibilitychange'))", null)
    }

    private fun explain(title: String, message: String, onOk: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton("Continue") { _, _ -> onOk() }
            .setNegativeButton("Not now") { _, _ -> permStep++; nextPermission() }
            .show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_GEO) {
            val ok = grantResults.any { it == PackageManager.PERMISSION_GRANTED }
            geoPending?.let { (origin, cb) -> cb.invoke(origin, ok, false) }
            geoPending = null
            return
        }
        if (requestCode == REQ_CAM) {
            camPending?.let { req ->
                // grant what Android allowed: camera without microphone still gives photos and silent videos
                val ok = req.resources.filter {
                    (it == PermissionRequest.RESOURCE_VIDEO_CAPTURE && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) ||
                    (it == PermissionRequest.RESOURCE_AUDIO_CAPTURE && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                }
                if (ok.isEmpty() || ok.none { it == PermissionRequest.RESOURCE_VIDEO_CAPTURE }) req.deny() else req.grant(ok.toTypedArray())
            }
            camPending = null
            return
        }
        if (requestCode == REQ_LAUNCH_NOTIF) return
        if (requestCode == REQ_NOTIF && permStep < 3) {
            // if Android refused without a popup (refused before), the same step now opens Settings instead
            if (Perms.hasNotifications(this)) permStep++
            nextPermission()
        }
    }
}
