# moOde Audio Remote

A minimal iOS / Android app that displays the web UI of one or more
[moOde Audio](https://moodeaudio.org) installations in a native WebView.

Source: <https://github.com/Gjuju/moode-remote-app>

The app contains **no audio logic**: the whole interface is moOde's own. It only stores the
instance addresses, opens the primary instance at startup and shows an error screen when the
server cannot be reached.

- No backend, no account, no telemetry.
- Addresses are kept in the device's local preferences only (Capacitor Preferences).
- The app UI is in English by default and in French on French devices (see *Languages*).

---

## Behaviour

| Situation | Behaviour |
|---|---|
| First launch | "moOde Audio" screen: name (optional), address, second address (optional), volume step (Android only, hidden on iOS), **Save** |
| Next launches | Direct connection to the **primary** instance (★) |
| moOde "m" menu › **Instances (app)** | Instance list: connect, ★ set primary, ▲▼ reorder, ✎ edit/delete, add. Each instance shows its moOde version (from `X-Moode-Server-Ver`, updated at each connection) |
| moOde "m" menu › **Dashboard** › a player | The app switches to that player (added to the list if it is not saved yet) |
| Save (add / edit) | Stored **only after the address is validated**, then the instance is opened |
| Two addresses (e.g. Ethernet + Wi-Fi) | The address that worked last is tried first; if it fails (unreachable, timeout, TLS error, not moOde), the other one is tried |
| Server unreachable | Error screen: **Retry**, **Edit URL**, plus **Other instances** when there are several |
| Pull down from the top of the page | Reloads the current moOde page, as in a browser (see *Pull-to-refresh*) |
| App back in the foreground | The page is told it is visible again (`visibilitychange`); moOde resyncs itself, its connections cut in the background are restarted at once. No automatic reload |
| Android Back | WebView history; otherwise the app goes to the background (moOde UI is kept) |
| Android volume keys | While the moOde UI is displayed: moOde's volume (± the instance's volume step per press, 1 by default, repeated while held). Elsewhere: phone volume as usual |

Only one instance is connected at a time. Switching instance replaces the displayed page and
clears the previous instance's navigation history.

### Address input

- `http://` is added when no scheme is given (`moode.local` → `http://moode.local/`).
- Accepted: `http` and `https`, IPv4, `[IPv6]`, local names (`moode`, `moode.local`), domain /
  DynDNS names, optional port and path.
- Rejected: other schemes, spaces, invalid host names, credentials in the URL, duplicates
  (an address already used by another instance, or the same address twice).
- **Second address** (optional): the same player on another network interface, typically
  Ethernet and Wi-Fi. A 5xx answer does not switch to the other address: the player was reached.
  Each address is verified on its own (*Only moOde is displayed*), and the WebView is locked on the
  one that was opened.

### Error handling

| Case | Detection | Screen |
|---|---|---|
| Network (DNS, connection refused, host unreachable) | iOS `didFailProvisionalNavigation`, Android `onReceivedError` (main document only) | "Unable to reach your moOde server" |
| Timeout | nothing displayed after 30 s | same, with "The server does not respond" |
| HTTPS certificate rejected | TLS error (never bypassed) | same, with a hint about the certificate |
| HTTP 5xx on the main document | response status | "The moOde server returned an error (HTTP 5xx)" |
| HTTP 4xx | — | the server's page is displayed as served (the server is reachable) |

Errors on sub-resources (images, XHR) never trigger the error screen. During the first load an
activity indicator is shown, never a blank screen.

### Languages

English by default, French when the device's preferred language is French.

- Local screens: `www/js/i18n.js` (dictionaries `en` / `fr`), `data-i18n*` attributes in
  `index.html`, `t('key')` in `app.js`. `npm test` checks that every language has the same keys and
  that every key used exists. To add a language, add a dictionary with the same keys.
- iOS: `NSLocalNetworkUsageDescription` in `ios/App/App/{en,fr}.lproj/InfoPlist.strings`
  (`Info.plist` holds the English default).
- Android plugin: `plugins/moode-webview/android/src/main/res/values{,-fr}/moode_strings.xml`.
- The "Instances (app)" entry injected into moOde's menu stays in English, like moOde's UI.

### Hardware volume keys (Android)

While the moOde UI is displayed, the volume keys change **moOde's** volume instead of the phone's
(`MainActivity.dispatchKeyEvent` → `MoodeWebViewPlugin.handleKeyEvent`):

- each press changes the volume by the instance's **volume step** (1 to 10, default 1, set in the
  instance form);
