package com.hongkongcosmetics.delivery

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Customer live-tracking targets and their Firebase writes.
 *
 * The page hands over the active targets as a JSON array —
 * [{id, kind:"me"|"stop", name, phone, driverName, stopLat, stopLng,
 * ahead, etaMin, lang}] — through HKNative.setLiveTargets, and
 * removes a single one through HKNative.clearLiveTarget (a finished
 * delivery). The list is persisted natively ([Identity.KEY_LIVE_TARGETS])
 * so [TrackingService] can read it with the page gone, and the
 * service calls [writeAll] on its own GPS fixes — the writes never go
 * through the WebView, so customer tracking keeps moving with the
 * app backgrounded and the screen off (the lesson of the frozen-dot
 * failure this design replaces).
 *
 * Node payloads are the same shapes the customer viewer page reads:
 *   "me"   -> {kind:"me", name, phone, lat, lng, speedKmh, ts}
 *             plus, only while a delivery run is active, the
 *             target's optional delivery fields passed through
 *             untouched: nextName, nextLat, nextLng, remaining, etaMin
 *   "stop" -> {kind:"delivery", driverName, phone, driverLat,
 *              driverLng, speedKmh, ts, stopName, stopLat, stopLng,
 *              ahead, etaMins, lang, done:false}
 * The writes are PATCH-merges (v1.2): every managed key is always
 * present in the body — an absent optional value goes as JSON null,
 * which deletes the key — so the node keeps exactly this shape,
 * while the unmanaged "chat" child the customer and driver write
 * under the same node survives every fix.
 * The terminal "done" payload is NOT written from here — the page
 * writes it itself (a full PUT, retried until it lands) on
 * completion, clearing the target FIRST so no queued position
 * PATCH can resurrect the node afterwards (v1.6 tombstones);
 * the chat ends with the delivery.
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
        val newIds = HashSet<String>()
        for (i in 0 until parsed.length()) {
            val o = parsed.optJSONObject(i) ?: continue
            if (o.optString("id").isNotEmpty()) {
                clean.put(o)
                newIds.add(o.optString("id"))
            }
        }
        // v1.6: a stop target that disappears from the list is
        // finished/ended — tombstone its path so no queued position
        // PATCH can land after the page's terminal write.
        val previous = targets(context)
        for (i in 0 until previous.length()) {
            val o = previous.optJSONObject(i) ?: continue
            val oldId = o.optString("id")
            if (oldId.isNotEmpty() && o.optString("kind") == "stop" && !newIds.contains(oldId)) {
                FbClient.tombstone("live/$oldId")
            }
        }
        prefs(context).edit().putString(Identity.KEY_LIVE_TARGETS, clean.toString()).apply()
    }

    /** Remove ONE target (delivery done). */
    fun clearTarget(context: Context, id: String) {
        if (id.isEmpty()) return
        // v1.6: tombstone FIRST — queued writes for this token are
        // dropped, so the terminal "done" PUT is the last word.
        FbClient.tombstone("live/$id")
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
    fun writeAll(context: Context, lat: Double, lng: Double, speedKmh: Int?, fixTs: Long = System.currentTimeMillis(), heading: Int? = null) {
        // v3.1: Live OFF — customer links get no new positions.
        if (!Identity.liveOn(context)) return
        val arr = targets(context.applicationContext)
        if (arr.length() == 0) return
        val ts = System.currentTimeMillis()
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            val id = t.optString("id")
            if (id.isEmpty()) continue
            FbClient.patch("live/$id", buildNode(t, lat, lng, speedKmh, ts, fixTs, heading))
        }
    }

    /**
     * v3.1: driver turned Live OFF — mark every customer node
     * stopped (liveOff:true, speed 0) once, keeping the last
     * position, so viewers show "live location is off" instead of
     * a frozen "on its way". Chat child survives (PATCH).
     */
    fun writeStopped(context: Context) {
        val arr = targets(context.applicationContext)
        val ts = System.currentTimeMillis()
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            val id = t.optString("id")
            if (id.isEmpty()) continue
            val node = JSONObject()
            node.put("liveOff", true)
            node.put("speedKmh", 0)
            node.put("ts", ts)
            FbClient.patch("live/$id", node)
        }
    }

    /** The target's phone as a node value: the string, or JSON null
     *  (PATCH-deletes the key) when the target carries none. */
    private fun phoneVal(t: JSONObject): Any {
        val p = t.optString("phone")
        return if (p.isNotEmpty()) p else JSONObject.NULL
    }

    /** The viewer-compatible node for one target + one fresh fix. */
    private fun buildNode(
        t: JSONObject,
        lat: Double,
        lng: Double,
        speedKmh: Int?,
        ts: Long,
        fixTs: Long,
        heading: Int? = null
    ): JSONObject {
        val node = JSONObject()
        val speedVal: Any = speedKmh ?: JSONObject.NULL
        // v2.0: travel heading so the viewer truck faces the road;
        // null (PATCH-deletes) until the phone has moved once.
        val headingVal: Any = heading ?: JSONObject.NULL
        if (t.optString("kind") == "stop") {
            node.put("kind", "delivery")
            node.put("driverName", t.optString("driverName"))
            // v2.3: fleet personId so the viewer can file star
            // feedback under fleet/<driverId>/feedback/<token>.
            node.put("driverId", if (t.optString("driverId").isEmpty()) JSONObject.NULL else t.optString("driverId"))
            node.put("phone", phoneVal(t))
            node.put("photo", if (t.optString("photo").isEmpty()) JSONObject.NULL else t.optString("photo"))
            node.put("carNumber", if (t.optString("carNumber").isEmpty()) JSONObject.NULL else t.optString("carNumber"))
            node.put("driverLat", lat)
            node.put("driverLng", lng)
            node.put("speedKmh", speedVal)
            node.put("heading", headingVal)
            node.put("ts", ts)
            // v1.5: when the GPS fix was actually taken — the viewer
            // judges freshness on this, so a heartbeat re-write of an
            // old fix can never masquerade as live movement.
            node.put("fixTs", fixTs)
            node.put("stopName", t.optString("name"))
            // PATCH discipline: an absent managed key goes as JSON
            // null so it is deleted from the node, never left stale.
            node.put(
                "stopLat",
                if (t.has("stopLat") && !t.isNull("stopLat")) t.optDouble("stopLat") else JSONObject.NULL
            )
            node.put(
                "stopLng",
                if (t.has("stopLng") && !t.isNull("stopLng")) t.optDouble("stopLng") else JSONObject.NULL
            )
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
            node.put("liveOff", false)
        } else {
            node.put("kind", "me")
            node.put("name", t.optString("name", "Driver"))
            node.put("phone", phoneVal(t))
            node.put("photo", if (t.optString("photo").isEmpty()) JSONObject.NULL else t.optString("photo"))
            node.put("carNumber", if (t.optString("carNumber").isEmpty()) JSONObject.NULL else t.optString("carNumber"))
            node.put("lat", lat)
            node.put("lng", lng)
            node.put("speedKmh", speedVal)
            node.put("heading", headingVal)
            node.put("ts", ts)
            node.put("fixTs", fixTs)
            node.put("liveOff", false)
            // Optional delivery fields pass through (present only
            // while a run is active); a field absent, null or empty
            // in the target goes as JSON null, so a finished run's
            // fields are deleted from the node, never left stale.
            val nn = if (t.has("nextName") && !t.isNull("nextName")) t.optString("nextName") else ""
            node.put("nextName", if (nn.isNotEmpty()) nn else JSONObject.NULL)
            node.put(
                "nextLat",
                if (t.has("nextLat") && !t.isNull("nextLat")) t.optDouble("nextLat") else JSONObject.NULL
            )
            node.put(
                "nextLng",
                if (t.has("nextLng") && !t.isNull("nextLng")) t.optDouble("nextLng") else JSONObject.NULL
            )
            node.put(
                "remaining",
                if (t.has("remaining") && !t.isNull("remaining")) t.optInt("remaining") else JSONObject.NULL
            )
            node.put(
                "etaMin",
                if (t.has("etaMin") && !t.isNull("etaMin")) t.optInt("etaMin") else JSONObject.NULL
            )
        }
        return node
    }
}
