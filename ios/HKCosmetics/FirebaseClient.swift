import Foundation

/// Minimal Firebase Realtime Database writer (REST PUT + PATCH),
/// shared by the fleet tracking writes and the customer live-link
/// writes. A failed write is silent by design: the next GPS fix
/// retries, and readers simply keep seeing the last known position
/// meanwhile.
///
/// PUT replaces a node outright (fleet nodes, the terminal delivery
/// "done" write). PATCH merges one level: the keys in the body are
/// set, keys whose value is NSNull are deleted, and every other
/// child of the node is left alone — the customer live-link position
/// writes use PATCH (v1.2) so a node's chat child survives every
/// GPS fix while the position keys stay exactly the managed set.
///
/// v1.6 tombstones: when a delivery finishes, its path
/// ("live/<token>") is tombstoned — in-flight tasks for it are
/// cancelled and later writes dropped — so a position PATCH can
/// never land after the page's terminal "done" PUT and resurrect
/// the node as done:false. Customer tokens are random and never
/// reused; the personal "me" token is never tombstoned.
enum FirebaseClient {
    private static let lock = NSLock()
    private static var tombstones: [String] = []
    private static var inFlight: [String: [URLSessionDataTask]] = [:]

    static func tombstone(path: String) {
        lock.lock()
        if !tombstones.contains(path) {
            tombstones.append(path)
            if tombstones.count > 200 { tombstones.removeFirst(tombstones.count - 200) }
        }
        let tasks = inFlight.removeValue(forKey: path) ?? []
        lock.unlock()
        tasks.forEach { $0.cancel() }
    }

    private static func isTombstoned(_ path: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return tombstones.contains(path)
    }

    static func put(path: String, _ node: [String: Any]) {
        write(method: "PUT", path: path, node)
    }

    static func patch(path: String, _ node: [String: Any]) {
        write(method: "PATCH", path: path, node)
    }

    private static func write(method: String, path: String, _ node: [String: Any]) {
        if isTombstoned(path) { return }
        guard let url = URL(string: HKConfig.fbBase + "/" + path + ".json") else { return }
        var req = URLRequest(url: url)
        req.httpMethod = method
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = try? JSONSerialization.data(withJSONObject: node)
        var task: URLSessionDataTask?
        task = URLSession.shared.dataTask(with: req) { _, _, _ in
            lock.lock()
            if let t = task, var arr = inFlight[path] {
                arr.removeAll { $0 === t }
                inFlight[path] = arr.isEmpty ? nil : arr
            }
            lock.unlock()
        }
        guard let t = task else { return }
        lock.lock()
        if tombstones.contains(path) {
            lock.unlock()
            return
        }
        inFlight[path, default: []].append(t)
        lock.unlock()
        t.resume()
    }
}
