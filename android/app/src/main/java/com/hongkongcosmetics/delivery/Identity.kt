package com.hongkongcosmetics.delivery

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import org.json.JSONObject

/**
 * The person's identity + the page's delivery state, persisted
 * natively (SharedPreferences) so the tracking service can do its job
 * with the WebView page closed or destroyed.
 *
 * The page owns the identity (created at first setup: name, phone,
 * role, and a device-generated personId) and hands it over through
 * the HKNative.setIdentity bridge call. Live publishing is ON by
 * default from login; since v3.1 the driver has a Live ON/OFF
 * switch (duty on, off-duty off — privacy). The choice is
 * persisted here so the service honours it with the page dead and
 * across reboots/updates. Accident Alert is NOT tied to it. The
 * PIN itself never
 * leaves the page; only its hash lives in the page's localStorage.
 *
 * The delivery state ({delivering, nextName, remaining,
 * deliveredToday, pinnedToday, liveLinks}) arrives through
 * HKNative.setFleetState on every change and is merged into every
 * fleet node the service writes.
 */
object Identity {

    const val PREFS_NAME = "hk_native_prefs"
    private const val KEY_IDENTITY = "identity_json"
    private const val KEY_FLEET_STATE = "fleet_state_json"
    const val KEY_BATT_EXEMPT_ASKED = "batt_exempt_asked"
    const val KEY_LIVE_TARGETS = "live_targets_json"
    const val KEY_LIVE_ON = "live_on"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** True once a person has completed setup on this phone. */
    fun exists(context: Context): Boolean = identity(context) != null

    fun identity(context: Context): JSONObject? {
        val raw = prefs(context).getString(KEY_IDENTITY, null) ?: return null
        return try {
            val o = JSONObject(raw)
            if (o.optString("personId").isEmpty()) null else o
        } catch (e: Exception) {
            null
        }
    }

    fun setIdentity(context: Context, json: String) {
        try {
            val o = JSONObject(json)
            if (o.optString("personId").isEmpty()) return
            prefs(context).edit().putString(KEY_IDENTITY, o.toString()).apply()
        } catch (e: Exception) {
            // Malformed JSON from the page: keep the previous identity.
        }
    }

    /** v3.1 Live ON/OFF: default ON (duty). OFF stops fleet/live
     *  position publishing only — Accident Alert keeps working. */
    fun liveOn(context: Context): Boolean =
        prefs(context).getBoolean(KEY_LIVE_ON, true)

    fun setLiveOn(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_LIVE_ON, on).apply()
    }

    fun fleetState(context: Context): JSONObject {
        val raw = prefs(context).getString(KEY_FLEET_STATE, null)
        if (raw != null) {
            try {
                return JSONObject(raw)
            } catch (e: Exception) {
                // fall through to the empty state
            }
        }
        return JSONObject()
    }

    fun setFleetState(context: Context, json: String) {
        try {
            val o = JSONObject(json)
            prefs(context).edit().putString(KEY_FLEET_STATE, o.toString()).apply()
        } catch (e: Exception) {
            // Malformed JSON from the page: keep the previous state.
        }
    }

    /** Battery percentage 0–100, or -1 when it cannot be read. */
    fun batteryPercent(context: Context): Int {
        return try {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) (level * 100) / scale else -1
        } catch (e: Exception) {
            -1
        }
    }
}
