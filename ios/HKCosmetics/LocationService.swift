import Foundation
import CoreLocation
import UIKit

/// The always-on fleet tracking service — the heart of this app,
/// mirroring Android's TrackingService.
///
/// Started the moment a person logs in (setup) and never stopped
/// for duty purposes: there is no pause and no off switch (GM
/// requirement). It uses CLLocationManager with Always
/// authorization, background location updates and the
/// significant-change service as a fallback, so iOS keeps it fed
/// with the app closed; when iOS relaunches the app for a location
/// event, the AppDelegate calls [startIfWanted] and tracking
/// resumes from the Keychain identity. The honest limits are in the
/// README: it stops when the phone is off, when location permission
/// is revoked in Settings, or when the user force-quits the app
/// (iOS then waits for the next manual open or a significant-change
/// relaunch, as Apple allows).
///
/// On its own fixes (never through the WebView) it writes:
///  - fleet/<personId>: {id, name, phone, role, lat, lng, speedKmh,
///    moving, battery, ts, online:true, delivering, nextName,
///    remaining, deliveredToday, pinnedToday, liveLinks, day} —
///    about every 12 s or 25 m while idle, every 5 s or 15 m while
///    customer live links are active (v1.4), plus a 60 s heartbeat
///    re-write of the last fix so the GM panel's "connected" state
///    stays truthful while the person stands still. liveLinks (v1.2)
///    lists the person's currently active customer live tokens
///    ([{token, kind, label}] from the page's fleet state) so the
///    GM panel can find and show each link's chat thread.
///  - live/<token> customer nodes via [LiveTargets] while a
///    delivery run shares them (throttled to ≥4 s or ≥10 m since
///    v1.4 — the old ≥8 s/20 m cadence left the customer's truck
///    visibly behind the real vehicle at highway speed).
final class LocationService: NSObject, CLLocationManagerDelegate {
    static let shared = LocationService()

    private let manager = CLLocationManager()
    private(set) var isRunning = false

    private var lastFix: CLLocation?
    private var lastFleetWrite = Date.distantPast
    private var lastFleetLoc: CLLocation?
    private var lastLiveWrite = Date.distantPast
    private var lastLiveLoc: CLLocation?
    private var heartbeat: Timer?

    private override init() {
        super.init()
        manager.delegate = self
        manager.desiredAccuracy = kCLLocationAccuracyBest
        manager.allowsBackgroundLocationUpdates = true
        manager.pausesLocationUpdatesAutomatically = false
        manager.activityType = .automotiveNavigation
        UIDevice.current.isBatteryMonitoringEnabled = true
    }

    // --------------------------------------------------------------
    // Identity + page state (fed by the HKNative bridge)
    // --------------------------------------------------------------

    var wanted: Bool { KeychainStore.identity() != nil }

    func setIdentity(json: String) {
        KeychainStore.setIdentity(json: json)
        startIfWanted()
    }

    func setFleetState(json: String) {
        UserDefaults.standard.set(json, forKey: "hk_fleet_state")
    }

    private func fleetState() -> [String: Any] {
        guard let raw = UserDefaults.standard.string(forKey: "hk_fleet_state"),
              let data = raw.data(using: .utf8),
              let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
        else { return [:] }
        return obj
    }

    // --------------------------------------------------------------
    // Lifecycle
    // --------------------------------------------------------------

    /// Ask for Always authorization (the login screen explains why:
    /// tracking must continue with the app closed), then start.
    func requestAndStart() {
        manager.requestAlwaysAuthorization()
        startIfWanted()
    }

    func startIfWanted() {
        guard wanted else { return }
        manager.startUpdatingLocation()
        manager.startMonitoringSignificantLocationChanges()
        isRunning = true
        startHeartbeat()
        if let last = manager.location {
            lastFix = last
            writeFleet(last, force: true)
        }
    }

    private func startHeartbeat() {
        guard heartbeat == nil else { return }
        heartbeat = Timer.scheduledTimer(withTimeInterval: 60, repeats: true) { [weak self] _ in
            guard let self = self, let fix = self.lastFix else { return }
            self.writeFleet(fix, force: true)
            // v1.5: customer live nodes get the heartbeat too (mirrors
            // Android) — fixTs keeps the viewer honest about age.
            if LiveTargets.hasTargets() {
                let age = Date().timeIntervalSince(fix.timestamp)
                LiveTargets.writeAll(
                    lat: fix.coordinate.latitude, lng: fix.coordinate.longitude,
                    speedKmh: age > 60 ? 0 : self.speedKmh(of: fix),
                    fixTs: Int(fix.timestamp.timeIntervalSince1970 * 1000))
            }
        }
    }