- every step goes through moOde's REST API, `command/?cmd=set_volume -up N` / `-dn N`, on the
  verified origin. moOde routes it to the right place (`vol.sh` for DAC / MPD / CamillaDSP, or the
  active renderer when its volume is controllable), so the volume stays in sync between them.
  (The UI's own +/- buttons use `playback.php?cmd=upd_volume`, which does not handle renderers.)
- moOde's UI updates itself from moOde's own notifications;
- holding a key repeats the step every 120 ms; steps pressed while a request is in flight are
  grouped into the next request (`-up N`), so `vol.sh` calls never pile up;
- on the local screens (instances, error) and when the app is in the background, the keys control
  the phone volume as usual.

iOS has no public API to intercept the volume buttons, so this is Android only.

### Only moOde is displayed

Before an instance is shown, the **prod (release) build** checks that the server really is moOde
(the dev build skips this check, see *Build environments*):

1. **`X-Moode-Server: moOde` HTTP header**, sent by moOde's nginx with every response, together
   with `X-Moode-Server-Ver` (moOde release, e.g. `10.3.8`). Provided by moOde builds that include
   the `feat/moode-server-header` change: `add_header` in `etc/nginx/moode-locations.conf` (and on
   the HTTP → HTTPS redirect), the version line being generated by `worker.php` into
   `/etc/nginx/moode-version.conf` at startup. The app only requires `X-Moode-Server` to be present.
2. **Fallback for moOde versions without the header**: moOde's read-only REST API
   `command/?cmd=get_volume` must answer its JSON (`{"volume": …}`).

| | Android | iOS |
|---|---|---|
| When | native request **before** anything is loaded in the WebView (the system WebView does not expose response headers) | header read on the navigation response, before display; REST fallback run in an isolated JS world while the page is still hidden |
| Redirects | followed by the check (HTTP → HTTPS, DynDNS), their origins are allowed | same |

A server that is not moOde gets a dedicated error screen ("This server is not a moOde server").
Once verified, the WebView is **locked on the verified origin(s)** (`host:port`): redirects and
scripted navigations to any other origin are blocked; a link tapped by the user opens in the
system browser. The Dashboard's "open this player" action is only accepted from a verified page,
and the player is itself verified when the app switches to it.

### Pull-to-refresh

Pulling down reloads the current page of the connected instance, like a mobile browser, but
**only when the touched content is at its top**. moOde scrolls most of its views inside their own
containers (library, queue, Configure pages), not the document, so at each touch the app asks the
page what is under the finger:

- the document and every scrolled container under the finger must be at their top: otherwise the
  gesture just scrolls the list back up;
- never on controls that are dragged: volume and time knobs, sliders, form fields
  (`input`, `canvas`, elements whose id/class contains `knob` or `slider`).

The reload is a GET of the current address (a page shown after a Configure form submission is not
posted again), on the same verified origin, with the same lock. Android: `SwipeRefreshLayout`;
iOS: `UIRefreshControl` on the WebView's scroll view, with the same check.

### Background and foreground

While the phone sleeps, moOde's page misses the changes moOde pushes (renderer on/off, metadata).
The app forwards its pause/resume to the moOde WebView (Android `WebView.onPause()/onResume()`;
WKWebView does it by itself), so the page gets `visibilitychange` → `visible` on return and moOde
resyncs from its own `visChange()` handler. The page is deliberately **not** reloaded on each
return: it is slow and loses the position in the library; pull-to-refresh is there when needed.

moOde's page keeps two long-polls open (`engine-mpd.php`, `engine-cmd.php`). In the background
the system cuts their connections, but the page only notices several seconds after coming back
(about 9 s measured on Android before moOde reconnected). A script injected at document start
tracks these requests and, when the page is visible again after at least 3 s away, aborts them:
moOde reconnects through its usual error path (its own 3 s retry delay) and reloads the status.

### Links

- Links to the instance (verified origins, including after an HTTP→HTTPS redirect): stay in the WebView.
- Players listed in moOde's Dashboard: open **in the app** (instance switch).
- A user-tapped link to another site, `target="_blank"`, `window.open()`: system browser.
  (moOde only uses these for external pages: tutorials, radio station home pages, MPD HTTP stream.)
- **Web SSH** (m › Configure › System › Security › Web SSH › Open): system browser. It is a separate
  service (Shellinabox, `http://<host>:4200`), so another origin than the moOde UI; it works there
  exactly as without the app. The app needs neither HTTPS nor a certificate for it or for the UI.
- `mailto:`, `tel:`…: matching system app.
- Downloads: handed to the system browser (see *Limitations*).

---

## Architecture

```
moode-audio-remote/
├── www/                         Local screens (vanilla HTML/CSS/JS, no bundler)
│   ├── index.html               Instance list, form, error screen
│   ├── css/app.css
│   └── js/
│       ├── capacitor.js         Copied from @capacitor/core by `npm install` (git-ignored)
│       ├── i18n.js              Translations (en default, fr), unit-tested with Node
│       ├── url.js               Address validation / normalization (unit-tested with Node)
│       └── app.js               Storage (Preferences), screen flow, native events
├── plugins/moode-webview/       Local Capacitor plugin (auto-registered by `cap sync`)
│   ├── android/…/MoodeWebViewPlugin.java
│   ├── ios/Sources/MoodeWebViewPlugin/MoodeWebViewPlugin.swift
│   └── Package.swift            SPM package for iOS
├── android/                     Android Studio project (generated by Capacitor, then configured)
├── ios/                         Xcode project (generated by Capacitor, then configured)
├── test/                      url.test.js, i18n.test.js (`npm test`)
└── capacitor.config.json
```

### Two WebViews

1. **Capacitor WebView**: only displays the local screens (`www/`). It has access to the plugins.
2. **moOde WebView** (`MoodeWebView` plugin): a native `WKWebView` / `android.webkit.WebView`
   created by the plugin and laid over the first one. It loads the moOde instance.

Why moOde is not loaded directly in the Capacitor WebView:

- the address is chosen by the user, whereas Capacitor's `allowNavigation` list is fixed at build time;
- the remote moOde page would get access to the Capacitor bridge (native plugins), which is not
  desirable for remote content;
- native code is needed anyway for the settings access, fine-grained error detection
  (network / TLS / HTTP), the Android Back button, external links and file uploads.

Plugin JS API: `open({url})`, `show() → {shown}`, `moveToBackground()` (Android).
Events: `loadError {kind, code, message, status, url}`, `settingsRequested`, `openInstance {url, name}`, `verified {url, version}`, `backButton` (Android).

The plugin is a local npm package (`"moode-webview": "file:./plugins/moode-webview"`), so
`cap sync` registers it on both platforms: no manual change to the Xcode project, `MainActivity`
or the storyboard.

### Storage

A single Capacitor Preferences key, `moode.instances`:

```json
{ "items": [ { "id": "…", "name": "Living room", "url": "http://192.168.1.20/", "url2": "http://192.168.1.21/",
                "lastUrl": "http://192.168.1.21/", "volumeStep": 2, "version": "10.3.8" } ], "primaryId": "…" }
```

Array order is display order. `url2` (second address), `lastUrl` (the address that worked
last, tried first) and `volumeStep` (absent = 1) are optional. `version` is the moOde release reported by the server at the last
connection (absent for moOde versions without `X-Moode-Server-Ver`, and cleared when the address changes).
There is always exactly one primary instance when the list is not
empty (if it is deleted, the first instance in the list becomes primary).

### Cookies and web storage

- iOS: `WKWebsiteDataStore.default()` (persistent).
- Android: `CookieManager` (persistent, flushed to disk on pause), DOM storage enabled.

### Safe areas, orientation

- iOS: the moOde WebView is full screen. moOde declares `viewport-fit=cover` and uses
  `env(safe-area-inset-*)`, so it handles the notch and home indicator itself.
- Android: the moOde WebView is natively inset from the system bars and display cutout, which
  works whatever the system WebView version.
- Local screens: `env(safe-area-inset-*)` on iOS, `--safe-area-inset-*` variables injected by
  Capacitor on Android.
- All orientations are allowed; the Android activity is not recreated on rotation.

### Network and security

| | iOS (`Info.plist`) | Android |
|---|---|---|
| HTTP | `NSAllowsArbitraryLoadsInWebContent`: exception limited to web content | `network_security_config.xml`: `cleartextTrafficPermitted="true"` |
| Local network | `NSAllowsLocalNetworking` + `NSLocalNetworkUsageDescription` (iOS 14+ prompt) | `INTERNET` permission |
| TLS | system validation untouched | validation untouched; **user-installed** CAs are trusted |

The exceptions cannot be limited to specific domains because moOde addresses (LAN IP, `.local`,
DynDNS) are entered by the user. TLS errors are **never** ignored.

**HTTPS with a self-signed certificate (moOde HTTPS mode)**: install the moOde certificate on
the device, as you would for a browser.
- iOS: install the profile, then *Settings › General › About › Certificate Trust Settings* → enable full trust.
- Android: *Settings › Security › Encryption & credentials › Install a certificate › CA certificate*.

### Privacy

- No request is sent anywhere other than the configured moOde instance.
- Android: `allowBackup="false"`, addresses are not included in Google backups.
- iOS: preferences live in `UserDefaults` (included in device backups, like any app data).

---

## Compatibility

Theoretical minimums, set by Capacitor 8 and the APIs used by the app:

| | Minimum | Notes |
|---|---|---|
| Android | **7.0 Nougat (API 24)** | `minSdkVersion 24` (Capacitor 8). Target: Android 16 (API 36). All native APIs used exist since API 24. |
| Android System WebView | **60** | Capacitor's minimum. On Android 7+ the WebView is updated through Google Play, independently of the Android version: keep it up to date. |
| iOS / iPadOS | **15.0** | Capacitor 8 deployment target. |
| moOde | any version with the REST API (`command/?cmd=get_volume`) | Identified faster (no extra request) when it sends `X-Moode-Server`; the version is shown when it also sends `X-Moode-Server-Ver`. |

Actually tested on Android **7.0** (API 24 emulator, WebView 69), **16** (API 36 emulator) and
**17** (Xiaomi phone). Not built yet on iOS.

## Requirements

| Tool | Version |
|---|---|
| Node.js | 22 or later (tested with 24) |
| Capacitor | 8.6.2 (versions pinned in `package.json`) |
| Android | Recent Android Studio, JDK 21 to 25 (tested with 25), SDK 36 (minSdk 24 = Android 7), Gradle 9.5.1 (wrapper) |
| iOS | macOS + Xcode 26 or later, iOS 15 minimum. Dependencies via Swift Package Manager (no CocoaPods) |

## Setup

```bash
git clone https://github.com/Gjuju/moode-remote-app.git
cd moode-remote-app
npm install        # dependencies, link to plugins/moode-webview, copies capacitor.js into www/js/
npm run sync       # copies www/ into the native projects and registers the plugins
npm test           # address validation tests
```

Run `npm run sync` again after any change to `www/`, `capacitor.config.json` or the plugin.

Without a bundler, the local page loads `@capacitor/core`'s browser build (`www/js/capacitor.js`):
the native bridge alone does not provide `Capacitor.registerPlugin()`.

### Build environments: dev and prod

The build type selects the environment; nothing else differs between them.

| | dev | prod |
|---|---|---|
| Android | `assembleDebug` (`moode-remote.apk`) | `assembleRelease` / `bundleRelease` |
| iOS (Xcode configuration) | Debug (Run) | Release (Archive) |
| moOde check (*Only moOde is displayed*) | **skipped**: any server reached opens (fake or development server) | `X-Moode-Server` header, else REST fallback |

Everything else is identical: redirects are followed and the WebView stays locked on the loaded
origin(s), errors (network, timeout, TLS, 5xx) are reported the same way, and the version shown
in the list still comes from `X-Moode-Server-Ver` when the server sends it.

Where it is set:
- Android: `resValue "bool", "moode_verify_server"` per build type in `android/app/build.gradle`
  (the plugin's default, `plugins/moode-webview/android/src/main/res/values/moode_config.xml`, is `true`).
- iOS: build setting `MOODE_VERIFY_SERVER` (`NO` in Debug, `YES` in Release) of the App target,
  passed to the plugin through `MoodeVerifyServer` in `Info.plist`. A missing or other value keeps the check.

Never distribute a dev build: it displays any web server.

## Android

### Development

```bash
npx cap open android     # opens Android Studio → Run
# or from the command line:
cd android && ./gradlew assembleDebug
# → android/app/build/outputs/apk/debug/moode-remote.apk
```

The Gradle wrapper is pinned to 9.5.1: it is the latest version that both runs on JDK 25
(Gradle 9.1+) and works with the Android Gradle Plugin 8.13 used by Capacitor 8 (Gradle 9.6+
removed an internal API it relies on). Decline IDE suggestions to upgrade the wrapper.

### Release build

1. Create a signing key (once, keep it safe):
   ```bash
   keytool -genkeypair -v -keystore moode-release.jks -alias moode -keyalg RSA -keysize 4096 -validity 10000
   ```
2. Create `android/keystore.properties` (git-ignored):
   ```properties
   storeFile=../moode-release.jks
   storePassword=…
   keyAlias=moode
   keyPassword=…
   ```
   `storeFile` is relative to the `android/` folder.
3. Build:
   ```bash
   cd android
   ./gradlew bundleRelease     # AAB for Google Play → app/build/outputs/bundle/release/
   ./gradlew assembleRelease   # signed APK          → app/build/outputs/apk/release/moode-remote-release.apk
   ```
   Without `keystore.properties`, the release build is signed with the local **debug key**
   (`~/.android/debug.keystore`): a prod build for your own devices, installable over a debug
   build without losing data. Use your own key for anything you distribute: stores reject debug
   signatures, and every update must be signed with the same key.

Versioning: `versionCode` / `versionName` in `android/app/build.gradle`.

## iOS

### Development

```bash
npx cap open ios         # opens ios/App/App.xcodeproj
```

In Xcode: **App** target › *Signing & Capabilities* › select your *Team* (and change the
*Bundle Identifier* `org.moodeaudio.remote` if needed), then Run. Swift packages (Capacitor,
Preferences, local plugin) are resolved automatically.

On first access to the local network iOS asks for permission: if the first load fails while the
prompt is displayed, tap **Retry** after accepting.

### Release build

1. Xcode › *Product › Archive* (destination: *Any iOS Device*).
2. *Organizer* › *Distribute App* › App Store Connect / Ad Hoc / Enterprise.

From the command line:

```bash
cd ios/App
xcodebuild -project App.xcodeproj -scheme App -configuration Release \
  -destination 'generic/platform=iOS' -archivePath build/App.xcarchive archive
xcodebuild -exportArchive -archivePath build/App.xcarchive \
  -exportOptionsPlist ExportOptions.plist -exportPath build/export
```

(`ExportOptions.plist` depends on your account: method `app-store-connect`, `ad-hoc`… Xcode can
generate it during a first manual export.)

Versioning: *Marketing Version* / *Current Project Version* of the App target.

---

## Design choices and limitations

- **Access to the instance list**: after each page load, a small script adds an
  "Instances (app)" entry to moOde's "m" menu (present on every moOde page) and routes the
  Dashboard's player links to the app. The script talks to the app only through `moode-remote://`
  navigations intercepted natively: no JavaScript bridge is exposed to the page. If the menu cannot
  be found (non-moOde page, other moOde version, 4xx page), a small ⚙ button appears at the top
  centre as a fallback.
- **Dashboard players** are matched against saved instances by host/IP or by name (`moode` ↔
  `moode.local`); unknown players are added to the list under their moOde name.
- **Cancel / Close** in the settings screens: added to go back to the
  instance without reloading it (iOS has no Back button).
- **Android Back with no history**: the app goes to the background instead of closing, so the
  moOde UI stays as it was.
- **Downloads** (configuration backup, logs, certificate): handed to the system browser. Downloads
  produced by a POST form, such as moOde's backup, just reopen the page there: run the backup
  from the browser in that case.
- **File uploads** (`<input type="file">`: radio logos, restore, certificate): supported (native on
  iOS, system file picker on Android).
- **HTTP authentication (Basic/Digest)** in front of moOde, e.g. a DynDNS reverse proxy: not
  handled (moOde itself does not use it).
- **Android 17+**: upcoming local network protection will require an extra permission once
  `targetSdk` moves to 37. Nothing to do with `targetSdk 36`.

## Acceptance scenarios

Verified on an Android 16 emulator (API 36) against local test servers: 1–8, 13, HTTP, LAN IP,
5xx / 4xx handling, 30 s timeout, cookie persistence across restarts, history reset when switching
instance, external `target="_blank"` link, rotation, signed release APK/AAB. Not verifiable here:
the iOS build (needs macOS/Xcode), `.local` mDNS resolution, DynDNS and HTTPS against a real moOde.

1. First launch → configuration screen.
2. Valid address → saved, then opened.
3. Close / reopen the app → automatic connection to the primary instance.
4. "m" menu › Instances (app) → ✎ → edit the address.
5. New address → the new instance loads.
6. Server stopped → error screen.
7. **Retry** → new connection attempt.
8. **Edit URL** → form of the failing instance.
9–12. LAN IP, `.local` name, DynDNS, HTTP and HTTPS.
13. Several instances: ★ primary, ▲▼ order, connecting to another instance from the list.
14. Instance with two addresses, the one that worked last unreachable → the other one opens, and
    is tried first at the next connection.
15. Volume step set to N (Android) → each volume key press changes moOde's volume by N.
16. Pull down at the top of a page → reload. Pull down in a scrolled list → the list scrolls, no
    reload. Dragging the volume knob down → no reload.
17. App sent to the background and back → the page goes `hidden` then `visible`, without reload.
