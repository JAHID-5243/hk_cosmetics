import UIKit
import WebKit

/// Full-screen WKWebView hosting the shared company page (the same
/// index.html the Android app bundles), plus the native pieces the
/// page cannot do itself:
///
///  - the `HKNative` JavaScript bridge (injected by HKNativeShim.js,
///    forwarded here over the "hkNative" script message handler):
///    speak/stopSpeak, setIdentity, setFleetState, startTracking,
///    isTracking, setLiveTargets/clearLiveTarget, getSharedLocation
///  - shared locations handed to the app (the hkcosmetics:// URL
///    scheme — see AppDelegate): pushed into the page as
///    window.HKOnSharedLocation(json), where the page's agent
///    auto-saves the pin with zero further taps
///  - external links (WhatsApp share links, tel:, …) leave via
///    UIApplication, exactly like the Android WebView hands them to
///    Android intents
class ViewController: UIViewController, WKNavigationDelegate, WKScriptMessageHandler {

    private var webView: WKWebView!
    private var pageLoaded = false
    private var pendingShared: String?

    override func loadView() {
        let config = WKWebViewConfiguration()
        let userContent = WKUserContentController()
        userContent.add(self, name: "hkNative")
        if let shimURL = Bundle.main.url(forResource: "HKNativeShim", withExtension: "js"),
           let shim = try? String(contentsOf: shimURL, encoding: .utf8) {
            userContent.addUserScript(WKUserScript(source: shim, injectionTime: .atDocumentStart, forMainFrameOnly: true))
        }
        config.userContentController = userContent
        config.allowsInlineMediaPlayback = true
        webView = WKWebView(frame: .zero, configuration: config)
        webView.navigationDelegate = self
        webView.scrollView.contentInsetAdjustmentBehavior = .never
        view = webView
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        if let url = Bundle.main.url(forResource: "index", withExtension: "html") {
            webView.loadFileURL(url, allowingReadAccessTo: url.deletingLastPathComponent())
        }
    }

    // --------------------------------------------------------------
    // WKNavigationDelegate
    // --------------------------------------------------------------

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        pageLoaded = true
        pushTrackingState()
        if let pending = pendingShared {
            pendingShared = nil
            pushShared(pending)
        }
    }

    func webView(_ webView: WKWebView,
                 decidePolicyFor navigationAction: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        guard let url = navigationAction.request.url else {
            decisionHandler(.allow)
            return
        }
        if url.isFileURL || url.scheme == "about" {
            decisionHandler(.allow)
            return
        }
        // Links that belong to another app (wa.me / whatsapp:, tel:,
        // geo:, sms:, mailto:) leave via the system; ordinary web
        // links keep loading inside the app.
        let scheme = (url.scheme ?? "").lowercased()
        let host = (url.host ?? "").lowercased()
        if host == "wa.me" || ["whatsapp", "tel", "geo", "sms", "mailto"].contains(scheme) {
            UIApplication.shared.open(url, options: [:], completionHandler: nil)
            decisionHandler(.cancel)
            return
        }
        decisionHandler(.allow)
    }

    // --------------------------------------------------------------
    // WKScriptMessageHandler — the HKNative bridge calls
    // --------------------------------------------------------------

    func userContentController(_ userContentController: WKUserContentController,
                               didReceive message: WKScriptMessage) {
        guard let body = message.body as? [String: Any],
              let method = body["method"] as? String else { return }
        let args = body["args"] as? [Any] ?? []
        func arg(_ i: Int) -> String? { args.count > i ? args[i] as? String : nil }
        switch method {
        case "speak":
            SpeechHelper.speak(arg(0) ?? "", lang: arg(1) ?? "en")
        case "stopSpeak":
            SpeechHelper.stop()
        case "setIdentity":
            if let json = arg(0) { LocationService.shared.setIdentity(json: json) }
        case "setFleetState":
            if let json = arg(0) { LocationService.shared.setFleetState(json: json) }
        case "startTracking":
            LocationService.shared.requestAndStart()
            pushTrackingState()
        case "setLiveTargets":
            if let json = arg(0) { LiveTargets.set(json: json) }
        case "clearLiveTarget":
            if let id = arg(0) { LiveTargets.clear(id: id) }
        case "keepScreenOn":
            // v1.8: screen stays on only while a run/navigation is
            // active on the map page; the page releases it otherwise.
            UIApplication.shared.isIdleTimerDisabled = (args.first as? Bool) == true
        default:
            break
        }
    }

    // --------------------------------------------------------------
    // Shared locations + state pushes into the page
    // --------------------------------------------------------------

    /// Called by the AppDelegate when a location arrives through the
    /// hkcosmetics:// URL scheme. Before the page is ready the JSON
    /// is held (and also exposed via __hkSharedLoc for the page's
    /// own getSharedLocation check); after login the page's agent
    /// auto-saves the pin.
    func handleSharedLocation(json: String) {
        if pageLoaded {
            pushShared(json)
        } else {
            pendingShared = json
            webView?.evaluateJavaScript("window.__hkSharedLoc = \(jsonStringLiteral(json));")
        }
    }

    private func pushShared(_ json: String) {
        webView.evaluateJavaScript(
            "if (window.HKOnSharedLocation) { window.HKOnSharedLocation(\(jsonStringLiteral(json))); }"
        )
    }

    private func pushTrackingState() {
        webView.evaluateJavaScript("window.__hkTracking = \(LocationService.shared.isRunning);")
    }

    /// Encode a Swift string as a JavaScript string literal.
    private func jsonStringLiteral(_ s: String) -> String {
        guard let data = try? JSONSerialization.data(withJSONObject: [s]),
              let text = String(data: data, encoding: .utf8),
              text.hasPrefix("["), text.hasSuffix("]") else { return "\"\"" }
        return String(text.dropFirst().dropLast())
    }
}
