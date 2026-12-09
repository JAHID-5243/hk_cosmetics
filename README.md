# HK Cosmetics — Delivery & Fleet System

One complete system for Hongkong Cosmetics Trading: every driver and
outdoor salesman carries the company app; the moment a person logs in,
his phone appears live on the GM's panel; deliveries are planned,
auto-ordered and auto-completed by the in-app agent; and each customer
can follow his own delivery live.

## Pieces

| Piece | Folder | What it is |
|---|---|---|
| Driver/Salesman app (Android) | `android/` | Native Kotlin app (`com.hongkongcosmetics.delivery`, label "HK Cosmetics", v1.0) hosting the shared page + an always-on GPS foreground service |
| Driver/Salesman app (iOS) | `ios/` | Swift Xcode project, same bundle id, WKWebView hosting the **same** shared page + a native CLLocationManager service |
| Shared page | `shared/index.html` | The ONE page source (login, map, delivery engine, agent). Copied into both apps — see "One page, two apps" below |
| GM panel | `panel/index.html` | One web page (desktop + mobile): live map of everyone, "Connected now: N", per-person status and today's delivered count |
| Customer viewer | `viewer/index.html` | The page a customer opens from a delivery link: car marker, route line, road names, ETA, done/closed states |

## How it works

```
phone (Android service / iOS location service)
   │  writes its own GPS fixes natively — never through the WebView
   ▼
Firebase Realtime Database
   ├── fleet/<personId>   one node per logged-in person
   └── live/<token>       customer / personal live-tracking links
   ▲ reads                ▲ reads
GM panel (fleet/)         customer viewer (live/<own token> only)
```

- **Login = tracked.** First open: name, phone, role (Driver /
  Salesman) and a self-chosen 4–6 digit PIN (stored hashed on the
  device). That login starts the native tracking service, which then
  runs continuously — app open or closed — with an honest foreground
  notification, a boot receiver and a 15-minute watchdog. There is
  deliberately **no pause and no off switch**.
- **Delivery engine** (ported from the proven v4.8 engine): saved
  pins (map tap, place search, shared locations), Today's Delivery
  planner, OSRM stop ordering with **live re-planning** from the
  current position (>300 m moved / 45 s throttle), **auto-arrival**
  auto-completion (2 fixes within 75 m of the next stop), 🚚 marker
  during runs, per-stop customer links, delivery-leg records and a
  delivered-today counter that is pushed into the fleet node.
- **The automation agent.** A location opened in or shared to the app
  (geo:, Google Maps links incl. `maps.app.goo.gl` / `goo.gl/maps` /
  `google.com/maps`, `share.google`, Waze `/ul` — the Android
  manifest registers intent filters for all of them, so Android
  offers this app in the chooser) is **auto-saved as a pin with zero
  further taps**: auto-named (shared label → reverse-geocoded
  road/area → "Delivery N"), added to Today's Delivery, the active
  run re-plans around it, and the Agent line on the Map page reports
  what the agent did (pin saved, order planned/changed, delivery
  auto-completed, customer links ready).
- **Fleet node** (written natively every ~12 s or 25 m, plus a 60 s
  heartbeat): `{id, name, phone, role, lat, lng, speedKmh, moving,
  battery, ts, online, delivering, nextName, remaining,
  deliveredToday, pinnedToday, day}`. `pinnedToday` counts the new
  pins a phone added that day (manual, search, or the agent's
  auto-pins; a place re-shared within 25 m is deduped and never
  double-counts).
- **Languages:** English + Arabic (RTL) in the app; the customer
  viewer follows the driver's app language (en/ar + bn/hi/ml
  string sets carried over).

## One page, two apps

`shared/index.html` is the only page source. `tools/sync_page.sh`
copies it to `android/app/src/main/assets/index.html` and
`ios/HKCosmetics/index.html`; the Android CI workflow re-copies it at
build time so a `shared/` edit can never ship a stale page. For iOS,
run the script before archiving (or add it as a build phase).

## Go-live: the constants to swap

The code ships with a placeholder database
(`https://hk-cosmetics-live-default-rtdb.firebaseio.com`). Create the
**company's own** free Firebase project, enable Realtime Database,
and set its URL in exactly these places:

1. `shared/index.html` — `HK_FIREBASE_BASE`, and `HK_VIEWER_BASE`
   (the public URL where `viewer/` is hosted, ending in `?id=`)
