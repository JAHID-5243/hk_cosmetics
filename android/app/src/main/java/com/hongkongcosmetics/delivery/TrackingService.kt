package com.hongkongcosmetics.delivery

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The always-on fleet tracking service — the heart of this app.
 *
 * Started the moment a person logs in (setup) and never stopped for
 * duty purposes: there is no pause and no off switch (GM
 * requirement). It runs as a persistent foreground service with an
 * honest notification ("HK Cosmetics — location tracking is ON"), is
 * restarted after a reboot by [BootReceiver], and is revived by
 * [TrackingWatchdog] if the phone's battery management kills it. The
 * honest limits are the same as every GPS tracker app: it stops only
 * when the phone is off, mobile data is off (writes queue and fail
 * silently until data returns), location permission is revoked, or
 * the app is force-stopped from Android settings.
 *
 * On its own GPS fixes (never through the WebView — the page may be
 * closed or destroyed) it writes:
 *  - fleet/<personId>: {id, name, phone, role, lat, lng, speedKmh,
 *    moving, battery, ts, online:true, delivering, nextName,
 *    remaining, deliveredToday, pinnedToday, liveLinks, day} — about
 *    every 12 s or 25 m, plus a 60 s heartbeat re-write of the last
 *    fix so the GM panel's "connected" state stays truthful while
 *    the person stands still. liveLinks (v1.2) lists the person's
 *    currently active customer live tokens ([{token, kind, label}]
 *    from the page's fleet state) so the GM panel can find and show
 *    each link's chat thread.
 *  - live/<token> customer nodes via [LiveShare] while a delivery
 *    run shares them (throttled to ≥8 s or ≥20 m).
 */
class TrackingService : Service(), LocationListener {

    private var locationManager: LocationManager? = null
    private var lastFix: Location? = null

    private var lastFleetWriteMs = 0L
    private var lastFleetWriteLoc: Location? = null
    private var lastLiveWriteMs = 0L
    private var lastLiveWriteLoc: Location? = null

    private val heartbeatHandler = Handler(Looper.getMainLooper())
    private val heartbeat = object : Runnable {
        override fun run() {
            // Re-write the last known fix so "connected now" on the
            // panel stays true even when the person has not moved.
            val fix = lastFix
            if (fix != null) writeFleet(fix, force = true)
            heartbeatHandler.postDelayed(this, HEARTBEAT_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (!Identity.exists(this)) {
            // No login on this phone — tracking must not run.
            stopSelf()
            return
        }
        running = true
        startForegroundWithNotification()
        startListening()
        heartbeatHandler.postDelayed(heartbeat, HEARTBEAT_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Identity.exists(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        heartbeatHandler.removeCallbacks(heartbeat)
        try {
            locationManager?.removeUpdates(this)
        } catch (e: Exception) {
            // ignore
        }
        locationManager = null
        running = false
        super.onDestroy()
    }

    /**
     * If the user swipes the app away, re-arm the watchdog — its next
     * firing restarts this service, so tracking survives instead of
     * silently staying off.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (Identity.exists(this)) {
            TrackingWatchdog.schedule(this)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ------------------------------------------------------------------
    // Foreground notification (honest: the person can see he is tracked)
    // ------------------------------------------------------------------

    private fun startForegroundWithNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Location tracking",
                NotificationManager.IMPORTANCE_LOW
            )
            channel.description = "Shown while your live location is shared with the company panel"
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder: Notification.Builder =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }

        val notification: Notification = builder
            .setContentTitle("HK Cosmetics")
            .setContentText("Location tracking is ON — the company panel can see this phone")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    // ------------------------------------------------------------------
    // Location listening + writes
    // ------------------------------------------------------------------

    private fun startListening() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            // Permission was revoked while tracking was meant to run.
            stopSelf()
            return
        }
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        locationManager = lm
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, MIN_TIME_MS, MIN_DISTANCE_M, this)
        } catch (e: Exception) {
            // GPS provider may be unavailable; network provider below may still work.
        }
        try {
            lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, MIN_TIME_MS, MIN_DISTANCE_M, this)
        } catch (e: Exception) {
            // ignore
        }
        // Seed with the last known fix so the panel sees the phone at
        // once instead of waiting for the first fresh fix.
        try {
            val last = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            if (last != null) {
                lastFix = last
                writeFleet(last, force = true)
            }
        } catch (e: Exception) {
            // ignore
        }
    }

    override fun onLocationChanged(location: Location) {
        lastFix = location
        writeFleet(location, force = false)
        maybeWriteLive(location)
    }

    override fun onProviderEnabled(provider: String) {
        // Nothing special: fixes resume on their own.
    }

    override fun onProviderDisabled(provider: String) {
        // Nothing special: the other provider may still deliver fixes.
    }

    private fun speedKmhOf(location: Location): Int? {
        if (!location.hasSpeed()) return null
        return Math.round(location.speed * 3.6f)
    }

    /** Fleet write cadence: ≥12 s apart or ≥25 m moved (heartbeat forces). */
    private fun writeFleet(location: Location, force: Boolean) {
        val now = System.currentTimeMillis()
        val lastLoc = lastFleetWriteLoc
        if (!force && lastLoc != null &&
            now - lastFleetWriteMs < FLEET_WRITE_MIN_INTERVAL_MS &&
            lastLoc.distanceTo(location) < FLEET_WRITE_MIN_MOVE_M
        ) {
            return
        }
        val identity = Identity.identity(this) ?: return
        lastFleetWriteMs = now
        lastFleetWriteLoc = Location(location)

        val state = Identity.fleetState(this)
        val kmh = speedKmhOf(location)
        val node = JSONObject()
        node.put("id", identity.optString("personId"))
        node.put("name", identity.optString("name"))
        node.put("phone", identity.optString("phone"))
        node.put("role", identity.optString("role", "driver"))
        node.put("lat", location.latitude)
        node.put("lng", location.longitude)
        node.put("speedKmh", kmh ?: JSONObject.NULL)
        node.put("moving", location.hasSpeed() && location.speed >= MOVING_SPEED_MS)
        val battery = Identity.batteryPercent(this)
        node.put("battery", if (battery >= 0) battery else JSONObject.NULL)
        node.put("ts", now)
        node.put("online", true)
        node.put("delivering", state.optBoolean("delivering", false))
        node.put("nextName", state.optString("nextName", ""))
        node.put("remaining", state.optInt("remaining", 0))
        node.put("deliveredToday", state.optInt("deliveredToday", 0))
        node.put("pinnedToday", state.optInt("pinnedToday", 0))
        node.put("liveLinks", state.optJSONArray("liveLinks") ?: JSONArray())
        node.put("day", SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(now)))
        FbClient.put("fleet/" + identity.optString("personId"), node)
    }

    /** Customer live-link writes: ≥8 s apart or ≥20 m moved, targets only. */
    private fun maybeWriteLive(location: Location) {
        if (!LiveShare.hasTargets(this)) return
        val now = System.currentTimeMillis()
        val lastLoc = lastLiveWriteLoc
        val due = lastLoc == null ||
            now - lastLiveWriteMs >= LIVE_WRITE_MIN_INTERVAL_MS ||
            lastLoc.distanceTo(location) >= LIVE_WRITE_MIN_MOVE_M
        if (!due) return
        lastLiveWriteMs = now
        lastLiveWriteLoc = Location(location)
        LiveShare.writeAll(this, location.latitude, location.longitude, speedKmhOf(location))
    }

    companion object {
        private const val CHANNEL_ID = "hk_tracking"
        private const val NOTIFICATION_ID = 3001

        private const val MIN_TIME_MS = 5_000L           // ask for a fix every ~5 s
        private const val MIN_DISTANCE_M = 10f           // or 10 m moved
        private const val MOVING_SPEED_MS = 1.0f         // ~3.6 km/h counts as moving
        private const val FLEET_WRITE_MIN_INTERVAL_MS = 12_000L
        private const val FLEET_WRITE_MIN_MOVE_M = 25f
        private const val HEARTBEAT_MS = 60_000L
        private const val LIVE_WRITE_MIN_INTERVAL_MS = 8_000L
        private const val LIVE_WRITE_MIN_MOVE_M = 20f

        @Volatile
        var running: Boolean = false
            private set

        fun isRunning(): Boolean = running

        fun start(context: Context) {
            val intent = Intent(context, TrackingService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, TrackingService::class.java))
        }
    }
}
