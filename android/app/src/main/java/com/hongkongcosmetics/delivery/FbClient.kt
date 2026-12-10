package com.hongkongcosmetics.delivery

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * Minimal Firebase Realtime Database writer (REST PUT + PATCH),
 * shared by the fleet tracking writes and the customer live-link
 * writes. All HTTP runs on one background executor so nodes land in
 * fix order and no location or UI thread ever blocks on the network.
 * A failed write is silent by design: the next GPS fix retries, and
 * readers simply keep seeing the last known position meanwhile.
 *
 * PUT replaces a node outright (fleet nodes, the terminal delivery
 * "done" write). PATCH merges one level: the keys in the body are
 * set, keys whose value is JSON null are deleted, and every other
 * child of the node is left alone — the customer live-link position
 * writes use PATCH (v1.2) so a node's chat child survives every GPS
 * fix while the position keys stay exactly the managed set.
 */
object FbClient {

    private val writer = Executors.newSingleThreadExecutor()
    private val pending = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * v1.5 backpressure: each write can block up to ~20 s on a bad
     * connection while fixes arrive every few seconds — an unbounded
     * queue then lands STALE positions minutes late, in order, and
     * the customer truck crawls behind reality. When more than a
     * few writes are already queued, drop the new one: the next fix
     * carries fresher data anyway.
     */
    private fun enqueue(method: String, path: String, node: JSONObject) {
        if (pending.get() > MAX_PENDING) return
        pending.incrementAndGet()
        writer.execute {
            try {
                writeNow(method, path, node)
            } catch (e: Exception) {
                // Offline / server hiccup: the next fix retries.
            } finally {
                pending.decrementAndGet()
            }
        }
    }

    private const val MAX_PENDING = 8

    /** Queue a PUT of [node] to /<path>.json (path segments are URL-encoded). */
    fun put(path: String, node: JSONObject) = enqueue("PUT", path, node)

    /** Queue a PATCH-merge of [node] into /<path>.json. */
    fun patch(path: String, node: JSONObject) = enqueue("PATCH", path, node)

    /** Synchronous PUT — call only from a background thread. */
    fun putNow(path: String, node: JSONObject) {
        writeNow("PUT", path, node)
    }

    /** Synchronous write with an explicit REST method — background thread only. */
    private fun writeNow(method: String, path: String, node: JSONObject) {
        val encoded = path.split("/").joinToString("/") { URLEncoder.encode(it, "UTF-8") }
        val url = URL(HKConfig.FB_BASE + "/" + encoded + ".json")
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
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
