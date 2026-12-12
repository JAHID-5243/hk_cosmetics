package com.hongkongcosmetics.delivery

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.View
import android.view.WindowManager
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import org.json.JSONObject

/**
 * HK Cosmetics — a full-screen WebView wrapper around the shared
 * company page (assets/index.html, the same file the iOS app hosts),
 * plus the native pieces the page cannot do itself:
 *
 *  - `HKNative` bridge:
 *      speak(text, lang) / stopSpeak()  -> the phone's TextToSpeech
 *        engine (route + arrival announcements)
 *      setIdentity(json)   -> who is logged in on this phone
 *        ({name, phone, role, personId}); stored natively so the
 *        tracking service knows whose fleet node to write
 *      setFleetState(json) -> the page's delivery picture
 *        ({delivering, nextName, remaining, deliveredToday, pinnedToday}), merged
 *        into every fleet node
 *      startTracking()     -> ask the location/notification/battery
 *        permissions (once, at setup) and start [TrackingService];
 *        from login on, tracking never stops for duty purposes
 *      isTracking()        -> whether the service is running now
 *      setLiveTargets(json)/clearLiveTarget(id) -> the customer
 *        live-link targets the service writes natively (see LiveShare)
 *      keepScreenOn(on)    -> FLAG_KEEP_SCREEN_ON while a delivery
 *        run / navigation is active on the map page (v1.8 — the
 *        screen used to auto-off every few seconds while driving);
 *        the page releases it the moment the run ends or he leaves
 *        the map page, so it never burns battery idle
 *      getSharedLocation() -> a location shared/opened into the app
 *        (geo: / Google Maps / share.google / Waze), or "" — later
 *        arrivals are pushed as window.HKOnSharedLocation(json) and
 *        the page's agent auto-saves the pin with zero further taps
 *  - Shared-intent intake for ACTION_VIEW (geo:, maps hosts,
 *    share.google, waze.com/ul) and ACTION_SEND text (a WhatsApp
 *    "Share" of a location link). Short links are resolved by
 *    following redirects; a place label travels with the coordinates
 *    when the link carries one.
 */
class MainActivity : Activity() {

    private lateinit var webView: WebView
    private var pendingGeoOrigin: String? = null
    private var pendingGeoCallback: GeolocationPermissions.Callback? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences

    // A location shared by another app, as a JSON string for the
    // page; empty until one arrives. pageLoaded gates the direct JS
    // push — before that, the page picks the value up via
    // getSharedLocation().
    @Volatile private var sharedLocJson: String = ""
    @Volatile private var pageLoaded = false

    // TextToSpeech state. The engine initialises asynchronously, so
    // utterances requested before it is ready are queued.
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val pendingSpeech = mutableListOf<Pair<String, String>>()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        prefs = getSharedPreferences(Identity.PREFS_NAME, Context.MODE_PRIVATE)
        activeActivity = WeakReference(this)

        // If the app was opened from a shared location link, extract
        // the coordinates now (the page picks them up after login).
        handleSharedIntent(intent)

        webView = WebView(this)
        setContentView(webView)

        val s: WebSettings = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.setGeolocationEnabled(true)
        s.cacheMode = WebSettings.LOAD_DEFAULT
        s.mediaPlaybackRequiresUserGesture = false
        s.useWideViewPort = false
        s.loadWithOverviewMode = false
        s.builtInZoomControls = false
        s.displayZoomControls = false

        // The native bridge must be registered before the page loads.
        webView.addJavascriptInterface(HKBridge(), "HKNative")

