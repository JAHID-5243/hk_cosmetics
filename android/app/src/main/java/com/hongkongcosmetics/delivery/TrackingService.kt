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
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * The always-on fleet tracking service — the heart of this app.
 *
 * Started the moment a person logs in (setup). Since v3.1 the
 * driver has a Live ON/OFF switch (default ON): OFF stops fleet
 * and customer-link position publishing (one final offline fleet
 * write + stopped customer nodes), but this service keeps running
 * so Accident Alert impact/bang monitoring and its GPS position
 * keep working off duty. It runs as a persistent foreground
 * service with an honest notification (tracking ON, or Live OFF —
 * accident alert only), is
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
 *    every 12 s or 25 m while idle, every 5 s or 15 m while customer
 *    live links are active (v1.4), plus a 60 s heartbeat re-write of
 *    the last fix so the GM panel's "connected" state stays truthful
 *    while the person stands still. liveLinks (v1.2) lists the person's
 *    currently active customer live tokens ([{token, kind, label}]
 *    from the page's fleet state) so the GM panel can find and show
 *    each link's chat thread.
 *  - live/<token> customer nodes via [LiveShare] while a delivery
 *    run shares them (throttled to ≥4 s or ≥10 m since v1.4 — at
 *    highway speed the old ≥8 s/20 m cadence left the customer's
 *    truck visibly behind the real vehicle).
 *
 * v1.4 lag fix: while live targets exist the GPS request itself
 * tightens (2 s / 5 m instead of 5 s / 10 m), and fixes older than
 * the last accepted fix (a stale network-provider fix arriving after
 * a fresh GPS fix) are ignored so the published position never jumps
 * backwards.
 */
class TrackingService : Service(), LocationListener, SensorEventListener {

    private var locationManager: LocationManager? = null
    private var lastFix: Location? = null

    private var lastFleetWriteMs = 0L
    private var lastFleetWriteLoc: Location? = null
    private var lastPhotoSig: String? = null // v10.4 data: photo sent once, PATCH omit keeps it
    private var lastPhotoAt: Long = 0 // v10.9: re-send every 10min so panel photo heals if node was recreated
    private var lastLiveWriteMs = 0L
    private var lastLiveWriteLoc: Location? = null
    private var fastMode = false
    // v3.5 battery/data: adaptive location mode.
    // active=moving+customer links, wait=stopped+links,
    // cruise=moving no links, idle=stopped, off=Live OFF.
    private var locMode = ""
    private var lastMovingMs = 0L
    // v4.5: foreground notification is silent and rebuilt only
    // when Live ON/OFF state actually changes. Repeated service
    // starts reuse the cached notification (onlyAlertOnce), so
    // HONOR does not dong-dong on every refresh/watchdog start.
    private var notificationLiveOn: Boolean? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeLockUntilMs = 0L // v9.8 heat
    private var cachedNotification: Notification? = null

    private val heartbeatHandler = Handler(Looper.getMainLooper())
    private val heartbeat = object : Runnable {
        override fun run() {
            // Re-write the last known fix so "connected now" on the
            // panel stays true even when the person has not moved.
            applyLocationMode()
            // v9.8 heat: renew wake lock only while moving or customer links live; parked/idle lets it expire
            if (Identity.liveOn(this@TrackingService) && (System.currentTimeMillis() - lastMovingMs < 90_000 || LiveShare.hasTargets(this@TrackingService))) acquireWakeLock()
            // v3.1: Live OFF publishes nothing (accident monitors
            // are independent and keep running).
            val fix = if (Identity.liveOn(this@TrackingService)) lastFix else null
            // v3.5: heartbeat write only when due for the mode
            // (idle 4 min instead of every 60 s); panel connected
            // window widened to match.
            val hbDue = System.currentTimeMillis() - lastFleetWriteMs >= heartbeatIntervalMs()
            // v8.5: kick even with NO fix yet — a service that never
            // got its first fix must revive itself, not sit stuck.
            if (Identity.liveOn(this@TrackingService) &&
                (fix == null || System.currentTimeMillis() - fix.time > 45_000)) kickLocation()
            if (Identity.liveOn(this@TrackingService) && fix == null) writeOnlineNoFix() // v10.10 panel ONLINE before first fix
            if (fix != null && hbDue) {
                writeFleet(fix, force = true)
                // v1.5: customer live nodes get the heartbeat too —
                // before, only fleet was re-written, so if GPS fixes
                // paused (stationary at a delivery, HONOR throttling)
                // the customer page froze on an ever-older node. The
                // fix timestamp travels with it (fixTs), so the
                // viewer can still tell fresh from stale honestly;
                // an old fix reports speed 0, never a stale speed.
                if (LiveShare.hasTargets(this@TrackingService)) {
                    val ageMs = System.currentTimeMillis() - fix.time
                    val kmh = if (ageMs > 60_000) 0 else speedKmhOf(fix)
                    LiveShare.writeAll(
                        this@TrackingService, fix.latitude, fix.longitude, kmh, fix.time, headingOf(fix)
                    )
                    lastLiveWriteMs = System.currentTimeMillis()
                    lastLiveWriteLoc = Location(fix)
                }
                // v1.5: if no fresh fix for over 2 minutes while live
                // links are active, kick the provider — re-register
                // updates and take the freshest last-known fix. Some
                // phones silently stop delivering fixes to a
                // backgrounded service; this revives the stream
                // without needing the app opened.
                if (System.currentTimeMillis() - fix.time > 90_000) {
                    kickLocation() // stale fix in background: revive GPS stream
                }
            }
            heartbeatHandler.postDelayed(this, HEARTBEAT_MS)
        }
    }

    // v10.10: approximate (COARSE) permission is enough to show the
    // driver's own country/area and keep him ONLINE on the panel.
    // Before, choosing "Approximate" killed tracking silently:
    // Bangladesh phone showed Dubai default, panel offline only.
    private fun hasLocPerm(): Boolean =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    // v10.10: every enabled provider (gps/network/fused/passive...).
    // Passive delivers fixes other apps already got - indoors in
    // Bangladesh that is often the only fast place.
    private fun allProviders(lm: LocationManager): List<String> {
        val out = mutableListOf<String>()
        try { for (p in lm.getProviders(true)) if (!out.contains(p)) out.add(p) } catch (e: Exception) { }
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER))
            if (!out.contains(p)) out.add(p)
        if (Build.VERSION.SDK_INT >= 31 && !out.contains(LocationManager.FUSED_PROVIDER)) out.add(LocationManager.FUSED_PROVIDER)
        return out
    }

    // v10.10: ONLINE on the panel even before the first GPS fix.
    // No lat/lng keys: PATCH preserves any known place, never
    // invents Dubai. Server timestamp: a wrong phone clock can
    // no longer make an online driver look offline.
    private var lastOnlineNoFixMs = 0L
    private fun writeOnlineNoFix() {
        if (!Identity.liveOn(this)) return
        val now = System.currentTimeMillis()
        if (now - lastOnlineNoFixMs < 45_000) return
        val identity = Identity.identity(this) ?: return
        lastOnlineNoFixMs = now
        val node = JSONObject()
        node.put("id", identity.optString("personId"))
        node.put("name", identity.optString("name"))
        node.put("phone", identity.optString("phone"))
        node.put("role", identity.optString("role", "driver"))
        node.put("carNumber", if (identity.optString("carNumber").isEmpty()) JSONObject.NULL else identity.optString("carNumber"))
        node.put("speedKmh", 0)
        node.put("moving", false)
        val battery = Identity.batteryPercent(this)
        node.put("battery", if (battery >= 0) battery else JSONObject.NULL)
        node.put("ts", JSONObject().put(".sv", "timestamp"))
        node.put("online", true)
        node.put("liveOn", true)
        node.put("day", SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(now)))
        FbClient.patch("fleet/" + identity.optString("personId"), node)
    }

    // v10.8: freshest last-known across providers — a stale GPS-provider
    // place (old Dubai) must never beat a fresh network place
    // (Bangladesh), and vice versa.
    private fun freshestLastKnown(lm: LocationManager): Location? {
        var best: Location? = null
        for (provider in allProviders(lm)) { // v10.10 all providers
            try {
                val loc = lm.getLastKnownLocation(provider) ?: continue
                if (best == null || loc.time > best!!.time) best = loc
            } catch (e: Exception) { }
        }
        return best
    }

    // v10.8: actively ask every provider for a CURRENT fix (any
    // country). Indoors/low-end phones may never deliver a passive
    // GPS fix; network/fused current location lands fast, then the
    // normal watch refines it. Result goes through the same
    // onLocationChanged jump filter + fleet write.
    private fun requestCurrentFix(lm: LocationManager) {
        if (Build.VERSION.SDK_INT < 30) return
        for (provider in allProviders(lm)) { // v10.10
            try {
                lm.getCurrentLocation(provider, null, Executors.newSingleThreadExecutor()) { loc ->
                    if (loc != null) Handler(Looper.getMainLooper()).post { onLocationChanged(loc) }
                }
            } catch (e: Exception) { }
        }
    }

    /** Re-register location updates + adopt any fresher last-known fix. */
    private fun kickLocation() {
        val lm = locationManager ?: return
        if (!hasLocPerm()) return // v10.10 approximate location also works
        try {
            lm.removeUpdates(this)
        } catch (e: Exception) {
            // ignore
        }
        requestUpdates(lm)
        requestCurrentFix(lm) // v10.8 real place now, any country
        try {
            val last = freshestLastKnown(lm)
            if (last != null && System.currentTimeMillis() - last.time < 21_600_000 && // v10.10 seed own place up to 6h
                (lastFix == null || last.time > lastFix!!.time)) { // v8.6: stale last-known never published as live
                lastFix = last
                writeFleet(last, force = true)
                maybeWriteLive(last)
            }
        } catch (e: Exception) {
            // ignore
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
        acquireWakeLock()
        startForegroundWithNotification(force = true)
        startListening()
        startAccidentMonitors()
        heartbeatHandler.postDelayed(heartbeat, HEARTBEAT_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Identity.exists(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        // v3.1: Live toggled in the page — refresh the honest
        // notification text; turning ON republishes at once.
        acquireWakeLock()
        if (intent?.action == ACTION_REFRESH) {
            try { startForegroundWithNotification() } catch (e: Exception) { }
            if (Identity.liveOn(this)) {
                val fix = lastFix
                if (fix != null) { writeFleet(fix, force = true); maybeWriteLive(fix) } else writeOnlineNoFix() // v10.10
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        // v1.5: if we are being torn down while tracking is wanted
        // (battery killer, update), arm the watchdog so publishing
        // revives on its own instead of waiting for an app open.
        if (Identity.exists(this)) {
            try {
                TrackingWatchdog.schedule(this)
            } catch (e: Exception) {
                // ignore
            }
        }
        releaseWakeLock()
        heartbeatHandler.removeCallbacks(heartbeat)
        try {
            (getSystemService(Context.SENSOR_SERVICE) as? SensorManager)
                ?.unregisterListener(this)
        } catch (e: Exception) {
            // ignore
        }
        AccidentMonitor.stopSoundMonitor()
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
        // Swiped to recents/WhatsApp: location must CONTINUE.
        // Restart ourselves at once + watchdog backup.
        if (Identity.exists(this)) {
            try { start(this) } catch (e: Exception) { }
            TrackingWatchdog.schedule(this)
        }
    }

    /* Partial wake lock while Live ON so HONOR CPU sleep does not
       freeze GPS callbacks/heartbeat when WhatsApp is in front or
       screen is off. Released on Live OFF / destroy. */
    private fun acquireWakeLock() {
        try {
            if (!Identity.liveOn(this)) { releaseWakeLock(); return }
            if (wakeLock?.isHeld == true && System.currentTimeMillis() < wakeLockUntilMs - 120_000) return
            try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (e: Exception) { }
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HKCosmetics:Tracking").apply {
                setReferenceCounted(false); acquire(15 * 60 * 1000L); wakeLockUntilMs = System.currentTimeMillis() + 15 * 60 * 1000L // v9.8 heat: no 12h partial wake lock
            }
        } catch (e: Exception) { }
    }
    private fun releaseWakeLock() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (e: Exception) { }
        wakeLock = null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ------------------------------------------------------------------
    // Foreground notification (honest: the person can see he is tracked)
    // ------------------------------------------------------------------

    private fun startForegroundWithNotification(force: Boolean = false) {
        val liveOn = Identity.liveOn(this)
        val cached = cachedNotification
        val notification: Notification
        if (cached != null && notificationLiveOn == liveOn) {
            // v4.6: same state on a refresh start — do not even
            // call startForeground again. Re-posting the FGS
            // notification is what HONOR turned into a dong.
            if (!force) return
            notification = cached
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                // New silent channel id: an existing channel's
                // sound/importance cannot be lowered by the app,
                // so v4.5 moves to a fresh LOW/no-sound channel
                // and deletes the old donging one.
                try { nm.deleteNotificationChannel(OLD_CHANNEL_ID) } catch (e: Exception) { }
                try { nm.deleteNotificationChannel(OLD_CHANNEL_ID_V45) } catch (e: Exception) { }
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Location tracking",
                    NotificationManager.IMPORTANCE_MIN
                )
                channel.description = "Shown while your live location is shared with the company panel"
                channel.setSound(null, null)
                channel.enableVibration(false)
                channel.enableLights(false)
                channel.setShowBadge(false)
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

            builder
                .setContentTitle("HK Cosmetics")
                .setContentText(
                    if (liveOn)
                        "Location tracking is ON — the company panel can see this phone"
                    else
                        "Live is OFF — nobody can see your location. Accident Alert still works"
                )
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentIntent(openIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setDefaults(0)
                .setSound(null)
                .setVibrate(null)
            notification = builder.build()
            cachedNotification = notification
            notificationLiveOn = liveOn
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Accident bang listening needs the microphone FGS type
            // on Android 14+; only claim it when permission is
            // granted and the driver turned bang listening on —
            // claiming it without permission would crash the start.
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            if (Build.VERSION.SDK_INT >= 34 &&
                AccidentMonitor.bangEnabled(this) &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            startForeground(NOTIFICATION_ID, notification, types)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    // ------------------------------------------------------------------
    // Location listening + writes
    // ------------------------------------------------------------------

    private fun startListening() {
        if (!hasLocPerm()) { // v10.10: FINE or COARSE (approximate)
            stopSelf()
            return
        }
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        locationManager = lm
        locMode = desiredMode()
        fastMode = locMode == "active"
        requestUpdates(lm)
        writeOnlineNoFix() // v10.10 panel ONLINE at once, place follows
        // Seed with the last known fix so the panel sees the phone at
        // once instead of waiting for the first fresh fix.
        requestCurrentFix(lm) // v10.8
        try {
            val last = freshestLastKnown(lm)
            if (last != null && System.currentTimeMillis() - last.time < 21_600_000) { // v10.10 seed own-country place up to 6h; fresh fix replaces it
                lastFix = last
                writeFleet(last, force = true)
                // v1.5: seed the customer nodes too — after an update
                // or reboot the customer page moves again at once,
                // not only after the next fresh GPS fix.
                maybeWriteLive(last)
            }
        } catch (e: Exception) {
            // ignore
        }
    }

    private fun desiredMode(): String {
        if (!Identity.liveOn(this)) return "off"
        val moving = System.currentTimeMillis() - lastMovingMs < 90_000
        val targets = LiveShare.hasTargets(this)
        return when {
            targets && moving -> "active"
            targets -> "wait"
            moving -> "cruise"
            else -> "idle"
        }
    }
    private fun heartbeatIntervalMs(): Long = HEARTBEAT_MS // 60s always: panel/customer never stale minutes
    private fun requestUpdates(lm: LocationManager) {
        // v3.5: GPS+network both at 5 s all day was the main drain.
        // Moving modes use GPS only; stopped modes sample slowly.
        // v10.8: no fix yet / stale fix (new country, indoors) =
        // both providers, fast, no distance gate, until a real fix
        // lands; then the normal data/heat cadence below resumes.
        val needFix = Identity.liveOn(this) &&
            (lastFix == null || System.currentTimeMillis() - lastFix!!.time > 45_000)
        val (minTime, minDist, useNetwork) = when {
            needFix -> Triple(1_000L, 0f, true)
            locMode == "active" -> Triple(FAST_MIN_TIME_MS, FAST_MIN_DISTANCE_M, true)
            locMode == "wait" -> Triple(8_000L, 8f, true) // v4.1: slow traffic must not starve customer link
            locMode == "cruise" -> Triple(5_000L, 8f, true)
            locMode == "off" -> Triple(120_000L, 100f, true)
            else -> Triple(20_000L, 15f, true) // idle v9.8 heat: stopped+no links, sample slowly
        }
        if (needFix) { // v10.10: hunt on every provider until real fix
            for (p in allProviders(lm)) try { lm.requestLocationUpdates(p, minTime, minDist, this) } catch (e: Exception) { }
            return
        }
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, minTime, minDist, this)
        } catch (e: Exception) { }
        if (useNetwork) try {
            lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, minTime, minDist, this)
        } catch (e: Exception) { }
    }

    /**
     * v1.4: while customer live links are active, ask the GPS for
     * fixes every ~2 s / 5 m so the customer's truck tracks the real
     * vehicle closely; back to the battery-friendlier 5 s / 10 m when
     * no link is live. Checked on every fix and every heartbeat, so
     * the mode follows the run without the page having to poke us.
     */
    private fun applyLocationMode() {
        val want = desiredMode()
        fastMode = want == "active"
        if (want == locMode) return
        val lm = locationManager ?: return
        if (!hasLocPerm()) return // v10.10
        locMode = want
        try {
            lm.removeUpdates(this)
        } catch (e: Exception) {
            // ignore
        }
        requestUpdates(lm)
    }

    // v8.0 GPS jump filter (Vivo trial driver: parked van published
    // 287 km/h and teleported). A fix implying >180 km/h is held
    // until a second fix agrees with the new place; barely-moved
    // fixes publish speed 0 at the anchored place.
    private var suspectFix: Location? = null
    private var suspectSinceMs: Long = 0L
    private var anchorSinceMs: Long = 0L
    private var anchorFix: Location? = null

    override fun onLocationChanged(rawLocation: Location) {
        // v1.4: a stale fix (e.g. network provider) arriving after a
        // fresher GPS fix would drag the published position backwards
        // — the customer's truck then sits still and jumps. Ignore it.
        val prev = lastFix
        if (prev != null && rawLocation.time < prev.time) return
        // v8.6: coarse network fix (>200 m) must not drag the van to a
        // wrong place while a good recent GPS fix exists.
        if (prev != null && rawLocation.hasAccuracy() && rawLocation.accuracy > 200f &&
            prev.hasAccuracy() && prev.accuracy < 100f &&
            rawLocation.time - prev.time < 30_000 && prev.distanceTo(rawLocation) > 100f) return
        var location = rawLocation
        if (prev != null && rawLocation.time > prev.time) {
            val dt = (rawLocation.time - prev.time) / 1000.0
            val dist = prev.distanceTo(rawLocation)
            val impliedKmh = if (dt > 0.2) dist / dt * 3.6 else 0.0
            val acc = if (rawLocation.hasAccuracy()) rawLocation.accuracy else 30f
            if (dt < 30 && impliedKmh > 180 && dist > maxOf(60f, acc * 2)) {
                val s = suspectFix
                // v8.5: moving van's next fix can be >80 m from the
                // suspect (5 s at 100 km/h = 139 m); distance-only
                // confirmation held it FOREVER. Accept plausible
                // movement from the suspect, or after a 15 s hold.
                var confirmed = false
                if (s != null) {
                    val dS = s.distanceTo(rawLocation)
                    val dtS = (rawLocation.time - s.time) / 1000.0
                    confirmed = dS < maxOf(80f, acc * 2) ||
                        (dtS > 0.2 && dtS < 30 && dS / dtS * 3.6 < 180) ||
                        (rawLocation.time - suspectSinceMs > 15_000)
                }
                if (confirmed) {
                    suspectFix = null // confirmed real move
                } else {
                    if (suspectFix == null) suspectSinceMs = rawLocation.time
                    suspectFix = Location(rawLocation)
                    return // hold the jump, publish nothing wild
                }
            } else suspectFix = null
            val anchor = anchorFix ?: prev
            if (dist < maxOf(12f, minOf(acc, 40f)) && dt >= 0.8 &&
                (!prev.hasSpeed() || prev.speed * 3.6f < 8f) &&
                !(dist > 25f && anchorSinceMs > 0 &&
                  rawLocation.time - anchorSinceMs > 15_000)) {
                // v8.5: anchor breaks after 15 s consistent drift
                // Parked in GPS noise: stay anchored, speed 0.
                location = Location(rawLocation)
                location.latitude = anchor.latitude
                location.longitude = anchor.longitude
                location.speed = 0f
                if (anchorSinceMs == 0L) anchorSinceMs = rawLocation.time
            } else {
                anchorFix = Location(rawLocation)
                anchorSinceMs = 0L
            }
        }
        if ((location.hasSpeed() && location.speed >= 0.5f) ||
            (prev != null && prev.distanceTo(location) >= 10f)) {
            lastMovingMs = System.currentTimeMillis()
        }
        lastFix = location
        applyLocationMode()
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
        val kmh = location.speed * 3.6f
        if (kmh < 3f) return 0
        if (kmh > 160f) return 0 // v8.0: chip speed absurd, never publish it
        return Math.round(kmh)
    }

    // v2.0: last known travel heading (degrees clockwise from
    // north), published on fleet + live nodes so the GM panel and
    // customer viewer trucks face along the road. Updated only
    // while actually moving; kept while stopped so the truck
    // never spins at a standstill. Null until first movement.
    private var lastHeading: Int? = null

    private fun headingOf(location: Location): Int? {
        if (location.hasBearing() && location.hasSpeed() && location.speed >= 1.4f) {
            lastHeading = Math.round(location.bearing)
        }
        return lastHeading
    }

    /**
     * Fleet write cadence: ≥12 s apart or ≥25 m moved while idle;
     * ≥5 s or ≥15 m while customer live links are active (v1.4) so
     * the GM panel tracks a delivering driver closely too. The
     * heartbeat forces a write either way.
     */
    private fun writeFleet(location: Location, force: Boolean) {
        if (!Identity.liveOn(this)) return // v3.1 Live OFF: publish nothing
        val now = System.currentTimeMillis()
        val lastLoc = lastFleetWriteLoc
        val minInterval = when (locMode) {
            "active" -> FLEET_FAST_WRITE_MIN_INTERVAL_MS
            "cruise" -> 15_000L
            "wait" -> 15_000L
            else -> 60_000L
        }
        val minMove = when (locMode) {
            "active" -> FLEET_FAST_WRITE_MIN_MOVE_M
            "cruise" -> 25f
            "wait" -> 25f
            else -> 50f
        }
        if (!force && lastLoc != null &&
            now - lastFleetWriteMs < minInterval &&
            lastLoc.distanceTo(location) < minMove
        ) {
            return
        }
        val identity = Identity.identity(this) ?: return
        lastFleetWriteMs = now
        lastFleetWriteLoc = Location(location)
        // v9.9: remember last place so Live OFF still shows a
        // grey van there on the GM panel jam/base maps.
        try {
            getSharedPreferences(Identity.PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString("hk_last_lat", location.latitude.toString())
                .putString("hk_last_lng", location.longitude.toString())
                .putInt("hk_last_heading", headingOf(location) ?: -1)
                .putLong("hk_last_ts", location.time) // v10.10 page bridge
                .apply()
        } catch (e: Exception) {}

        val state = Identity.fleetState(this)
        val kmh = speedKmhOf(location)
        val node = JSONObject()
        node.put("id", identity.optString("personId"))
        node.put("name", identity.optString("name"))
        node.put("phone", identity.optString("phone"))
        node.put("role", identity.optString("role", "driver"))
        val photoVal = identity.optString("photo")
        val photoSig = if (photoVal.isEmpty()) "" else photoVal.length.toString() + ":" + photoVal.takeLast(24)
        if (photoSig != lastPhotoSig || now - lastPhotoAt > 600_000) { lastPhotoSig = photoSig; lastPhotoAt = now; node.put("photo", if (photoVal.isEmpty()) JSONObject.NULL else photoVal) } // v10.9 photo heal
        node.put("carNumber", if (identity.optString("carNumber").isEmpty()) JSONObject.NULL else identity.optString("carNumber"))
        node.put("lat", location.latitude)
        node.put("lng", location.longitude)
        node.put("speedKmh", kmh ?: JSONObject.NULL)
        node.put("heading", headingOf(location) ?: JSONObject.NULL)
        node.put("moving", (speedKmhOf(location) ?: 0) >= 3)
        val battery = Identity.batteryPercent(this)
        node.put("battery", if (battery >= 0) battery else JSONObject.NULL)
        node.put("ts", JSONObject().put(".sv", "timestamp")) // v10.10 server time, wrong phone clock cannot fake offline
        node.put("online", true)
        node.put("liveOn", true)
        node.put("delivering", state.optBoolean("delivering", false))
        node.put("nextName", state.optString("nextName", ""))
        node.put("remaining", state.optInt("remaining", 0))
        node.put("deliveredToday", state.optInt("deliveredToday", 0))
        node.put("pinnedToday", state.optInt("pinnedToday", 0))
        node.put("liveLinks", state.optJSONArray("liveLinks") ?: JSONArray())
        // Accident Alert: family emergency contact rides the fleet
        // node so the GM panel banner can show it. PATCH null
        // deletes, so clearing the contact clears it here too.
        val emergName = identity.optString("emergencyName")
        val emergPhone = identity.optString("emergencyPhone")
        node.put("emergencyName", if (emergName.isEmpty()) JSONObject.NULL else emergName)
        node.put("emergencyPhone", if (emergPhone.isEmpty()) JSONObject.NULL else emergPhone)
        node.put("day", SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(now)))
        // v2.3: PATCH, not PUT — customer star feedback lives under
        // fleet/<personId>/feedback/<token>; a PUT would wipe it on
        // every position write. Every managed key is present in the
        // payload (null deletes), so PATCH keeps the node exact.
        FbClient.patch("fleet/" + identity.optString("personId"), node)
    }

    /** Customer live-link writes: ≥2 s apart or ≥5 m moved (v3.4 smooth movement; only while customer links active), targets only. */
    private fun maybeWriteLive(location: Location) {
        if (!Identity.liveOn(this)) return // v3.1 Live OFF
        if (!LiveShare.hasTargets(this)) return
        val now = System.currentTimeMillis()
        val lastLoc = lastLiveWriteLoc
        // v3.5: stopped with links: publish on real movement or
        // every 30 s, not every 2 s standing at a delivery.
        val liveInterval = if (locMode == "wait") 5_000L else LIVE_WRITE_MIN_INTERVAL_MS // v4.1
        val liveMove = if (locMode == "wait") 5f else LIVE_WRITE_MIN_MOVE_M
        val due = lastLoc == null ||
            (now - lastLiveWriteMs >= liveInterval && lastLoc.distanceTo(location) >= liveMove) ||
            (lastLoc.distanceTo(location) >= 60f) // v10.4 data: not every 3m
        if (!due) return
        lastLiveWriteMs = now
        lastLiveWriteLoc = Location(location)
        LiveShare.writeAll(this, location.latitude, location.longitude, speedKmhOf(location), location.time, headingOf(location))
    }

    // ------------------------------------------------------------------
    // Accident Alert: impact sensor + extreme-bang mic monitor.
    // Both only trigger while DRIVING (recent GPS speed, or an
    // active delivery run) so a dropped phone at home or a loud
    // bang in the warehouse never alerts the company.
    // ------------------------------------------------------------------

    private fun drivingGate(): Boolean {
        val fix = lastFix
        if (fix != null && System.currentTimeMillis() - fix.time < 60_000 &&
            fix.hasSpeed() && fix.speed >= 2.5f
        ) return true
        return Identity.fleetState(this).optBoolean("delivering", false)
    }

    /** Sound (bang-only) gate v3.7: recent real driving speed
     *  only — a door slam while stopped on a delivery run must
     *  never trigger. Recent (60 s) so a crash that stops the
     *  van still counts. Impact keeps the wider drivingGate. */
    private fun soundGate(): Boolean {
        val fix = lastFix ?: return false
        return System.currentTimeMillis() - fix.time < 60_000 &&
            fix.hasSpeed() && fix.speed >= 2.5f
    }

    private fun startAccidentMonitors() {
        // v7.9: impact + bang monitors are totally off. Only the
        // voice command "help me" opens Accident Alert, so no
        // accelerometer listener and no mic sound monitor here.
        AccidentMonitor.stopSoundMonitor()
    }

    override fun onSensorChanged(event: SensorEvent?) {
        // v7.9: crash impact never opens Accident Alert.
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // Nothing to do.
    }

    companion object {
        private const val CHANNEL_ID = "hk_tracking_min_v46"
        private const val OLD_CHANNEL_ID = "hk_tracking"
        private const val OLD_CHANNEL_ID_V45 = "hk_tracking_silent"
        private const val NOTIFICATION_ID = 3001

        private const val MIN_TIME_MS = 5_000L           // idle: ask for a fix every ~5 s
        private const val MIN_DISTANCE_M = 10f           // or 10 m moved
        private const val FAST_MIN_TIME_MS = 2_000L      // live links active: fix every ~2 s
        private const val FAST_MIN_DISTANCE_M = 5f       // or 5 m moved
        private const val MOVING_SPEED_MS = 1.0f         // ~3.6 km/h counts as moving
        private const val FLEET_WRITE_MIN_INTERVAL_MS = 20_000L // v10.4 data
        private const val FLEET_WRITE_MIN_MOVE_M = 40f
        private const val FLEET_FAST_WRITE_MIN_INTERVAL_MS = 6_000L // v10.4 data
        private const val FLEET_FAST_WRITE_MIN_MOVE_M = 25f
        private const val HEARTBEAT_MS = 60_000L
        private const val LIVE_WRITE_MIN_INTERVAL_MS = 5_000L // v10.4 data
        private const val LIVE_WRITE_MIN_MOVE_M = 12f

        const val ACTION_REFRESH = "com.hongkongcosmetics.delivery.REFRESH_LIVE_STATE"

        /** Re-post the notification (and republish at once if ON). */
        fun refresh(context: Context) {
            val intent = Intent(context, TrackingService::class.java)
            intent.action = ACTION_REFRESH
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                // Background start refused: next app open fixes it.
            }
        }

        /**
         * v3.1/v9.9: driver turned Live OFF. One final fleet
         * write so the panel shows "Live OFF" at once, keeping
         * the last place (grey van on GM jam/base maps, Jahid
         * 2026-12-17); customer nodes are marked stopped, so
         * customers never see the off-duty place. Feedback/
         * alert children survive (PATCH).
         */
        fun publishLiveOff(context: Context) {
            val identity = Identity.identity(context) ?: return
            val now = System.currentTimeMillis()
            val node = JSONObject()
            node.put("id", identity.optString("personId"))
            node.put("name", identity.optString("name"))
            node.put("phone", identity.optString("phone"))
            node.put("role", identity.optString("role", "driver"))
            // v9.9: keep last place for the grey panel van.
            // Unknown place: omit lat/lng so PATCH preserves
            // whatever the node already had — never null them.
            try {
                val prefs = context.getSharedPreferences(Identity.PREFS_NAME, Context.MODE_PRIVATE)
                val la = prefs.getString("hk_last_lat", null)?.toDoubleOrNull()
                val ln = prefs.getString("hk_last_lng", null)?.toDoubleOrNull()
                if (la != null && ln != null) { node.put("lat", la); node.put("lng", ln) }
                val hd = prefs.getInt("hk_last_heading", -1)
                if (hd >= 0) node.put("heading", hd)
            } catch (e: Exception) {}
            node.put("speedKmh", 0)
            node.put("moving", false)
            node.put("ts", JSONObject().put(".sv", "timestamp")) // v10.10
            node.put("online", false)
            node.put("liveOn", false)
            node.put("delivering", false)
            node.put("nextName", "")
            node.put("day", SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(now)))
            FbClient.patch("fleet/" + identity.optString("personId"), node)
            LiveShare.writeStopped(context)
        }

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