    // --------------------------------------------------------------
    // CLLocationManagerDelegate
    // --------------------------------------------------------------

    func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let loc = locations.last else { return }
        // v1.4: ignore a fix older than the last accepted one so the
        // published position never jumps backwards (mirrors Android).
        if let prev = lastFix, loc.timestamp < prev.timestamp { return }
        lastFix = loc
        writeFleet(loc, force: false)
        maybeWriteLive(loc)
    }

    func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        // Silent: the next fix or the significant-change service retries.
    }

    func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        if wanted { startIfWanted() }
    }

    // --------------------------------------------------------------
    // Writes
    // --------------------------------------------------------------

    private func speedKmh(of loc: CLLocation) -> Int? {
        guard loc.speed >= 0 else { return nil }
        return Int((loc.speed * 3.6).rounded())
    }

    /// Fleet write cadence: ≥12 s apart or ≥25 m moved while idle;
    /// ≥5 s or ≥15 m while customer live links are active (v1.4).
    /// The heartbeat forces a write either way.
    private func writeFleet(_ loc: CLLocation, force: Bool) {
        guard let identity = KeychainStore.identity(),
              let personId = identity["personId"] as? String, !personId.isEmpty else { return }
        let now = Date()
        let fast = LiveTargets.hasTargets()
        if !force, let lastLoc = lastFleetLoc,
           now.timeIntervalSince(lastFleetWrite) < (fast ? 5 : 12),
           lastLoc.distance(from: loc) < (fast ? 15 : 25) {
            return
        }
        lastFleetWrite = now
        lastFleetLoc = loc

        let state = fleetState()
        let batteryLevel = UIDevice.current.batteryLevel
        var node: [String: Any] = [:]
        node["id"] = personId
        node["name"] = (identity["name"] as? String) ?? ""
        node["phone"] = (identity["phone"] as? String) ?? ""
        node["role"] = (identity["role"] as? String) ?? "driver"
        node["lat"] = loc.coordinate.latitude
        node["lng"] = loc.coordinate.longitude
        node["speedKmh"] = speedKmh(of: loc).map { $0 as Any } ?? NSNull()
        node["moving"] = loc.speed >= 1.0
        node["battery"] = batteryLevel >= 0 ? Int((batteryLevel * 100).rounded()) : NSNull()
        node["ts"] = Int(now.timeIntervalSince1970 * 1000)
        node["online"] = true
        node["delivering"] = (state["delivering"] as? Bool) ?? false
        node["nextName"] = (state["nextName"] as? String) ?? ""
        node["remaining"] = (state["remaining"] as? Int) ?? 0
        node["deliveredToday"] = (state["deliveredToday"] as? Int) ?? 0
        node["pinnedToday"] = (state["pinnedToday"] as? Int) ?? 0
        node["liveLinks"] = (state["liveLinks"] as? [[String: Any]]) ?? []
        let fmt = DateFormatter()
        fmt.locale = Locale(identifier: "en_US_POSIX")
        fmt.dateFormat = "yyyy-MM-dd"
        node["day"] = fmt.string(from: now)
        FirebaseClient.put(path: "fleet/\(personId)", node)
    }

    /// Customer live-link writes: ≥4 s apart or ≥10 m moved, targets only.
    private func maybeWriteLive(_ loc: CLLocation) {
        guard LiveTargets.hasTargets() else { return }
        let now = Date()
        if let lastLoc = lastLiveLoc,
           now.timeIntervalSince(lastLiveWrite) < 4,
           lastLoc.distance(from: loc) < 10 {
            return
        }
        lastLiveWrite = now
        lastLiveLoc = loc
        LiveTargets.writeAll(lat: loc.coordinate.latitude, lng: loc.coordinate.longitude, speedKmh: speedKmh(of: loc), fixTs: Int(loc.timestamp.timeIntervalSince1970 * 1000))
    }
}
