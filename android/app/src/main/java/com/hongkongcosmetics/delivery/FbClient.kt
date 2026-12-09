package com.hongkongcosmetics.delivery

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * Minimal Firebase Realtime Database writer (REST PUT), shared by the
 * fleet tracking writes and the customer live-link writes. All HTTP
 * runs on one background executor so nodes land in fix order and no
 * location or UI thread ever blocks on the network. A failed write is
 * silent by design: the next GPS fix retries, and readers simply keep
 * seeing the last known position meanwhile.
 */
object FbClient {

    private val writer = Executors.newSingleThreadExecutor()

    /** Queue a PUT of [node] to /<path>.json (path segments are URL-encoded). */
    fun put(path: String, node: JSONObject) {
        writer.execute {
            try {
                putNow(path, node)
            } catch (e: Exception) {
                // Offline / server hiccup: the next fix retries.
            }
        }
    }

    /** Synchronous PUT — call only from a background thread. */
    fun putNow(path: String, node: JSONObject) {
        val encoded = path.split("/").joinToString("/") { URLEncoder.encode(it, "UTF-8") }
        val url = URL(HKConfig.FB_BASE + "/" + encoded + ".json")
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "PUT"
            conn.connectTimeout = 10000
            conn.readTimeout = 10000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            val body = node.toString().toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            if (code !in 200..299) throw RuntimeException("fb http $code")
        } finally {
            conn.disconnect()
        }
    }
}