2. `android/.../HKConfig.kt` — `FB_BASE`
3. `ios/HKCosmetics/HKConfig.swift` — `fbBase`
4. `panel/index.html` — `HK_FIREBASE_BASE`, plus the web-app
   `apiKey` inside `HK_FIREBASE_WEB_CONFIG` (see the password-lock
   go-live steps below)
5. `viewer/index.html` — `FB_BASE`

Then re-run `tools/sync_page.sh`, host `panel/` and `viewer/` (any
static host, e.g. GitHub Pages), and rebuild.

## Go-live: the GM password lock (v1.1)

Since v1.1 the GM panel is **locked**: it shows only a sign-in card
until the GM logs in, and the fleet can only be read with the GM's
own Firebase Auth token. The customer viewer links stay public
(they are unguessable tokens, as before). Do these steps **in this
order** — the new panel must be live BEFORE the hardened rules,
because the old panel fetched the fleet without a token and would
go dark the moment the rules land:

1. **Fill in the panel's web config.** Firebase console → project
   settings → "Your apps" → add/open the **Web app** → copy its
   `apiKey` into `panel/index.html`, `HK_FIREBASE_WEB_CONFIG.apiKey`
   (it is the only blank in that object; the apiKey is an project
   identifier, not a secret). Re-host `panel/`.
2. **Enable Email/Password sign-in.** Firebase console →
   Authentication → Sign-in method → enable **Email/Password**.
3. **Create the GM's admin account.** Authentication → Users →
   Add user, with the GM's own email + a password he chooses.
   Copy the account's **UID**.
4. **Verify** the hosted panel: sign in with the GM account and
   confirm the fleet loads.
5. **LAST — publish the hardened rules.** Take
   `security/rules-v1.1.json`, replace `GM_UID_PLACEHOLDER` with
   the UID from step 3, and publish it as the Realtime Database
   rules. From that moment the fleet is readable only by the GM's
   signed-in panel (the phones keep writing as before, and the
   panel's per-row **Remove** button — how the GM clears test or
   uninstalled phones' last-seen records — works only while he is
   signed in).

The rules in `security/rules-v1.1.json`:

```json
{
  "rules": {
    "fleet": { ".read": "auth != null && auth.uid == 'GM_UID_PLACEHOLDER'", ".write": true },
    "live": { "$id": { ".read": true, ".write": true } },
    ".read": false, ".write": false
  }
}
```

## Building

**Android** — open `android/` in Android Studio, or push to GitHub
and run the **Build HK Cosmetics APK** workflow
(`.github/workflows/build-apk.yml`): it syncs the shared page, builds
`assembleDebug` and uploads `hk_cosmetics_v1.apk` as an artifact. The
app is signed with the fixed keystore `android/hk-cosmetics.keystore`
(debug + release both use it, so updates always install over the old
app).

**iOS** — no Apple account is needed to build or run the code on a
Mac with Xcode. The account is needed only at signing/distribution;
see `ios/README-DISTRIBUTION.md` (TestFlight → Unlisted App Store
link; one company account, $99/year total — not per phone).

## Honest limits

- Tracking stops only when: the phone is **switched off**, **mobile
  data is off** (writes fail silently and resume when data returns),
  **location permission is revoked**, or the app is **force-stopped**
  from system settings (Android) / **force-quit** by the user (iOS —
  iOS then relaunches it on the next significant location change, as
  Apple allows). These are the same limits every GPS tracker app has.
- Android background starts are restricted on Android 12+; the
  battery-optimisation exemption asked once at setup is what lets the
  watchdog revive the service reliably. Some aggressive phone brands
  may still delay a revival until the next app open.
- Routing uses the free OpenStreetMap + OSRM demo servers: routes are
  chosen by distance/time and carry **no live traffic** information.
- The map is OpenStreetMap (free); the only credit shown is
  "© OpenStreetMap contributors".
- The PIN is an app lock stored hashed on the device — it is not
  account security, and "Forgot PIN" on the same phone can reset it
  (by design, so nobody gets locked out of a duty phone).
- iOS verification in this repo is static (no Xcode on the build
  machine): the project file, Info.plist and Swift sources are
  consistency-checked, and the shared page is fully tested headlessly
  — the same page the iOS app hosts.
