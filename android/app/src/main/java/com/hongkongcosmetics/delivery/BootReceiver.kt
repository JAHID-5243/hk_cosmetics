package com.hongkongcosmetics.delivery

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * After a phone reboot all alarms are gone and no service is running;
 * if a person is logged in on this phone (tracking wanted), restart
 * the tracking service and re-arm its watchdog. BOOT_COMPLETED is a
 * protected broadcast (only the system can send it), so exporting
 * this receiver is safe.
 *
 * v1.5: MY_PACKAGE_REPLACED too — an app UPDATE kills the process
 * (and its alarms) exactly like a reboot, and mid-delivery-run that
 * silently froze every customer live page until the app was opened
 * again. The persisted live-target list means the restarted service
 * resumes customer publishing on its own, before any PIN entry.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED &&
            intent?.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return
        if (TrackingWatchdog.wanted(context)) {
            TrackingWatchdog.ensureRunning(context)
            TrackingWatchdog.schedule(context)
        }
    }
}
