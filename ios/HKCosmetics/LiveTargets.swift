import Foundation
import CoreLocation

/// Customer live-tracking targets, mirroring Android's LiveShare.
///
/// The page hands over the active targets as a JSON array —
/// [{id, kind:"me"|"stop", name, phone, driverName, stopLat,
/// stopLng, ahead, etaMin, lang}] — through the HKNative bridge's
/// setLiveTargets, and removes one through clearLiveTarget (a
/// finished delivery). The list is persisted in UserDefaults so
/// [LocationService] can read it with the page gone, and the service
/// calls [writeAll] on its own GPS fixes — the writes never go
/// through the WebView, so customer tracking keeps moving with the
/// app in the background.
///
/// Node payloads are the same shapes the customer viewer page reads
/// (and the same shapes the Android app writes):
///   "me"   -> {kind:"me", name, phone, lat, lng, speedKmh, ts}
///             plus the optional run fields nextName/nextLat/
///             nextLng/remaining/etaMin passed through while a run
///             is active
///   "stop" -> {kind:"delivery", driverName, phone, driverLat,
///              driverLng, speedKmh, ts, stopName, stopLat, stopLng,
///              ahead, etaMins, lang, done:false}
/// The writes are PATCH-merges (v1.2): every managed key is always
/// present in the body — an absent optional value goes as NSNull,
/// which deletes the key — so the node keeps exactly this shape,
/// while the unmanaged "chat" child survives every fix.
/// The terminal "done" payload is NOT written from here — the page
/// writes it itself (a full PUT, retried until it lands) on
/// completion, clearing the target FIRST so no queued position
/// PATCH can resurrect the node afterwards (v1.6 tombstones);
/// the chat ends with the delivery.
enum LiveTargets {
    private static let key = "hk_live_targets"

    static func set(json: String) {
        // v1.6: a stop target that disappears from the list is
        // finished/ended — tombstone its path so no queued position
        // PATCH can land after the page's terminal write.
        let newIds = Set(((try? JSONSerialization.jsonObject(with: Data(json.utf8))) as? [[String: Any]] ?? [])
            .compactMap { $0["id"] as? String })
        for t in targets() where (t["kind"] as? String) == "stop" {
            if let oldId = t["id"] as? String, !oldId.isEmpty, !newIds.contains(oldId) {
                FirebaseClient.tombstone(path: "live/\(oldId)")
            }
        }
        UserDefaults.standard.set(json, forKey: key)
    }

    static func clear(id: String) {
        guard !id.isEmpty else { return }
        // v1.6: tombstone FIRST — queued/in-flight writes for this
        // token are dropped/cancelled, so the terminal "done" PUT
        // is the last word.
        FirebaseClient.tombstone(path: "live/\(id)")
        let kept = targets().filter { ($0["id"] as? String) != id }
        if let data = try? JSONSerialization.data(withJSONObject: kept),
           let s = String(data: data, encoding: .utf8) {
            UserDefaults.standard.set(s, forKey: key)
        }
    }

    static func targets() -> [[String: Any]] {
        guard let raw = UserDefaults.standard.string(forKey: key),
              let data = raw.data(using: .utf8),
              let arr = (try? JSONSerialization.jsonObject(with: data)) as? [[String: Any]]
        else { return [] }
        return arr.filter { (($0["id"] as? String) ?? "").isEmpty == false }
    }

    static func hasTargets() -> Bool { !targets().isEmpty }

    static func writeAll(lat: Double, lng: Double, speedKmh: Int?, fixTs: Int? = nil) {
        let ts = Int(Date().timeIntervalSince1970 * 1000)
        for t in targets() {
            guard let id = t["id"] as? String, !id.isEmpty else { continue }
            FirebaseClient.patch(path: "live/\(id)", buildNode(t, lat: lat, lng: lng, speedKmh: speedKmh, ts: ts, fixTs: fixTs ?? ts))
        }
    }

    /// The target's phone as a node value: the string, or NSNull
    /// (PATCH-deletes the key) when the target carries none.
    private static func phoneVal(_ t: [String: Any]) -> Any {
        if let p = t["phone"] as? String, !p.isEmpty { return p }
        return NSNull()
    }

    private static func buildNode(_ t: [String: Any], lat: Double, lng: Double, speedKmh: Int?, ts: Int, fixTs: Int) -> [String: Any] {
        var node: [String: Any] = [:]
        let speedVal: Any = speedKmh.map { $0 as Any } ?? NSNull()
        if (t["kind"] as? String) == "stop" {
            node["kind"] = "delivery"
            node["driverName"] = (t["driverName"] as? String) ?? ""
            node["phone"] = phoneVal(t)
            node["driverLat"] = lat
            node["driverLng"] = lng
            node["speedKmh"] = speedVal
            node["ts"] = ts
            node["fixTs"] = fixTs
            node["stopName"] = (t["name"] as? String) ?? ""
            // PATCH discipline: an absent managed key goes as
            // NSNull so it is deleted from the node, never stale.
            node["stopLat"] = (t["stopLat"] as? Double).map { $0 as Any } ?? NSNull()
            node["stopLng"] = (t["stopLng"] as? Double).map { $0 as Any } ?? NSNull()
            node["ahead"] = (t["ahead"] as? Int).map { $0 as Any } ?? NSNull()
            node["etaMins"] = (t["etaMin"] as? Int).map { $0 as Any } ?? NSNull()
            node["lang"] = (t["lang"] as? String) ?? "en"
            node["done"] = false
        } else {
            node["kind"] = "me"
            node["name"] = (t["name"] as? String) ?? "Driver"
            node["phone"] = phoneVal(t)
            node["lat"] = lat
            node["lng"] = lng
            node["speedKmh"] = speedVal
            node["ts"] = ts
            node["fixTs"] = fixTs
            if let v = t["nextName"] as? String, !v.isEmpty { node["nextName"] = v } else { node["nextName"] = NSNull() }
            node["nextLat"] = (t["nextLat"] as? Double).map { $0 as Any } ?? NSNull()
            node["nextLng"] = (t["nextLng"] as? Double).map { $0 as Any } ?? NSNull()
            node["remaining"] = (t["remaining"] as? Int).map { $0 as Any } ?? NSNull()
            node["etaMin"] = (t["etaMin"] as? Int).map { $0 as Any } ?? NSNull()
        }
        return node
    }
}
