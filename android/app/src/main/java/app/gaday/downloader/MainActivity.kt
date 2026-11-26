package app.gaday.downloader

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.Icon
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.util.Rational
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private lateinit var web: WebView
    private lateinit var rootBox: FrameLayout
    private var insetTop = 0
    private var insetBottom = 0
    private val pool = Executors.newCachedThreadPool()

    // Floating (picture-in-picture) window. It opens by itself when the person leaves the app (Home, recent apps,
    // another app) while a video is playing. The system shows only the video, so play/pause is a button in the
    // window itself. Pressing it sends this broadcast, and the page then pauses or resumes.
    private var pipPlaying = false
    private var pipHasPrev = false      // the page says whether there is a video before / after this one
    private var pipHasNext = false

    // Buttons of the floating window and the notification come back here as broadcasts; the page then reacts.
    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val js = when (intent.action) {
                PIP_PREV -> "window.__step && window.__step(-1)"
                PIP_NEXT -> "window.__step && window.__step(1)"
                AUDIO_ENDED -> "window.__audioEnded && window.__audioEnded()"      // the background sound finished
                else -> "window.__pipToggle && window.__pipToggle()"
            }
            web.evaluateJavascript(js, null)
        }
    }

    private fun pipAction(code: Int, action: String, iconRes: Int, label: String, enabled: Boolean): RemoteAction {
        val pending = PendingIntent.getBroadcast(
            this, code, Intent(action).setPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return RemoteAction(Icon.createWithResource(this, iconRes), label, label, pending).apply { isEnabled = enabled }
    }

    private fun pipParams(): PictureInPictureParams {
        val label = if (pipPlaying) "Pause" else "Play"
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))
            .setActions(listOf(
                pipAction(1, PIP_PREV, R.drawable.ic_pip_prev, "Previous", pipHasPrev),
                pipAction(0, PIP_TOGGLE, if (pipPlaying) R.drawable.ic_pip_pause else R.drawable.ic_pip_play, label, true),
                pipAction(2, PIP_NEXT, R.drawable.ic_pip_next, "Next", pipHasNext),
            ))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(pipPlaying)      // Android 12+: floats on its own while a video plays
        }
        return builder.build()
    }

    // "Play in the background" (a setting in the page): a notification service keeps playback alive with the screen locked.
    private var bgPlay = false
    private var playerOpen = false
    private var serviceOn = false

    private fun syncPlaybackService() {
        if (PlaybackService.audioActive) return      // the service is playing the sound itself and keeps its own notification
        val intent = Intent(this, PlaybackService::class.java).putExtra("playing", pipPlaying)
        try {
            if (bgPlay && playerOpen) {
                if (serviceOn) startService(intent) else ContextCompat.startForegroundService(this, intent)
                serviceOn = true
            } else if (serviceOn) {
                stopService(Intent(this, PlaybackService::class.java))
                serviceOn = false
            }
        } catch (_: Exception) {
        }
    }

    // Android 10 and 11 have no automatic mode: float the player when the person leaves while a video plays.
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (pipPlaying && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            try {
                enterPictureInPictureMode(pipParams())
            } catch (_: Exception) {
            }
        }
    }

    // Full-screen video: WebView hands us a view to show above everything else.
    private var fullscreenView: View? = null
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null

    private val chrome = object : WebChromeClient() {
        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            if (fullscreenView != null) {
                callback.onCustomViewHidden()
                return
            }
            fullscreenView = view
            fullscreenCallback = callback
            view.setBackgroundColor(Color.BLACK)
            (window.decorView as FrameLayout).addView(
                view,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
            setSystemBars(visible = false)
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE   // like YouTube: turn sideways
        }

        override fun onHideCustomView() {
            val view = fullscreenView ?: return
            (window.decorView as FrameLayout).removeView(view)
            fullscreenView = null
            fullscreenCallback?.onCustomViewHidden()
            fullscreenCallback = null
            setSystemBars(visible = true)
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    private val adHosts = listOf("doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google.", "pagead2.")

    private fun isAdRequest(u: Uri): Boolean {
        val host = u.host.orEmpty()
        val path = u.path.orEmpty()
        return adHosts.any { host.contains(it) } || path.startsWith("/pagead/") ||
            path.contains("/api/stats/ads") || path.contains("/ptracking") || path.contains("/get_midroll_")
    }

    /** Ad blocking for YouTube (see assets/adblock.js). Only runs inside YouTube's own pages and frames. */
    private fun injectAdblock(target: WebView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        try {
            val script = assets.open("adblock.js").bufferedReader().use { it.readText() }
            WebViewCompat.addDocumentStartJavaScript(
                target, script,
                setOf("https://www.youtube-nocookie.com", "https://www.youtube.com", "https://m.youtube.com"),
            )
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------ edge to edge

    /** The page draws behind the status and navigation bars; it gets their sizes as CSS variables. */
    private fun pushInsets() {
        val d = resources.displayMetrics.density
        val js = "document.documentElement.style.setProperty('--inset-top','${(insetTop / d).toInt()}px');" +
            "document.documentElement.style.setProperty('--inset-bottom','${(insetBottom / d).toInt()}px')"
        web.evaluateJavascript(js, null)
    }

    private fun dp(n: Int): Int = (n * resources.displayMetrics.density).toInt()

    private fun setSystemBars(visible: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (visible) controller.show(WindowInsetsCompat.Type.systemBars()) else controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val backend = (application as GadayApp).backend
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        // edge to edge: the app draws behind the status and navigation bars
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        web = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#101216"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.mediaPlaybackRequiresUserGesture = false
            // The app never zooms: no pinch, no zoom buttons. (Picture-in-picture resizes the window, which could leave it zoomed.)
            settings.setSupportZoom(false)
            settings.builtInZoomControls = false
            settings.displayZoomControls = false
            webChromeClient = chrome
            webViewClient = object : WebViewClient() {
                // The page lives at https://appassets.androidplatform.net/assets/index.html (served from the app).
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    val u = request.url
                    if (isAdRequest(u)) {
                        return WebResourceResponse("text/plain", "utf-8", 204, "No Content", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                    }
                    // the app's own player streams video through /stream/<token> (see Backend.openStream)
                    if (u.host == "appassets.androidplatform.net" && u.path?.startsWith("/stream/") == true) {
                        return try {
                            backend.openStream(u.lastPathSegment.orEmpty(), request.requestHeaders)
                        } catch (_: Exception) {
                            null
                        }
                    }
                    // the last-resort player's temporary file (see Backend.previewFile)
                    if (u.host == "appassets.androidplatform.net" && u.path?.startsWith("/tempfile/") == true) {
                        return try {
                            backend.openTempFile(u.lastPathSegment.orEmpty(), request.requestHeaders)
                        } catch (_: Exception) {
                            null
                        }
                    }
                    return assetLoader.shouldInterceptRequest(u)
                }

                // Never navigate the app itself away from the page (frames inside it may load normally).
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                    request.isForMainFrame

                override fun onPageFinished(view: WebView, url: String?) {
                    pushInsets()
                }
            }
            addJavascriptInterface(Bridge(backend), "Android")
        }
        rootBox = FrameLayout(this)
        rootBox.setBackgroundColor(Color.parseColor("#101216"))
        rootBox.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(rootBox)
        ViewCompat.setOnApplyWindowInsetsListener(rootBox) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            insetTop = bars.top
            insetBottom = bars.bottom
            v.setPadding(bars.left, 0, bars.right, if (ime.bottom > bars.bottom) ime.bottom else 0)   // keyboard pushes the page up
            pushInsets()
            insets
        }

        injectAdblock(web)
        val filter = IntentFilter().apply {
            addAction(PIP_TOGGLE); addAction(PIP_PREV); addAction(PIP_NEXT); addAction(AUDIO_ENDED)
        }
        ContextCompat.registerReceiver(this, pipReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html")

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (fullscreenView != null) {
            chrome.onHideCustomView()       // back leaves full screen first
            return
        }
        moveTaskToBack(true)   // keep downloads running instead of closing the app
    }

    // Tell the page when the app is out of sight, so it can hand the sound to the background player.
    override fun onStop() {
        super.onStop()
        web.evaluateJavascript("window.__appHidden && window.__appHidden(true)", null)
    }

    override fun onStart() {
        super.onStart()
        web.evaluateJavascript("window.__appHidden && window.__appHidden(false)", null)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_LOCATION) return
        when {
            grantResults.isEmpty() -> sendLocation(null, null, "off")          // the question was cancelled (another one was open)
            grantResults[0] == PackageManager.PERMISSION_GRANTED -> findLocation()
            else -> sendLocation(null, null, "denied")
        }
    }

    private fun sendLocation(lat: Double?, lon: Double?, why: String?) {
        val js = if (lat != null && lon != null) "window.__gotLocation && window.__gotLocation($lat,$lon)"
        else "window.__gotLocation && window.__gotLocation(null,null,'${why ?: "off"}')"
        runOnUiThread { web.evaluateJavascript(js, null) }
    }

    /** An approximate position (network based, no GPS needed). The weather is the same across a few kilometres, so a recent one will do. */
    private fun findLocation() {
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        var best: Location? = null
        for (provider in listOf(LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
            try {
                val l = lm.getLastKnownLocation(provider) ?: continue
                if (best == null || l.time > best.time) best = l
            } catch (_: Exception) {
            }
        }
        val known = best
        if (known != null && System.currentTimeMillis() - known.time < 6 * 60 * 60 * 1000L) {
            sendLocation(known.latitude, known.longitude, null)
            return
        }
        val fallback = { if (known != null) sendLocation(known.latitude, known.longitude, null) else sendLocation(null, null, "off") }
        try {
            if (!lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) { fallback(); return }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                lm.getCurrentLocation(LocationManager.NETWORK_PROVIDER, null, mainExecutor) { loc ->
                    if (loc != null) sendLocation(loc.latitude, loc.longitude, null) else fallback()
                }
            } else {
                @Suppress("DEPRECATION")
                lm.requestSingleUpdate(LocationManager.NETWORK_PROVIDER, object : LocationListener {
                    override fun onLocationChanged(loc: Location) = sendLocation(loc.latitude, loc.longitude, null)
                    @Deprecated("Deprecated in Java")
                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                    override fun onProviderEnabled(provider: String) {}
                    override fun onProviderDisabled(provider: String) {}
                }, Looper.getMainLooper())
            }
        } catch (_: Exception) {
            fallback()
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        web.evaluateJavascript("window.__pipChanged && window.__pipChanged($isInPictureInPictureMode)", null)
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(pipReceiver)
        } catch (_: Exception) {
        }
        web.removeJavascriptInterface("Android")
        if (serviceOn) { stopService(Intent(this, PlaybackService::class.java)); serviceOn = false }
        if (isFinishing) (application as GadayApp).backend.clearPreviewFiles()   // the temporary video goes with the app
        super.onDestroy()
    }

    /** What index.html calls through window.Android. */
    inner class Bridge(private val backend: Backend) {

        @JavascriptInterface
        fun request(id: Int, method: String, path: String, body: String) {
            pool.execute {
                val (status, text) = backend.handle(method, path, body)
                val js = "window.__bridgeResult($id,$status,${JSONObject.quote(text)})"
                runOnUiThread { web.evaluateJavascript(js, null) }
            }
        }

        /** The page tells us whether the video is playing, so the floating window shows Play or Pause, and so Android knows when to float by itself. */
        @JavascriptInterface
        fun pipState(playing: Boolean) {
            runOnUiThread {
                pipPlaying = playing
                if (playing) playerOpen = true
                try {
                    setPictureInPictureParams(pipParams())
                } catch (_: Exception) {
                }
                syncPlaybackService()
            }
        }

        /** The page says whether a previous / next video exists, so the floating window greys out buttons that go nowhere. */
        @JavascriptInterface
        fun queueState(hasPrev: Boolean, hasNext: Boolean) {
            runOnUiThread {
                pipHasPrev = hasPrev
                pipHasNext = hasNext
                try {
                    setPictureInPictureParams(pipParams())
                } catch (_: Exception) {
                }
            }
        }

        /**
         * The "Auto" mood asks where the person roughly is. Android shows its own permission question the first time;
         * the answer comes back to the page as window.__gotLocation(lat, lon) or (null, null, why).
         */
        @JavascriptInterface
        fun requestLocation() {
            runOnUiThread {
                if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                    findLocation()
                } else {
                    requestPermissions(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION), REQ_LOCATION)
                }
            }
        }

        /** The person turned "Play in the background" on or off. */
        @JavascriptInterface
        fun backgroundPlay(enabled: Boolean) {
            runOnUiThread {
                bgPlay = enabled
                syncPlaybackService()
            }
        }

        /** The page hands the sound over (screen locked, app left): play just the audio, from [posMs]. */
        @JavascriptInterface
        fun audioStart(path: String, posMs: Long): Boolean {
            val service = PlaybackService.instance ?: return false
            val port = (application as GadayApp).mediaServer.ensureStarted()
            runOnUiThread { service.playAudio("http://127.0.0.1:$port$path", posMs) }
            return true
        }

        /** The page takes the sound back. Returns {"pos": ms, "playing": bool, "ended": bool}. */
        @JavascriptInterface
        fun audioStop(): String = PlaybackService.instance?.stopAudio() ?: """{"pos":-1,"playing":true,"ended":false}"""

        /** The player was closed: nothing is left to keep playing. */
        @JavascriptInterface
        fun playbackEnded() {
            runOnUiThread {
                playerOpen = false
                pipPlaying = false
                syncPlaybackService()
            }
        }

        @JavascriptInterface
        fun clipboard(): String {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            return cm.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString().orEmpty()
        }
    }

    private companion object {
        const val PIP_TOGGLE = "app.gaday.downloader.PIP_TOGGLE"
        const val PIP_PREV = "app.gaday.downloader.PIP_PREV"
        const val PIP_NEXT = "app.gaday.downloader.PIP_NEXT"
        const val AUDIO_ENDED = "app.gaday.downloader.AUDIO_ENDED"
        const val REQ_LOCATION = 2
    }
}
