package com.hongkongcosmetics.delivery

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Customer live-tracking targets and their Firebase writes.
 *
 * The page hands over the active targets as a JSON array —
 * [{id, kind:"me"|"stop", name, stopLat, stopLng, ahead, etaMin,
 * lang}] — through HKNative.setLiveTargets, and removes a single one
 * through HKNative.clearLiveTarget (a finished delivery). The list is
 * persisted natively ([Identity.KEY_LIVE_TARGETS]) so [TrackingService]
 * can read it with the page gone, and the service calls [writeAll] on
 * its own GPS fixes — the writes never go through the WebView, so
 * customer tracking keeps moving with the app backgrounded and the
 * screen off (the lesson of the frozen-dot failure this design
 * replaces).
 *
 * Node payloads are the same shapes the customer viewer page reads:
 *   "me"   -> {kind:"me", name, lat, lng, speedKmh, ts}
 *             plus, only while a delivery run is active, the
 *             target's optional delivery fields passed through
 *             untouched: nextName, nextLat, nextLng, remaining, etaMin
 *   "stop" -> {kind:"delivery", driverLat, driverLng, speedKmh, ts,
 *              stopName, stopLat, stopLng, ahead, etaMins, lang,
 *              done:false}
 * The terminal "done" payload is NOT written from here — the page
 * still writes it itself on completion, then clears the target.
 */
object LiveShare {

    private fun prefs(context: Context) =
        context.getSharedPreferences(Identity.PREFS_NAME, Context.MODE_PRIVATE)

    /** The persisted target list (empty when nothing is being shared). */
    fun targets(context: Context): JSONArray {
        val raw = prefs(context).getString(Identity.KEY_LIVE_TARGETS, null) ?: return JSONArray()
        return try {
            JSONArray(raw)
        } catch (e: Exception) {
            JSONArray()
        }
    }

    fun hasTargets(context: Context): Boolean = targets(context).length() > 0

    /**
     * Replace the whole target list (the page calls this on every
     * lifecycle change: run start, stop done, run end, language
     * change). Entries without a usable id are dropped. Unlike the
     * personal app this was adapted from, this does NOT start or stop
     * any service: the fleet TrackingService runs from login,
     * independent of live targets.
     */
    fun setTargets(context: Context, jsonArrayString: String) {
        val parsed = try {
            JSONArray(jsonArrayString)
        } catch (e: Exception) {
            JSONArray()
        }
        val clean = JSONArray()
        for (i in 0 until parsed.length()) {
            val o = parsed.optJSONObject(i) ?: continue
            if (o.optString("id").isNotEmpty()) clean.put(o)
        }
        prefs(context).edit().putString(Identity.KEY_LIVE_TARGETS, clean.toString()).apply()
    }

    /** Remove ONE target (delivery done). */
    fun clearTarget(context: Context, id: String) {
        if (id.isEmpty()) return
        val current = targets(context)
        val out = JSONArray()
        var removed = false
        for (i in 0 until current.length()) {
            val o = current.optJSONObject(i) ?: continue
            if (o.optString("id") == id) {
                removed = true
            } else {
                out.put(o)
            }
        }
        if (!removed) return
        prefs(context).edit().putString(Identity.KEY_LIVE_TARGETS, out.toString()).apply()
    }

    /**
     * Write every current target's node with one fresh fix. Called by
     * [TrackingService] on its own location callbacks; the HTTP runs
     * inside [FbClient] on its executor, and the target list is
     * re-read at execution time so a target cleared a moment ago is
     * never written again.
     */
    fun writeAll(context: Context, lat: Double, lng: Double, speedKmh: Int?) {
        val arr = targets(context.applicationContext)
        if (arr.length() == 0) return
        val ts = System.currentTimeMillis()
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            val id = t.optString("id")
            if (id.isEmpty()) continue
            FbClient.put("live/$id", buildNode(t, lat, lng, speedKmh, ts))
        }
    }

    /** The viewer-compatible node for one target + one fresh fix. */
    private fun buildNode(
        t: JSONObject,
        lat: Double,
        lng: Double,
        speedKmh: Int?,
        ts: Long
    ): JSONObject {
        val node = JSONObject()
        val speedVal: Any = speedKmh ?: JSONObject.NULL
        if (t.optString("kind") == "stop") {
            node.put("kind", "delivery")
            node.put("driverLat", lat)
            node.put("driverLng", lng)
            node.put("speedKmh", speedVal)
            node.put("ts", ts)
            node.put("stopName", t.optString("name"))
            if (t.has("stopLat") && !t.isNull("stopLat")) {
                node.put("stopLat", t.optDouble("stopLat"))
            }
            if (t.has("stopLng") && !t.isNull("stopLng")) {
                node.put("stopLng", t.optDouble("stopLng"))
            }
            node.put(
                "ahead",
                if (t.has("ahead") && !t.isNull("ahead")) t.optInt("ahead") else JSONObject.NULL
            )
            node.put(
                "etaMins",
                if (t.has("etaMin") && !t.isNull("etaMin")) t.optInt("etaMin") else JSONObject.NULL
            )
            node.put("lang", t.optString("lang", "en"))
            node.put("done", false)
        } else {
            node.put("kind", "me")
            node.put("name", t.optString("name", "Driver"))
            node.put("lat", lat)
            node.put("lng", lng)
            node.put("speedKmh", speedVal)
            node.put("ts", ts)
            // Optional delivery fields pass through (present only
            // while a run is active); a field absent or null in the
            // target stays absent in the node.
            if (t.has("nextName") && !t.isNull("nextName")) {
                val nn = t.optString("nextName")
                if (nn.isNotEmpty()) node.put("nextName", nn)
            }
            if (t.has("nextLat") && !t.isNull("nextLat")) {
                node.put("nextLat", t.optDouble("nextLat"))
            }
            if (t.has("nextLng") && !t.isNull("nextLng")) {
                node.put("nextLng", t.optDouble("nextLng"))
            }
            if (t.has("remaining") && !t.isNull("remaining")) {
                node.put("remaining", t.optInt("remaining"))
            }
            if (t.has("etaMin") && !t.isNull("etaMin")) {
                node.put("etaMin", t.optInt("etaMin"))
            }
        }
        return node
    }
}
