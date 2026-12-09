package com.hongkongcosmetics.delivery

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock

/**
 * Watchdog for the always-on tracking service.
 *
 * The problem it fixes: some phones' battery management kills the
 * [TrackingService] foreground service even though the person is
 * logged in, so the phone silently vanishes from the GM panel.
 *
 * Tracking is "wanted" exactly while an identity exists on the phone
 * ([Identity.exists] — login = tracked, no off switch). While wanted,
 * this watchdog re-arms itself roughly every 15 minutes via
 * AlarmManager.setAndAllowWhileIdle; each firing checks whether the
 * service is actually running and restarts it if not. MainActivity
 * also re-arms the chain on every app start, and [BootReceiver]
 * restores it after a reboot.
 *
 * Restarting a foreground service from the background is restricted
 * on Android 12+; it is allowed when the app is exempt from battery
 * optimisation — which is why MainActivity asks for that exemption
 * once at setup. Any failure to start is caught and simply retried
 * at the next firing, never a crash.
 */
object TrackingWatchdog {

    const val ACTION_WATCHDOG = "com.hongkongcosmetics.delivery.TRACKING_WATCHDOG"
    private const val ALARM_REQUEST_CODE = 4007
    private const val INTERVAL_MS = 15 * 60 * 1000L // ~15 minutes

    /** True while tracking is wanted (a person is logged in). */
    fun wanted(context: Context): Boolean = Identity.exists(context)

    private fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, TrackingWatchdogReceiver::class.java).apply {
            action = ACTION_WATCHDOG
        }
        return PendingIntent.getBroadcast(
            context,
            ALARM_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** Arm the next watchdog firing (no-op when tracking is not wanted). */
    fun schedule(context: Context) {
        if (!wanted(context)) return
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + INTERVAL_MS,
                pendingIntent(context)
            )
        } catch (e: Exception) {
            // Alarms refused: the boot receiver and app opens still restore.
        }
    }

    /** Cancel the chain (used only if the identity ever disappears). */
    fun cancel(context: Context) {
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(pendingIntent(context))
        } catch (e: Exception) {
            // ignore
        }
    }

    /** Restart the service if it should be running but is not. */
    fun ensureRunning(context: Context) {
        if (!wanted(context)) return
        if (TrackingService.isRunning()) return
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        try {
            TrackingService.start(context)
        } catch (e: Exception) {
            // Background start refused: retried at the next firing.
        }
    }
}

/** Fired by the watchdog alarm chain; re-arms first, then revives. */
class TrackingWatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (!TrackingWatchdog.wanted(context)) return
        TrackingWatchdog.schedule(context)
        TrackingWatchdog.ensureRunning(context)
    }
}
