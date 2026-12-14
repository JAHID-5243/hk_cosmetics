package com.hongkongcosmetics.delivery

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import org.json.JSONObject
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Accident Alert — the native ears/feelers (Jahid's design).
 *
 * Two automatic triggers, OR logic (either one alone starts the
 * page's 60-second "Are you OK?" countdown):
 *  1. IMPACT: accelerometer spike >= [IMPACT_G] g while driving
 *     (recent GPS speed or an active delivery run), felt by
 *     TrackingService's sensor listener.
 *  2. BANG: an EXTREME loud transient heard by the mic — peak
 *     amplitude near clipping. The threshold is deliberately
 *     HIGH: a normal door slam / horn / road noise must stay
 *     below it; only a shocking accident bang crosses it, so the
 *     driver does not need to speak. Jahid's scale (v3.7):
 *     bang ~500 (near-max only), loud shout ~50, voice phrase
 *     ~10 (phrase stays sensitive, in MainActivity).
 *     Sensitivity: "low" (DEFAULT, bang peak >= 0.99 of full
 *     scale, about -0.1 dBFS, sustained + high RMS) or
 *     "medium" (peak >= 0.97, about -0.3 dBFS). A separate
 *     shout tier needs peak >= 0.92 AND RMS >= 0.40 sustained
 *     ~1 s. Door slam / horn / talking must not trigger.
 *     Phone mics vary a lot, so the page shows a LIVE sound
 *     meter (More + test mode) with the red alert line for
 *     calibration: slam the door, it must stay below the line.
 * The third trigger, the voice phrase "Accident, help me, help
 * me", lives in MainActivity's SpeechRecognizer.
 *
 * On a trigger this object stores a pending flag (so a closed
 * page still opens the countdown on next launch), vibrates, and
 * posts a high-priority full-screen notification that opens the
 * app; if the activity is alive it also pushes straight into
 * the page. A 5-minute cooldown stops repeat triggers.
 *
 * Honest limits: mic monitoring needs RECORD_AUDIO permission
 * and runs while the tracking foreground service runs (the
 * driver turns it on in More; it also auto-starts on a delivery
 * run when permission was already granted). While Voice SOS
 * listening is active the recognizer owns the mic, so bang
 * monitoring pauses (one mic, one listener). Sound level is
 * peak dBFS, not a calibrated SPL meter — thresholds are
 * relative to each phone's mic.
 */
object AccidentMonitor {

    const val IMPACT_G = 4.5f
    private const val COOLDOWN_MS = 300_000L
    private const val CHANNEL_ID = "hk_accident_alert"
    private const val NOTIFICATION_ID = 3002

    private const val KEY_BANG_ON = "bang_monitor_on"
    private const val KEY_BANG_SENS = "bang_sensitivity_v2" // v3.7: old medium/high reset to Low
    private const val KEY_VOICE_ACTIVE = "voice_sos_active"
    private const val KEY_PENDING = "pending_sos_json"
    private const val KEY_LAST_TRIGGER = "sos_last_trigger_ms"

    @Volatile var lastPeakDb: Double = -60.0
        private set
    @Volatile var holdPeakDb: Double = -60.0
        private set
    @Volatile var monitoring: Boolean = false
        private set

    private var soundThread: Thread? = null
    @Volatile private var soundWanted = false

    private fun prefs(context: Context) =
        context.getSharedPreferences(Identity.PREFS_NAME, Context.MODE_PRIVATE)

    fun bangEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_BANG_ON, false)

    fun setBangEnabled(context: Context, on: Boolean, sensitivity: String) {
        prefs(context).edit()
            .putBoolean(KEY_BANG_ON, on)
            .putString(KEY_BANG_SENS, if (sensitivity == "medium") "medium" else "low")
            .apply()
    }

    fun sensitivity(context: Context): String =
        if (prefs(context).getString(KEY_BANG_SENS, "low") == "medium") "medium" else "low"

    /** Bang peak trigger, 0..1 full scale: near clipping only. */
    fun bangThresholdPeak(context: Context): Double =
        if (sensitivity(context) == "medium") 0.97 else 0.99

    /** Bang must also sustain: RMS floor rejects clicks/slams. */
    fun bangThresholdRms(context: Context): Double =
        if (sensitivity(context) == "medium") 0.45 else 0.55

    fun bangThresholdDb(context: Context): Double =
        20.0 * log10(bangThresholdPeak(context))

    fun setVoiceActive(context: Context, active: Boolean) {
        prefs(context).edit().putBoolean(KEY_VOICE_ACTIVE, active).apply()
    }

    fun voiceActive(context: Context): Boolean =
        prefs(context).getBoolean(KEY_VOICE_ACTIVE, false)

    fun pendingJson(context: Context): String =
        prefs(context).getString(KEY_PENDING, "") ?: ""

    fun clearPending(context: Context) {
        prefs(context).edit().remove(KEY_PENDING).apply()
    }

    fun soundLevelJson(context: Context): String {
        val o = JSONObject()
        o.put("peakDb", lastPeakDb)
        o.put("holdDb", holdPeakDb)
        o.put("monitoring", monitoring)
        o.put("thresholdDb", bangThresholdDb(context))
        return o.toString()
    }

    fun resetHold() {
        holdPeakDb = -60.0
    }

    /**
     * A trigger fired (impact or bang). Stores the pending flag,
     * vibrates, and wakes the app. Returns false inside the
     * cooldown (a second spike from the same crash, bouncing
     * phone, etc. must not restart the countdown).
     */
    fun trigger(context: Context, source: String, lat: Double?, lng: Double?): Boolean {
        val now = System.currentTimeMillis()
        val last = prefs(context).getLong(KEY_LAST_TRIGGER, 0L)
        if (now - last < COOLDOWN_MS) return false
        prefs(context).edit().putLong(KEY_LAST_TRIGGER, now).apply()

        val o = JSONObject()
        o.put("source", source)
        o.put("ts", now)
        if (lat != null) o.put("lat", lat)
        if (lng != null) o.put("lng", lng)
        prefs(context).edit().putString(KEY_PENDING, o.toString()).apply()

        try {
            val vib = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib?.vibrate(
                    VibrationEffect.createWaveform(
                        longArrayOf(0, 500, 200, 500, 200, 900), -1
                    )
                )
            } else {
                @Suppress("DEPRECATION")
                vib?.vibrate(longArrayOf(0, 500, 200, 500, 200, 900), -1)
            }
        } catch (e: Exception) {
            // No vibrator — the alarm screen still shows.
        }

        // If the activity is alive, push straight into the page.
        MainActivity.pushSosTrigger(o.toString())

        // High-priority full-screen notification: wakes the phone
        // and opens the app over the lock screen where Android
        // allows it; otherwise it is a heads-up alert. Tapping it
        // opens the app and the page picks up the pending flag.
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID, "Accident alert", NotificationManager.IMPORTANCE_HIGH
                )
                channel.description = "Shown when a possible accident is detected"
                nm.createNotificationChannel(channel)
            }
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(MainActivity.EXTRA_SOS, o.toString())
            }
            val pending = PendingIntent.getActivity(
                context, 7, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val builder: Notification.Builder =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    Notification.Builder(context, CHANNEL_ID)
                } else {
                    @Suppress("DEPRECATION")
                    Notification.Builder(context)
                }
            val notification = builder
                .setContentTitle("🆘 Are you OK?")
                .setContentText("Possible accident detected — open the app and tap \"I am OK\" if you are fine.")
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentIntent(pending)
                .setFullScreenIntent(pending, true)
                .setCategory(Notification.CATEGORY_ALARM)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            // Notification refused — pending flag + vibration remain.
        }
        return true
    }

    /**
     * Start the mic level thread (idempotent). The caller
     * (TrackingService) checks RECORD_AUDIO permission and the
     * driving gate before calling [onBang] through [gate].
     * [gate] returns true only while driving/delivering, so a
     * loud bang at home never alerts the company.
     */
    fun startSoundMonitor(
        context: Context,
        gate: () -> Boolean,
        position: () -> Pair<Double?, Double?>
    ) {
        if (soundThread != null) return
        soundWanted = true
        val appContext = context.applicationContext
        soundThread = Thread {
            var record: AudioRecord? = null
            try {
                val sampleRate = 16000
                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBuf <= 0) return@Thread
                record = AudioRecord(
                    MediaRecorder.AudioSource.MIC, sampleRate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, sampleRate / 2)
                )
                if (record.state != AudioRecord.STATE_INITIALIZED) return@Thread
                record.startRecording()
                monitoring = true
                val buf = ShortArray(1024)
                var hotBuffers = 0
                var hotSince = 0L
                var shoutBuffers = 0
                var shoutSince = 0L
                while (soundWanted) {
                    // Voice SOS owns the mic while listening.
                    if (voiceActive(appContext) || !bangEnabled(appContext)) {
                        lastPeakDb = -60.0
                        Thread.sleep(400)
                        continue
                    }
                    val read = record.read(buf, 0, buf.size)
                    if (read <= 0) {
                        Thread.sleep(60)
                        continue
                    }
                    var peak = 0
                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val v = kotlin.math.abs(buf[i].toInt())
                        if (v > peak) peak = v
                        val n = buf[i] / 32768.0
                        sumSq += n * n
                    }
                    val peakNorm = peak / 32768.0
                    val rmsNorm = sqrt(sumSq / read)
                    val db = if (peakNorm > 0) 20.0 * log10(peakNorm) else -60.0
                    lastPeakDb = maxOf(-60.0, db)
                    if (lastPeakDb > holdPeakDb) holdPeakDb = lastPeakDb

                    // v3.7 Jahid scale — bang ~500: near-max peak
                    // AND high RMS sustained >= 6 buffers (~384 ms
                    // at 1024/16kHz) within 700 ms, driving only
                    // (gate = recent speed). Door slam = short
                    // peak, low/decaying RMS -> rejected. Horn /
                    // talking / music peaks stay below 0.99.
                    // Shout ~50: peak >= 0.92 AND RMS >= 0.40
                    // sustained >= 16 buffers (~1 s) — only a very
                    // loud sustained shout, not normal talking.
                    val now = System.currentTimeMillis()
                    if (peakNorm >= bangThresholdPeak(appContext) &&
                        rmsNorm >= bangThresholdRms(appContext)
                    ) {
                        if (hotBuffers == 0) hotSince = now
                        hotBuffers++
                        if (hotBuffers >= 6 && now - hotSince <= 700 && gate()) {
                            val (lat, lng) = position()
                            trigger(appContext, "bang", lat, lng)
                            hotBuffers = 0; shoutBuffers = 0
                        }
                    } else if (now - hotSince > 700) {
                        hotBuffers = 0
                    }
                    if (peakNorm >= 0.92 && rmsNorm >= 0.40) {
                        if (shoutBuffers == 0) shoutSince = now
                        shoutBuffers++
                        if (shoutBuffers >= 16 && now - shoutSince <= 1400 && gate()) {
                            val (lat, lng) = position()
                            trigger(appContext, "bang", lat, lng)
                            shoutBuffers = 0; hotBuffers = 0
                        }
                    } else if (now - shoutSince > 1400) {
                        shoutBuffers = 0
                    }
                }
            } catch (e: Exception) {
                // Mic unavailable / permission revoked: monitoring
                // stops quietly; impact + voice + manual SOS remain.
            } finally {
                monitoring = false
                lastPeakDb = -60.0
                try { record?.stop() } catch (e: Exception) { }
                try { record?.release() } catch (e: Exception) { }
                soundThread = null
            }
        }.apply { isDaemon = true; start() }
    }

    fun stopSoundMonitor() {
        soundWanted = false
    }

    /** Accelerometer magnitude in g (9.81 m/s² = 1 g). */
    fun gForce(x: Float, y: Float, z: Float): Float =
        sqrt(x * x + y * y + z * z) / 9.81f
}