        webView.webViewClient = object : WebViewClient() {
            // Keep ordinary link taps inside the app — EXCEPT links
            // that belong to another app (WhatsApp share links, tel:,
            // geo:, …): those are handed to Android via an intent,
            // because the WebView cannot load non-http(s) schemes.
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                if (url != null && isExternalAppLink(url)) {
                    openExternalLink(url)
                    return true
                }
                if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                    view?.loadUrl(url)
                    return true
                }
                return false
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString() ?: return false
                return shouldOverrideUrlLoading(view, url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pageLoaded = true
                // Hand the page a shared location, if one arrived.
                pushSharedLocationToPage()
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            // The map page asks for the phone's location through the
            // browser geolocation API. Ask Android for permission
            // first, then answer the page's prompt.
            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED
                ) {
                    callback?.invoke(origin, true, false)
                } else {
                    pendingGeoOrigin = origin
                    pendingGeoCallback = callback
                    requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 1001)
                }
            }
        }

        // Hide the system status bar for a real full-screen app feel
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN

        // Restore tracking after an app restart: a logged-in phone is
        // a tracked phone (boot + watchdog cover the other paths).
        if (Identity.exists(this)) {
            TrackingWatchdog.schedule(this)
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                startTrackingService()
            }
        }

        webView.loadUrl("file:///android_asset/index.html")
    }

    // ------------------------------------------------------------------
    // External-app links: WhatsApp & friends leave via intents
    // ------------------------------------------------------------------

    private fun isExternalAppLink(url: String): Boolean {
        val uri = try {
            Uri.parse(url)
        } catch (e: Exception) {
            return false
        }
        if (uri.host?.lowercase(Locale.ROOT) == "wa.me") return true
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        return scheme == "whatsapp" || scheme == "tel" || scheme == "mailto" ||
            scheme == "geo" || scheme == "sms" || scheme == "intent"
    }

    private fun openExternalLink(url: String) {
        try {
            val intent = if (url.startsWith("intent:")) {
                Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
            } else {
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
            }
            startActivity(intent)
        } catch (e: Exception) {
            // No handler app (e.g. WhatsApp not installed): stay put.
        }
    }

    // ------------------------------------------------------------------
    // JavaScript bridge: HKNative
    // ------------------------------------------------------------------

    inner class HKBridge {

        @JavascriptInterface
        fun speak(text: String, lang: String) {
            if (text.isBlank()) return
            mainHandler.post { speakQueued(text, lang) }
        }

        @JavascriptInterface
        fun stopSpeak() {
            mainHandler.post { stopSpeaking() }
        }

        /** Who is logged in on this phone (stored natively). */
        @JavascriptInterface
        fun setIdentity(json: String) {
            Identity.setIdentity(this@MainActivity, json)
        }

        /** The page's delivery picture, merged into every fleet node. */
        @JavascriptInterface
        fun setFleetState(json: String) {
            Identity.setFleetState(this@MainActivity, json)
        }

        /**
         * Login happened: run the one-time permission chain (location,
         * background location, notifications, battery exemption) and
         * start the always-on tracking service.
         */
        @JavascriptInterface
        fun startTracking() {
            mainHandler.post { requestTrackingStart() }
        }

        @JavascriptInterface
        fun isTracking(): Boolean = TrackingService.isRunning()

        /**
         * Hand the tracking service the live-location targets
         * ([{id, kind:"me"|"stop", name, stopLat, stopLng, ahead,
         * etaMin, lang}]). From here the SERVICE writes the Firebase
         * nodes from its own GPS fixes — no page JS involved, so the
         * writes survive the app being backgrounded with the screen
         * off. An empty array clears all targets.
         */
        @JavascriptInterface
        fun setLiveTargets(jsonArrayString: String) {
            LiveShare.setTargets(this@MainActivity, jsonArrayString)
        }

        /** Drop ONE live target (delivery done). */
        @JavascriptInterface
        fun clearLiveTarget(id: String) {
            LiveShare.clearTarget(this@MainActivity, id)
        }

        /** Keep the screen on while driving a run/navigation. */
        @JavascriptInterface
        fun keepScreenOn(on: Boolean) {
            mainHandler.post {
                try {
                    if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } catch (e: Exception) {
                    // Window already gone — nothing to keep on.
                }
            }
        }

        /** A shared location waiting for the page, or "". */
        @JavascriptInterface
        fun getSharedLocation(): String = sharedLocJson

        /**
         * v2.7 update checker: open a web link in the system
         * browser (Chrome). The WebView cannot download/install
         * an APK itself, so the update banner hands the APK URL
         * out through an ACTION_VIEW intent; Android then asks
         * the driver to tap Install, as required for sideloads.
         * http(s) only — the page can never launch other schemes
         * through this door.
         */
        @JavascriptInterface
        fun openUrl(url: String) {
            val u = url.trim()
            if (!u.startsWith("https://") && !u.startsWith("http://")) return
            mainHandler.post { openExternalLink(u) }
        }
    }

    // ------------------------------------------------------------------
    // TextToSpeech (route + arrival announcements)
    // ------------------------------------------------------------------

    private fun speakQueued(text: String, lang: String) {
        ensureTts()
        if (ttsReady) {
            speakNow(text, lang)
        } else {
            synchronized(pendingSpeech) { pendingSpeech.add(text to lang) }
        }
    }

    private fun ensureTts() {
        if (tts != null) return
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                ttsReady = true
                val queued: List<Pair<String, String>> = synchronized(pendingSpeech) {
                    val copy = pendingSpeech.toList()
                    pendingSpeech.clear()
                    copy
                }
                queued.forEach { (text, lang) -> speakNow(text, lang) }
            }
        }
    }

    private fun speakNow(text: String, lang: String) {
        val engine = tts ?: return
        engine.setLanguage(localeFor(engine, lang))
        engine.speak(
            text,
            TextToSpeech.QUEUE_ADD,
            null,
            "hk-" + System.currentTimeMillis()
        )
    }

    private fun stopSpeaking() {
        synchronized(pendingSpeech) { pendingSpeech.clear() }
        try {
            tts?.stop()
        } catch (e: Exception) {
            // Engine already gone — nothing to stop.
        }
    }

    /**
     * Map a page language code ("en", "ar", or a full locale like
     * "en-US" / "ar-AE") to a Locale the TTS engine can actually
     * speak. If the exact language is unavailable, fall back through
     * the bare language to Locale.US — never fail silently.
     */
    private fun localeFor(engine: TextToSpeech, lang: String): Locale {
        val cleaned = lang.trim().replace('_', '-')
        if (cleaned.isNotEmpty()) {
            val full = Locale.forLanguageTag(cleaned)
            if (engine.isLanguageAvailable(full) >= TextToSpeech.LANG_AVAILABLE) {
                return full
            }
            val shortCode = cleaned.substringBefore('-').lowercase(Locale.ROOT)
            if (shortCode.isNotEmpty() && shortCode != cleaned.lowercase(Locale.ROOT)) {
                val short = Locale(shortCode)
                if (engine.isLanguageAvailable(short) >= TextToSpeech.LANG_AVAILABLE) {
                    return short
                }
            }
        }
        return Locale.US
    }

    // ------------------------------------------------------------------
    // Tracking start: the one-time permission chain
    // ------------------------------------------------------------------

    private fun requestTrackingStart() {
        if (!Identity.exists(this)) return
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                ),
                REQ_TRACKING_FINE
            )
            return
        }
        continueTrackingStart()
    }

    private fun continueTrackingStart() {
        // Background location is a separate, second ask on Android 10+.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                REQ_BACKGROUND
            )
            return
        }
        afterLocationPerms()
    }

    private fun afterLocationPerms() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQ_NOTIFICATIONS
            )
        }
        maybeRequestBatteryExemption()
        startTrackingService()
    }

    private fun startTrackingService() {
        if (!Identity.exists(this)) return
        try {
            TrackingService.start(this)
        } catch (e: Exception) {
            // Start refused (background limits): boot/watchdog retry.
        }
        TrackingWatchdog.schedule(this)
    }

    /**
     * Ask ONCE for a battery-optimisation exemption, so the phone's
     * battery management does not kill the tracking service. The
     * answer is remembered natively; the app never nags twice.
     */
    private fun maybeRequestBatteryExemption() {
        if (prefs.getBoolean(Identity.KEY_BATT_EXEMPT_ASKED, false)) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        prefs.edit().putBoolean(Identity.KEY_BATT_EXEMPT_ASKED, true).apply()
        try {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            // Some phones hide this screen: tracking still runs, the
            // watchdog just has to work harder.
        }
    }

    // ------------------------------------------------------------------
    // Shared locations: geo: / Google Maps / share.google / Waze links
    // ------------------------------------------------------------------

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleSharedIntent(intent)
    }

    /**
     * Parse a VIEW or SEND intent for coordinates; short links
     * (maps.app.goo.gl, goo.gl, share.google) resolve async. Any
     * failure is silent: the app simply opens normally.
     */
    private fun handleSharedIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val data = intent.data ?: return
                handleSharedUrl(data.toString(), data.host)
            }
            Intent.ACTION_SEND -> {
                if (intent.type != "text/plain") return
                val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
                val url = extractUrlFromText(text)
                if (url != null) {
                    handleSharedUrl(url, try { Uri.parse(url).host } catch (e: Exception) { null })
                } else {
                    // A bare "lat, lng" share with no link at all.
                    val p = Regex("(-?\\d{1,3}\\.\\d+)\\s*,\\s*(-?\\d{1,3}\\.\\d+)").find(text)
                    if (p != null) {
                        val pair = validPair(p.groupValues[1], p.groupValues[2])
                        if (pair != null) setSharedLocation(pair.first, pair.second, "")
                    }
                }
            }
        }
    }

    private fun handleSharedUrl(url: String, host: String?) {
        val direct = extractLatLng(url)
        if (direct != null) {
            setSharedLocation(direct.first, direct.second, extractLabel(url))
            return
        }
        if (host == "maps.app.goo.gl" || host == "goo.gl" || host == "share.google") {
            Thread {
                val resolved = resolveShortLink(url)
                val p = resolved?.let { extractLatLng(it) }
                if (p != null && resolved != null) {
                    val label = extractLabel(resolved)
                    runOnUiThread { setSharedLocation(p.first, p.second, label) }
                }
            }.start()
        }
    }

    private fun extractUrlFromText(text: String): String? {
        val m = Regex("(geo:\\S+|https?://\\S+)").find(text) ?: return null
        return m.value.trimEnd('.', ',', ')', ']', '"', '\'')
    }

    private fun setSharedLocation(lat: Double, lng: Double, label: String) {
        if (lat < -90.0 || lat > 90.0 || lng < -180.0 || lng > 180.0) return
        val o = JSONObject()
        o.put("lat", lat)
        o.put("lng", lng)
        if (label.isNotEmpty()) o.put("label", label)
        sharedLocJson = o.toString()
        if (pageLoaded) pushSharedLocationToPage()
    }

    private fun pushSharedLocationToPage() {
        if (!::webView.isInitialized || sharedLocJson.isEmpty()) return
        val escaped = sharedLocJson
            .replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\n", "\\n")
            .replace("\r", "")
        val js = "if (window.HKOnSharedLocation) { window.HKOnSharedLocation('" + escaped + "'); }"
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(js, null)
            }
        }
    }

    /**
     * Pull a lat/lng pair out of a map link, in precision order:
     * Google "!3d<lat>!4d<lng>" data params, "@lat,lng" in the path,
     * a geo: URI body, Waze's ll parameter, then the q / query /
     * destination / ll query parameters (whose values may carry a
     * label after the numbers).
     */
    private fun extractLatLng(url: String): Pair<Double, Double>? {
        val bang = Regex("!3d(-?\\d+\\.\\d+)!4d(-?\\d+\\.\\d+)").find(url)
        if (bang != null) {
            val p = validPair(bang.groupValues[1], bang.groupValues[2])
            if (p != null) return p
        }
        val at = Regex("@(-?\\d+\\.\\d+),(-?\\d+\\.\\d+)").find(url)
        if (at != null) {
            val p = validPair(at.groupValues[1], at.groupValues[2])
            if (p != null) return p
        }
        if (url.startsWith("geo:")) {
            val body = url.substring(4).substringBefore("?").substringBefore(";")
            val p = parseLatLngPair(body)
            // geo:0,0?q=<real coords> is a common form — fall through
            // to the query parameters instead of accepting 0,0.
            if (p != null && !(p.first == 0.0 && p.second == 0.0)) return p
        }
        try {
            val uri = Uri.parse(url)
            for (key in listOf("ll", "q", "query", "destination")) {
                val v = uri.getQueryParameter(key)
                if (v != null) {
                    val p = parseLatLngPair(v)
                    if (p != null) return p
                }
            }
        } catch (e: Exception) {
            // Unparseable URI — no coordinates, nothing to do.
        }
        return null
    }

    /**
     * The place label a link carries, when it carries one:
     * geo:…?q=lat,lng(Label), a maps q/query value with text after
     * the coordinates, or Waze's q parameter. "" when there is none —
     * the page then reverse-geocodes the name itself.
     */
    private fun extractLabel(url: String): String {
        try {
            val uri = Uri.parse(url)
            // Waze: ll holds the coordinates, q holds the name.
            if (uri.host?.contains("waze") == true) {
                val q = uri.getQueryParameter("q")
                if (!q.isNullOrBlank() && parseLatLngPair(q) == null) return q.trim()
            }
            for (key in listOf("q", "query")) {
                val v = uri.getQueryParameter(key) ?: continue
                val paren = Regex("\\(([^)]+)\\)").find(v)
                if (paren != null) {
                    val inside = paren.groupValues[1].trim()
                    if (inside.isNotEmpty() && parseLatLngPair(inside) == null) return inside
                }
                // Text after the coordinate pair, e.g. "25.2,55.3 Shop".
                val m = Regex("^-?\\d+(\\.\\d+)?\\s*,\\s*-?\\d+(\\.\\d+)?\\s+(.+)$").find(v.trim())
                if (m != null) {
                    val rest = m.groupValues[3].trim().trim('(', ')')
                    if (rest.isNotEmpty()) return rest
                }
            }
        } catch (e: Exception) {
            // No label — the page falls back to geocoding.
        }
        return ""
    }

    private fun parseLatLngPair(s: String): Pair<Double, Double>? {
        val parts = s.split(",")
        if (parts.size < 2) return null
        return validPair(parts[0], parts[1])
    }

    private fun validPair(a: String, b: String): Pair<Double, Double>? {
        val lat = leadingDouble(a) ?: return null
        val lng = leadingDouble(b) ?: return null
        if (lat < -90.0 || lat > 90.0 || lng < -180.0 || lng > 180.0) return null
        return lat to lng
    }

    /** Leading numeric token of a string ("55.3 (Home)" -> 55.3). */
    private fun leadingDouble(s: String): Double? {
        val m = Regex("^-?\\d+(\\.\\d+)?").find(s.trim()) ?: return null
        return m.value.toDoubleOrNull()
    }

    /**
     * Follow a short link by hand (no auto-redirect): read the
     * Location header hop by hop, up to 3 hops, and return the final
     * URL. Returns null on any network problem — silent fallback.
     */
    private fun resolveShortLink(startUrl: String): String? {
        var current = startUrl
        try {
            repeat(3) {
                val conn = URL(current).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Android)")
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (loc.isNullOrEmpty()) return current
                    current = URL(URL(current), loc).toString()
                } else {
                    conn.disconnect()
                    return current
                }
            }
        } catch (e: Exception) {
            return null
        }
        return current
    }

    // ------------------------------------------------------------------
    // Activity plumbing
    // ------------------------------------------------------------------

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        when (requestCode) {
            1001 -> {
                pendingGeoCallback?.invoke(pendingGeoOrigin, granted, false)
                pendingGeoOrigin = null
                pendingGeoCallback = null
            }
            REQ_TRACKING_FINE -> {
                // Granted -> continue the chain. Denied -> tracking
                // cannot run; the page still works, and the next
                // login attempt asks again.
                if (granted) continueTrackingStart()
            }
            REQ_BACKGROUND -> {
                // Granted or not, finish the chain: foreground
                // tracking still starts; background permission only
                // decides how hard Android lets it keep running.
                afterLocationPerms()
            }
            REQ_NOTIFICATIONS -> {
                // Nothing depends on the answer here.
            }
        }
    }

    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        if (activeActivity?.get() === this) {
            activeActivity = null
        }
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (e: Exception) {
            // ignore
        }
        tts = null
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        private const val REQ_TRACKING_FINE = 1002
        private const val REQ_BACKGROUND = 1003
        private const val REQ_NOTIFICATIONS = 1004

        private var activeActivity: WeakReference<MainActivity>? = null
    }
}
