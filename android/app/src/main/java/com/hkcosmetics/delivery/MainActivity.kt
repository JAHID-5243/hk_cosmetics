package com.hongkongcosmetics.delivery

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ClipboardManager
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.telephony.SmsManager
import android.view.View
import android.view.WindowManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.ValueCallback
import android.webkit.WebViewClient
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.io.ByteArrayOutputStream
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
 *      liveState()/setLive(on) -> v3.1 Live ON/OFF (default ON);
 *        OFF stops fleet/customer publishing, Accident Alert stays
 *      setLiveTargets(json)/clearLiveTarget(id) -> the customer
 *        live-link targets the service writes natively (see LiveShare)
 *      keepScreenOn(on)    -> FLAG_KEEP_SCREEN_ON. v4.3: set
 *        natively in onCreate/onResume so the display NEVER
 *        auto-offs while the app is open on duty (Jahid reported
 *        it sleeping every few minutes); the page only releases
 *        it when Live is turned OFF (off duty)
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
    // v3.8 profile photo: WebView file inputs do NOTHING unless the
    // host implements onShowFileChooser — that was why tapping the
    // photo option did nothing for Jahid.
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null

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

    // Accident Alert voice SOS: continuous SpeechRecognizer while
    // the driver has it on (foreground only — Android does not
    // allow background mic listening for this; impact + bang
    // monitors in the tracking service cover screen-off).
    private var voiceRecognizer: SpeechRecognizer? = null
    // v10.21 dong guard: brief mute of SYSTEM/NOTIFICATION beep
    // streams only around recognizer start, restored on ready or
    // 800 ms. Volume levels never changed; music/alarm/ring and
    // speaker voice untouched.
    private var dongGuardStreams: List<Int> = emptyList()
    private var voiceUsingOnDevice = false
    private var voiceWanted = false
    // v10.20 SOUND FIX (Jahid: "sound baraile automatically kome
    // jai" - raising the volume, it lowered itself again):
    // ROOT CAUSE was here. v7.3-v10.19 forced EVERY stream
    // (music/system/notification/alarm/...) to volume 0 + mute
    // for the whole voice session, and v10.17 re-asserted that
    // every 300 ms - so any volume Jahid raised was pushed back
    // to 0 within a third of a second, and speaker voice was
    // silent except for a brief restore of the OLD saved level.
    // FIX: this app NEVER touches the phone volume or mute state
    // again - no setStreamVolume, no adjustStreamVolume, no
    // mute guard. The recognizer dong is suppressed without
    // volume: on-device recognizer where the phone has one
    // (it plays no dong), prefer-offline + dictation extras,
    // and longer silence windows so restarts (dong chances)
    // are rare. Speaker TTS plays at the phone's own volume,
    // exactly as Jahid set it.
    private var voiceRestartPending = false
    private var ttsActiveUtterances = 0

    // TextToSpeech state. The engine initialises asynchronously, so
    // utterances requested before it is ready are queued.
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val pendingSpeech = mutableListOf<Pair<String, String>>()

    // v3.2 SMS sent-result tracking: sendId -> [partsLeft, firstErrorCode].
    // The page is told the REAL result (ok / no service / radio off / ...)
    // instead of a false "sent" the moment the radio accepts the message.
    private val smsPending = mutableMapOf<Int, IntArray>()
    private var smsSendSeq = 0
    private val smsSentReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val id = intent?.getIntExtra(EXTRA_SMS_ID, -1) ?: -1
            var done: Int? = null
            synchronized(smsPending) {
                val st = smsPending[id] ?: return
                if (resultCode != Activity.RESULT_OK && st[1] == 0) st[1] = resultCode
                st[0]--
                if (st[0] <= 0) { smsPending.remove(id); done = st[1] }
            }
            val err = done ?: return
            if (err == 0) {
                Log.i(TAG, "SMS sent OK (id=$id)")
                pushSmsResult("ok")
            } else {
                Log.e(TAG, "SMS send failed (id=$id, resultCode=$err)")
                pushSmsResult(smsErrorName(err))
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        prefs = getSharedPreferences(Identity.PREFS_NAME, Context.MODE_PRIVATE)
        restoreSoundOnceV20() /* v10.20: undo old mute flags once */
        activeActivity = WeakReference(this)

        // If the app was opened from a shared location link, extract
        // the coordinates now (the page picks them up after login).
        handleSharedIntent(intent)
        handleSosIntent(intent)

        // v4.3: keep the display on for the whole duty while the
        // app is open — before the page even loads.
        if (Identity.liveOn(this)) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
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
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileChooserCallback?.onReceiveValue(null)
                fileChooserCallback = filePathCallback
                val intent = try {
                    fileChooserParams?.createIntent()
                } catch (e: Exception) { null } ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE); type = "image/*"
                }
                return try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(intent, REQ_FILE_CHOOSER)
                    true
                } catch (e: Exception) {
                    fileChooserCallback = null
                    false
                }
            }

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

        // v3.2: listen for real SMS sent results.
        val smsFilter = IntentFilter(ACTION_SMS_SENT)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(smsSentReceiver, smsFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(smsSentReceiver, smsFilter)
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

        /**
         * v7.4: hand the stored identity back to the page so a
         * cleared page storage restores the SAME account (same
         * personId) instead of forcing a fresh setup/duplicate.
         */
        @JavascriptInterface
        fun getIdentity(): String =
            Identity.identity(this@MainActivity)?.toString() ?: ""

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

        /** v3.1 Live ON/OFF state: "on" (default, duty) or "off". */
        @JavascriptInterface
        fun liveState(): String =
            if (Identity.liveOn(this@MainActivity)) "on" else "off"

        /**
         * v3.1: turn Live on/off. OFF persists the choice, writes
         * the final offline fleet node + stopped customer nodes,
         * and refreshes the notification; the service itself keeps
         * running for Accident Alert. ON republishes at once.
         */
        @JavascriptInterface
        fun setLive(on: Boolean): String {
            Identity.setLiveOn(this@MainActivity, on)
            if (!on) TrackingService.publishLiveOff(this@MainActivity)
            mainHandler.post {
                // v4.6: Live OFF = off duty, stop voice listening
                // too (its restart beep disturbed at night).
                // Impact/bang in the service stay for accident.
                if (!on) stopVoiceSos()
                TrackingService.refresh(this@MainActivity)
                if (on) startTrackingService()
            }
            return if (on) "on" else "off"
        }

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

        /** Keep the screen on while the app is open / Live ON (v4.3). */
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

        /** A shared location waiting for the page, or "".
         *  Consumed once, so a deleted pin never resurrects. */
        @JavascriptInterface
        fun getSharedLocation(): String {
            val s = sharedLocJson
            sharedLocJson = ""
            return s
        }

        /** v8.3: page asks again once it truly has focus —
         *  Android blocks clipboard reads before window focus,
         *  which made copy-link -> open-HK silently fail. */
        @JavascriptInterface
        fun checkClipboardLink() {
            mainHandler.post { checkClipboardForMapLink() }
        }

        /** v8.3: maps.app.goo.gl is Google Maps' verified App
         *  Link — Android sends WhatsApp taps straight there and
         *  never offers HK. The only door: turn OFF "Open
         *  supported links" for Google Maps, then the next tap
         *  shows the chooser and HK can be picked Always.
         *  This opens that exact settings page in one tap. */
        @JavascriptInterface
        fun openGoogleMapsLinkSettings() {
            mainHandler.post {
                val mapsPkg = "com.google.android.apps.maps"
                try {
                    if (Build.VERSION.SDK_INT >= 31) {
                        startActivity(Intent(
                            Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS,
                            Uri.parse("package:" + mapsPkg)))
                    } else {
                        startActivity(Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + mapsPkg)))
                    }
                } catch (e: Exception) {
                    try {
                        startActivity(Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + mapsPkg)))
                    } catch (e2: Exception) { }
                }
            }
        }

        /** v7.7: a Google Maps link pasted into the app search.
         *  Resolved natively (short links, plus codes, place-name
         *  links) and pushed back as HKOnSharedLocation — the pin
         *  falls inside HK, never in Google Maps. */
        @JavascriptInterface
        fun resolveMapLink(url: String) {
            val u = url.trim()
            if (u.isEmpty()) return
            val host = try { Uri.parse(u).host } catch (e: Exception) { null }
            handleSharedUrl(u, host)
        }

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

        /**
         * v3.8 JS fallback: native photo picker that returns a
         * downscaled JPEG data URI via window.HKOnPhotoPicked —
         * works even if the WebView file input misbehaves.
         */
        @JavascriptInterface
        fun pickPhoto() {
            mainHandler.post {
                try {
                    val i = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE); type = "image/*"
                    }
                    @Suppress("DEPRECATION")
                    startActivityForResult(i, REQ_PHOTO_PICK)
                } catch (e: Exception) {
                    pushPhotoPicked("")
                }
            }
        }

        // ---- Accident Alert bridge ----

        /** Pending impact/bang trigger JSON, or "" (page polls at login). */
        @JavascriptInterface
        fun getPendingSos(): String = AccidentMonitor.pendingJson(this@MainActivity)

        @JavascriptInterface
        fun clearPendingSos() {
            AccidentMonitor.clearPending(this@MainActivity)
        }

        @JavascriptInterface
        fun smsPermissionState(): String =
            if (checkSelfPermission(Manifest.permission.SEND_SMS) ==
                PackageManager.PERMISSION_GRANTED) "granted" else "denied"

        @JavascriptInterface
        fun requestSmsPermission() {
            mainHandler.post {
                if (checkSelfPermission(Manifest.permission.SEND_SMS) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    requestPermissions(arrayOf(Manifest.permission.SEND_SMS), REQ_SMS)
                }
            }
        }

        /**
         * v3.2: open this app's App info page, where Android hides
         * "Allow restricted settings" (⋮ menu) for sideloaded apps —
         * without it the SMS Allow switch stays greyed out.
         */
        @JavascriptInterface
        fun openAppInfoSettings() {
            mainHandler.post {
                try {
                    val i = Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + packageName)
                    )
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(i)
                } catch (e: Exception) {
                    Log.e(TAG, "openAppInfoSettings failed", e)
                }
            }
        }

        /**
         * Automatic family SMS after an alert (also used by the
         * v3.2 test-SMS button). Returns true only when the message
         * was QUEUED with the radio — the real result arrives via
         * window.HKOnSmsResult(code): "ok", "no_service",
         * "radio_off", "null_pdu", "generic", "limit_exceeded" or
         * "error". Returns false when permission is missing — the
         * page then shows one-tap SMS/WhatsApp buttons instead
         * (honest fallback).
         */
        @JavascriptInterface
        fun sendSms(number: String, text: String): Boolean {
            val num = number.replace(Regex("[\\s\\-().]"), "")
            if (num.isEmpty() || text.isBlank()) return false
            if (checkSelfPermission(Manifest.permission.SEND_SMS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                Log.e(TAG, "sendSms: SEND_SMS permission not granted")
                return false
            }
            return try {
                val sms: SmsManager = if (Build.VERSION.SDK_INT >= 31) {
                    getSystemService(SmsManager::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    SmsManager.getDefault()
                }
                val parts = sms.divideMessage(text)
                val id = synchronized(smsPending) {
                    smsSendSeq++
                    smsPending[smsSendSeq] = intArrayOf(parts.size, 0)
                    smsSendSeq
                }
                val sentIntents = ArrayList<PendingIntent>(parts.size)
                for (idx in parts.indices) {
                    val i = Intent(ACTION_SMS_SENT).setPackage(packageName)
                    i.putExtra(EXTRA_SMS_ID, id)
                    i.putExtra(EXTRA_SMS_PART, idx)
                    sentIntents.add(
                        PendingIntent.getBroadcast(
                            this@MainActivity, id * 100 + idx, i,
                            PendingIntent.FLAG_UPDATE_CURRENT or
                                PendingIntent.FLAG_IMMUTABLE
                        )
                    )
                }
                sms.sendMultipartTextMessage(num, null, parts, sentIntents, null)
                Log.i(TAG, "SMS queued to $num in ${parts.size} part(s), id=$id")
                true
            } catch (e: Exception) {
                Log.e(TAG, "sendSms failed", e)
                pushSmsResult("error")
                false
            }
        }

        @JavascriptInterface
        fun voiceSosState(): String = when {
            !SpeechRecognizer.isRecognitionAvailable(this@MainActivity) -> "unsupported"
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED -> "granted"
            else -> "denied"
        }

        /**
         * Turn Voice SOS listening on/off. Returns the resulting
         * state for the page: on / off / denied / unsupported.
         * Permission is asked in context (the More toggle).
         */
        @JavascriptInterface
        fun setVoiceSos(on: Boolean): String {
            if (!on) {
                mainHandler.post { stopVoiceSos() }
                return "off"
            }
            if (!SpeechRecognizer.isRecognitionAvailable(this@MainActivity)) {
                return "unsupported"
            }
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                mainHandler.post {
                    requestPermissions(
                        arrayOf(Manifest.permission.RECORD_AUDIO), REQ_VOICE_MIC
                    )
                }
                return "denied"
            }
            mainHandler.post { startVoiceSos() }
            return "on"
        }

        @JavascriptInterface
        fun bangState(): String =
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED) "granted" else "denied"

        /**
         * v7.9: bang listening is totally off — always "off",
         * never asks mic permission for outside sound. Only the
         * voice command "help me" opens Accident Alert.
         */
        @JavascriptInterface
        fun setBangMonitor(on: Boolean, sensitivity: String): String {
            AccidentMonitor.setBangEnabled(this@MainActivity, false, sensitivity)
            return "off"
        }

        /** SOS countdown alarm (v10.20: nothing is muted any
         *  more, the page beep sounds at phone volume as-is). */
        @JavascriptInterface
        fun sosAlarmSound(on: Boolean) {
            // No-op kept for page compatibility. Never touch volume.
        }

        /** Live sound level JSON for the calibration meter. */
        @JavascriptInterface
        fun soundLevel(): String = AccidentMonitor.soundLevelJson(this@MainActivity)
    }

    // ------------------------------------------------------------------
    // Accident Alert voice SOS ("Accident, help me, help me")
    // ------------------------------------------------------------------

    private fun startVoiceSos() {
        voiceWanted = true
        AccidentMonitor.setVoiceActive(this, true)
        if (voiceRecognizer == null) {
            // v10.20: on-device recognizer plays no dong and
            // needs no volume muting; fall back to the normal
            // recognizer only where on-device is unavailable.
            voiceRecognizer = try {
                if (Build.VERSION.SDK_INT >= 31 &&
                    SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
                ) { voiceUsingOnDevice = true
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(this) }
                else SpeechRecognizer.createSpeechRecognizer(this)
            } catch (e: Exception) {
                SpeechRecognizer.createSpeechRecognizer(this)
            }
            voiceRecognizer?.setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    val texts = results?.getStringArrayList(
                        SpeechRecognizer.RESULTS_RECOGNITION
                    )
                    texts?.forEach { pushVoiceHeard(it) } /* soft 'help me' may be 2nd/3rd alternative */
                    restartVoiceSos(350)
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val texts = partialResults?.getStringArrayList(
                        SpeechRecognizer.RESULTS_RECOGNITION
                    )
                    // Partial results catch a shouted phrase early,
                    // before the driver finishes speaking.
                    texts?.forEach { pushVoiceHeard(it) } /* soft 'help me' may be 2nd/3rd alternative */
                }

                override fun onError(error: Int) {
                    // No-match / timeout are normal in a quiet cab:
                    // keep listening with a small backoff. A hard
                    // error (mic busy, permission) backs off longer.
                    // v4.6: longer quiet backoff = fewer restart
                    // cycles (and fewer chances to beep) at night.
                    restoreDongGuard()
                    // v10.21: on-device model missing (language not
                    // downloaded) errors + beeps in a loop - fall
                    // back to normal recognizer once.
                    if (voiceUsingOnDevice &&
                        (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                         error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)) {
                        voiceUsingOnDevice = false
                        try { voiceRecognizer?.destroy() } catch (e: Exception) { }
                        voiceRecognizer = null
                        if (voiceWanted) mainHandler.postDelayed({ startVoiceSos() }, 600)
                        return
                    }
                    val delay = if (error == SpeechRecognizer.ERROR_NO_MATCH ||
                        error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                    ) 2500L else 4000L
                    restartVoiceSos(delay)
                }

                override fun onReadyForSpeech(params: Bundle?) {
                    restoreDongGuard() /* dong moment passed */
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
        listenOnce()
    }

    /**
     * v10.20 one-time repair: v7.3-v10.19 left stream MUTE
     * flags on. Clear only the mute flag (never the volume
     * level Jahid chose), once, then never touch sound again.
     */
    private fun restoreSoundOnceV20() {
        try {
            if (prefs.getBoolean("hk_soundfix_v20_restored", false)) return
            prefs.edit().putBoolean("hk_soundfix_v20_restored", true).apply()
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            for (stream in listOf(
                AudioManager.STREAM_MUSIC, AudioManager.STREAM_SYSTEM,
                AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_ALARM
            )) {
                try {
                    if (am.isStreamMute(stream)) {
                        am.adjustStreamVolume(
                            stream, AudioManager.ADJUST_UNMUTE, 0)
                    }
                } catch (e: Exception) { }
            }
        } catch (e: Exception) { }
    }

    private fun applyDongGuard() {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val streams = listOf(
                AudioManager.STREAM_SYSTEM,
                AudioManager.STREAM_NOTIFICATION
            ).filter { !am.isStreamMute(it) }
            streams.forEach {
                am.adjustStreamVolume(it, AudioManager.ADJUST_MUTE, 0)
            }
            dongGuardStreams = streams
            mainHandler.postDelayed({ restoreDongGuard() }, 800)
        } catch (e: Exception) { }
    }

    private fun restoreDongGuard() {
        if (dongGuardStreams.isEmpty()) return
        val streams = dongGuardStreams
        dongGuardStreams = emptyList()
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            streams.forEach {
                am.adjustStreamVolume(it, AudioManager.ADJUST_UNMUTE, 0)
            }
        } catch (e: Exception) { }
    }

    private fun listenOnce() {
        if (!voiceWanted) return
        applyDongGuard() /* v10.21: no dong, volume untouched */
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                // v10.20 dong off WITHOUT touching phone volume:
                // prefer offline/on-device, dictation mode, and
                // longer silence windows = far fewer restarts.
                // Partial results still catch "help me" at once.
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra("android.speech.extra.DICTATION_MODE", true)
                putExtra("android.speech.extra.SUPPRESS_BEEP", true)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 10000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 5000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 6000L)
            }
            voiceRecognizer?.startListening(intent)
        } catch (e: Exception) {
            restartVoiceSos(4000)
        }
    }

    private fun restartVoiceSos(delayMs: Long) {
        if (!voiceWanted || voiceRestartPending) return
        voiceRestartPending = true
        mainHandler.postDelayed({
            voiceRestartPending = false
            if (voiceWanted) listenOnce()
        }, delayMs)
    }

    private fun stopVoiceSos() {
        restoreDongGuard()
        voiceWanted = false
        voiceRestartPending = false
        AccidentMonitor.setVoiceActive(this, false)
        try { voiceRecognizer?.stopListening() } catch (e: Exception) { }
        try { voiceRecognizer?.cancel() } catch (e: Exception) { }
        // v10.20: nothing to restore - volume was never touched.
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
                tts?.setOnUtteranceProgressListener(
                    object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            // v10.20: speaks at phone volume as set
                        }
                        override fun onDone(utteranceId: String?) {
                            mainHandler.post {
                                ttsActiveUtterances =
                                    maxOf(0, ttsActiveUtterances - 1)
                            }
                        }
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            mainHandler.post {
                                ttsActiveUtterances =
                                    maxOf(0, ttsActiveUtterances - 1)
                            }
                        }
                    }
                )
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
        ttsActiveUtterances++
        engine.setLanguage(localeFor(engine, lang))
        // v10.20: speaker voice at the phone's own volume -
        // navigation-guidance usage, utterance volume 1.0,
        // stream level never raised or lowered by the app.
        try {
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
        } catch (e: Exception) { }
        val params = Bundle()
        params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        engine.speak(
            text,
            TextToSpeech.QUEUE_ADD,
            params,
            "hk-" + System.currentTimeMillis()
        )
    }

    private fun stopSpeaking() {
        ttsActiveUtterances = 0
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
        handleSosIntent(intent)
    }

    /** v7.9: old bang/impact notification intents never open SOS. */
    private fun handleSosIntent(intent: Intent?) {
        AccidentMonitor.clearPending(this)
    }

    private fun pushSosToPage(json: String) {
        if (!::webView.isInitialized) return
        val escaped = json.replace("\\", "\\\\").replace("'", "\\'")
        val js = "if (window.HKOnSosTrigger) { window.HKOnSosTrigger('" + escaped + "'); }"
        runOnUiThread {
            if (!isFinishing && !isDestroyed) webView.evaluateJavascript(js, null)
        }
    }

    private fun pushVoiceHeard(text: String) {
        if (!::webView.isInitialized || !pageLoaded) return
        val escaped = text.replace("\\", "\\\\").replace("'", "\\'")
            .replace("\n", " ").replace("\r", " ")
        val js = "if (window.HKOnVoiceHeard) { window.HKOnVoiceHeard('" + escaped + "'); }"
        runOnUiThread {
            if (!isFinishing && !isDestroyed) webView.evaluateJavascript(js, null)
        }
    }

    /** v3.2: real SMS sent result -> page (window.HKOnSmsResult). */
    private fun pushSmsResult(code: String) {
        if (!::webView.isInitialized || !pageLoaded) return
        val js = "if (window.HKOnSmsResult) { window.HKOnSmsResult(" +
            JSONObject.quote(code) + "); }"
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(js, null)
            }
        }
    }

    private fun smsErrorName(code: Int): String = when (code) {
        SmsManager.RESULT_ERROR_NO_SERVICE -> "no_service"
        SmsManager.RESULT_ERROR_RADIO_OFF -> "radio_off"
        SmsManager.RESULT_ERROR_NULL_PDU -> "null_pdu"
        SmsManager.RESULT_ERROR_LIMIT_EXCEEDED -> "limit_exceeded"
        else -> "generic"
    }

    private fun pushSosPermission() {
        if (!::webView.isInitialized || !pageLoaded) return
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(
                    "if (window.HKOnSosPermission) { window.HKOnSosPermission(); }", null
                )
            }
        }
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
            Intent.ACTION_SEND, Intent.ACTION_PROCESS_TEXT -> {
                if (intent.type != "text/plain") return
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                    ?: intent.getStringExtra(Intent.EXTRA_PROCESS_TEXT) ?: return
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
        /* v7.7: most shared Google links carry NO coordinates.
           Jahid's maps.app.goo.gl link resolves to
           /maps/place/8JHV+5QP <name> - Al Shawamekh - Abu Dhabi
           — a short plus code + place name only, so the old code
           silently did nothing and the pin never fell in HK.
           Now: follow the short link, then (1) coordinates if the
           final URL has them, (2) plus code decoded against the
           locality in the place name (geocoded), (3) the place
           name itself geocoded. All async, silent on failure. */
        Thread {
            var target = url
            if (host == "maps.app.goo.gl" || host == "goo.gl" ||
                host == "share.google" || extractLatLng(url) == null) {
                resolveShortLink(url)?.let { target = it }
            }
            val found = locationFromMapsUrl(target)
            if (found != null) {
                runOnUiThread { setSharedLocation(found.first, found.second, found.third) }
            } else if (prefs.getString("hk_last_clip_link", "") == url) {
                // Failed once (no signal?) — allow a retry next open.
                prefs.edit().remove("hk_last_clip_link").apply()
            }
        }.start()
    }

    /** Coordinates + label from a (resolved) Google Maps URL. */
    private fun locationFromMapsUrl(url: String): Triple<Double, Double, String>? {
        val label = extractLabel(url)
        extractLatLng(url)?.let { return Triple(it.first, it.second, label) }
        val place = placeNameFromUrl(url)
        // The plus arrives percent-encoded (%2B) in place URLs.
        val plus = Regex("([23456789CFGHJMPQRVWX]{4,8}\\+[23456789CFGHJMPQRVWX]{2,3})")
            .find(url.replace("%2B", "+").replace("%2b", "+").uppercase())
            ?.groupValues?.get(1)
        if (plus != null) {
            if (plus.indexOf('+') >= 8) {
                decodePlusCode(plus)?.let { return Triple(it.first, it.second, label) }
            }
            // Short plus code: needs a nearby reference. The place
            // text after the code ("Al Shawamekh - SHM11 - Abu
            // Dhabi") geocodes to within a few km — enough.
            val ref = place?.let { geocodePlace(it.second) }
                ?: place?.let { geocodePlace(it.first) }
            if (ref != null) {
                recoverPlusCode(plus, ref.first, ref.second)?.let {
                    return Triple(it.first, it.second, label)
                }
            }
        }
        if (place != null) {
            geocodePlace(place.first + " " + place.second)?.let {
                return Triple(it.first, it.second, label)
            }
        }
        return null
    }

    /** /maps/place/<text>/ -> (name, locality text after name). */
    private fun placeNameFromUrl(url: String): Pair<String, String>? {
        val m = Regex("/maps/place/([^/]+)").find(url) ?: return null
        var text = try {
            java.net.URLDecoder.decode(m.groupValues[1].replace("+", " "), "UTF-8")
        } catch (e: Exception) { m.groupValues[1] }
        text = text.replace(Regex("^[23456789CFGHJMPQRVWX]{4,8}\\+[23456789CFGHJMPQRVWX]{2,3}\\s*"), "").trim()
        if (text.isEmpty()) return null
        val parts = text.split(" - ").map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        return parts[0] to parts.drop(1).joinToString(" ")
    }

    /** Free Photon geocode, UAE-biased. Null on any failure. */
    private fun geocodePlace(q: String): Pair<Double, Double>? {
        if (q.isBlank()) return null
        return try {
            val enc = java.net.URLEncoder.encode(q, "UTF-8")
            val conn = URL("https://photon.komoot.io/api/?limit=1&bbox=51,22.4,56.6,26.6&q=" + enc)
                .openConnection() as HttpURLConnection
            conn.connectTimeout = 5000; conn.readTimeout = 5000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Android)")
            val body = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val feats = JSONObject(body).optJSONArray("features") ?: return null
            if (feats.length() == 0) return null
            val coords = feats.getJSONObject(0).getJSONObject("geometry")
                .getJSONArray("coordinates")
            val lng = coords.getDouble(0); val lat = coords.getDouble(1)
            if (lat in -90.0..90.0 && lng in -180.0..180.0) lat to lng else null
        } catch (e: Exception) { null }
    }

    /* Open Location Code (plus code) decode. Pair resolutions
       20, 1, 0.05, 0.0025, 0.000125 degrees; grid chars after
       the 5th pair split lat by 5 and lng by 4. */
    private fun decodePlusCode(code: String): Pair<Double, Double>? {
        val alphabet = "23456789CFGHJMPQRVWX"
        val c = code.replace("+", "").uppercase()
        if (c.length < 4 || c.any { alphabet.indexOf(it) < 0 }) return null
        var lat = -90.0; var lng = -180.0; var place = 20.0; var i = 0; var last = place
        while (i + 1 < c.length && i < 10) {
            lat += alphabet.indexOf(c[i]) * place
            lng += alphabet.indexOf(c[i + 1]) * place
            last = place; place /= 20.0; i += 2
        }
        var h = last; var w = last
        while (i < c.length) {
            val v = alphabet.indexOf(c[i]); h /= 5.0; w /= 4.0
            lat += (v / 4) * h; lng += (v % 4) * w; i++
        }
        return (lat + h / 2) to (lng + w / 2)
    }

    private fun plusPrefix(lat: Double, lng: Double): String {
        val alphabet = "23456789CFGHJMPQRVWX"
        var la = lat + 90.0; var lo = lng + 180.0; var place = 20.0
        val out = StringBuilder()
        repeat(2) {
            val dLa = (la / place).toInt().coerceIn(0, 19)
            out.append(alphabet[dLa]); la -= dLa * place
            val dLo = (lo / place).toInt().coerceIn(0, 19)
            out.append(alphabet[dLo]); lo -= dLo * place
            place /= 20.0
        }
        return out.toString()
    }

    /** Short plus code + nearby reference -> exact point. Tries
     *  the reference cell and its 8 neighbours, keeps the
     *  candidate closest to the reference. */
    private fun recoverPlusCode(short: String, refLat: Double, refLng: Double): Pair<Double, Double>? {
        var best: Pair<Double, Double>? = null; var bestD = Double.MAX_VALUE
        for (dLa in listOf(-1.0, 0.0, 1.0)) for (dLo in listOf(-1.0, 0.0, 1.0)) {
            val cand = decodePlusCode(plusPrefix(refLat + dLa, refLng + dLo) + short) ?: continue
            val d = (cand.first - refLat) * (cand.first - refLat) +
                (cand.second - refLng) * (cand.second - refLng)
            if (d < bestD) { bestD = d; best = cand }
        }
        return best
    }

    /** v7.7 clipboard: Jahid copies a Maps link in WhatsApp,
     *  opens HK, the pin falls by itself. Only a NEW link (not
     *  the one already imported) triggers, once. */
    private fun checkClipboardForMapLink() {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() ?: return
            val url = extractUrlFromText(text)
            if (url == null) {
                // Clipboard moved on — copying the same map link
                // again later must import it again.
                prefs.edit().remove("hk_last_clip_link").apply()
                return
            }
            val host = try { Uri.parse(url).host } catch (e: Exception) { null }
            val isMaps = url.startsWith("geo:") || host == "maps.app.goo.gl" ||
                host == "goo.gl" || host == "share.google" ||
                host == "maps.google.com" ||
                ((host == "www.google.com" || host == "google.com") && url.contains("/maps")) ||
                (host?.contains("waze") == true)
            if (!isMaps) return
            if (prefs.getString("hk_last_clip_link", "") == url) return
            prefs.edit().putString("hk_last_clip_link", url).apply()
            handleSharedUrl(url, host)
        } catch (e: Exception) {
            // Clipboard unreadable — paste-in-search still works.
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
        sharedLocJson = "" // v8.5: consumed once, no re-hold on reload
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
        placeNameFromUrl(url)?.let { if (it.first.isNotEmpty()) return it.first }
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
            repeat(5) {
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

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_FILE_CHOOSER -> {
                val cb = fileChooserCallback; fileChooserCallback = null
                val uris = if (resultCode == Activity.RESULT_OK) {
                    WebChromeClient.FileChooserParams.parseResult(resultCode, data)
                } else null
                cb?.onReceiveValue(uris)
            }
            REQ_PHOTO_PICK -> {
                val uri = if (resultCode == Activity.RESULT_OK) data?.data else null
                if (uri == null) { pushPhotoPicked(""); return }
                Thread {
                    var out = ""
                    try {
                        contentResolver.openInputStream(uri)?.use { input ->
                            val bmp = BitmapFactory.decodeStream(input)
                            if (bmp != null) {
                                val maxSide = 512
                                val scale = minOf(1f, maxSide.toFloat() / maxOf(bmp.width, bmp.height))
                                val scaled = if (scale < 1f) Bitmap.createScaledBitmap(
                                    bmp, (bmp.width * scale).toInt().coerceAtLeast(1),
                                    (bmp.height * scale).toInt().coerceAtLeast(1), true) else bmp
                                val baos = ByteArrayOutputStream()
                                scaled.compress(Bitmap.CompressFormat.JPEG, 85, baos)
                                out = "data:image/jpeg;base64," +
                                    Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                            }
                        }
                    } catch (e: Exception) { Log.e(TAG, "photo pick failed", e) }
                    pushPhotoPicked(out)
                }.start()
            }
        }
    }

    private fun pushPhotoPicked(dataUri: String) {
        if (!::webView.isInitialized) return
        runOnUiThread {
            if (!isFinishing && !isDestroyed) webView.evaluateJavascript(
                "if(window.HKOnPhotoPicked){window.HKOnPhotoPicked(" +
                    JSONObject.quote(dataUri) + ");}", null)
        }
    }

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
            REQ_SMS -> pushSosPermission()
            REQ_VOICE_MIC -> {
                // Granted from the More toggle: start listening now
                // and let the page re-render its settings card.
                if (granted) startVoiceSos()
                pushSosPermission()
            }
            REQ_BANG_MIC -> {
                if (granted) startTrackingService()
                pushSosPermission()
            }
        }
    }

    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    override fun onPause() {
        super.onPause()
        // Going to recents/WhatsApp must NOT stop location:
        // (re)start foreground tracking + watchdog, never stop it.
        startTrackingService()
    }

    override fun onResume() {
        super.onResume()
        // v4.3: re-assert keep-screen-on every return to the app
        // (Live OFF = off duty, let the phone sleep normally).
        if (Identity.liveOn(this)) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // v3.2: returning from App info / restricted-settings — let the
        // page re-render the SMS permission state right away.
        pushSosPermission()
        checkClipboardForMapLink()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Clipboard is only readable with window focus (Android 10+).
        if (hasFocus) checkClipboardForMapLink()
    }

    override fun onDestroy() {
        try { unregisterReceiver(smsSentReceiver) } catch (e: Exception) { }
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
        stopVoiceSos()
        try { voiceRecognizer?.destroy() } catch (e: Exception) { }
        voiceRecognizer = null
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        private const val REQ_TRACKING_FINE = 1002
        private const val REQ_BACKGROUND = 1003
        private const val REQ_NOTIFICATIONS = 1004
        private const val REQ_SMS = 1005
        private const val REQ_VOICE_MIC = 1006
        private const val REQ_BANG_MIC = 1007
        private const val REQ_FILE_CHOOSER = 1008
        private const val REQ_PHOTO_PICK = 1009

        const val EXTRA_SOS = "hk_sos_trigger"

        // v3.2 SMS sent-result broadcast.
        private const val TAG = "HKCosmetics"
        private const val ACTION_SMS_SENT = "com.hongkongcosmetics.delivery.SMS_SENT"
        private const val EXTRA_SMS_ID = "hk_sms_id"
        private const val EXTRA_SMS_PART = "hk_sms_part"

        private var activeActivity: WeakReference<MainActivity>? = null

        /** Impact/bang fired in the service: wake the page if alive. */
        fun pushSosTrigger(json: String) {
            val activity = activeActivity?.get() ?: return
            if (activity.pageLoaded) activity.pushSosToPage(json)
        }
    }
}
