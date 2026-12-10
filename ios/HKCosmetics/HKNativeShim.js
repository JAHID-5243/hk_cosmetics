// HKNative for iOS — injected at document start, before the shared
// page's own scripts run. The page expects a native bridge named
// HKNative (the same API the Android app provides from Kotlin); on
// iOS every call is forwarded to the Swift side over the
// WKScriptMessageHandler named "hkNative". getSharedLocation and
// isTracking are synchronous reads of values the native side keeps
// on window: __hkSharedLoc (a location that arrived before the page
// was ready) and __hkTracking (the service state, pushed after page
// load and on change). Locations arriving later are pushed straight
// into the page as window.HKOnSharedLocation(json).
(function () {
  if (window.HKNative) return;
  function post(method, args) {
    try {
      window.webkit.messageHandlers.hkNative.postMessage({ method: method, args: args || [] });
    } catch (e) { /* native side not ready — drop the call */ }
  }
  window.HKNative = {
    speak: function (text, lang) { post('speak', [String(text || ''), String(lang || 'en')]); },
    stopSpeak: function () { post('stopSpeak', []); },
    setIdentity: function (json) { post('setIdentity', [String(json || '')]); },
    setFleetState: function (json) { post('setFleetState', [String(json || '')]); },
    startTracking: function () { post('startTracking', []); },
    isTracking: function () { return window.__hkTracking === true; },
    setLiveTargets: function (json) { post('setLiveTargets', [String(json || '')]); },
    clearLiveTarget: function (id) { post('clearLiveTarget', [String(id || '')]); },
    keepScreenOn: function (on) { post('keepScreenOn', [on === true]); },
    getSharedLocation: function () { return window.__hkSharedLoc || ''; }
  };
})();
