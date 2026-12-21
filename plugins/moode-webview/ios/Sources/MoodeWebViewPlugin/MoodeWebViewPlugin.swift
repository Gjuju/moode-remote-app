import UIKit
import WebKit
import Capacitor

/// Displays the moOde web UI in a dedicated WKWebView laid over the Capacitor WebView.
///
/// The Capacitor WebView only hosts the local screens (instances, error). The moOde page never
/// gets access to the Capacitor bridge. Only one moOde instance is loaded at a time.
///
/// Only a moOde server is ever displayed: the main response must carry moOde's X-Moode-Server
/// header (or, for versions without it, the page must answer moOde's REST API). The WebView then
/// stays locked on the verified host(s).
/// The dev (Debug) build skips the moOde check: Info.plist MoodeVerifyServer = $(MOODE_VERIFY_SERVER) = NO.
///
/// JS API:  open({url, volumeStep}), show() -> {shown}, moveToBackground() (no-op on iOS)
///          volumeStep is ignored: no volume key handling on iOS.
/// Pull-to-refresh reloads the current moOde page, only when the touched content is at its top.
/// Background/foreground: WKWebView itself fires visibilitychange on the page (moOde resyncs then);
/// moOde's long-polls cut while in the background are restarted at once (resyncJS).
/// Events:  loadError {kind, code, message, status, url}, settingsRequested {},
///          openInstance {url, name} (player tapped in moOde's Dashboard),
///          verified {url, version} (server identified as moOde; version from X-Moode-Server-Ver)
@objc(MoodeWebViewPlugin)
public class MoodeWebViewPlugin: CAPPlugin, CAPBridgedPlugin, WKNavigationDelegate, WKUIDelegate {
    public let identifier = "MoodeWebViewPlugin"
    public let jsName = "MoodeWebView"
    public let pluginMethods: [CAPPluginMethod] = [
        CAPPluginMethod(name: "open", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "show", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "moveToBackground", returnType: CAPPluginReturnPromise)
    ]

    /// Max time between the start of a page load and its first visible content.
    private let loadTimeout: TimeInterval = 30
    /// moOde default theme background, avoids white flashes.
    private let background = UIColor(red: 32 / 255, green: 32 / 255, blue: 32 / 255, alpha: 1)

    private var container: UIView?
    private var webView: WKWebView?
    private var spinner: UIActivityIndicatorView?
    private var settingsButton: UIButton?

    private var homeURL: URL?
    /// True once the current instance displayed a page without error.
    private var hasContent = false
    /// An error was already reported for the current navigation.
    private var errorReported = false
    private var timeoutTimer: Timer?

    /// Scheme used by the injected script to talk to the app (no JS bridge is exposed to the page).
    private let appScheme = "moode-remote"

    /// HTTP header sent by moOde's nginx on every response (identifies a moOde server).
    private let moodeHeader = "X-Moode-Server"
    /// moOde release (e.g. 10.3.8), sent along with moodeHeader by recent moOde versions.
    private let moodeVersionHeader = "X-Moode-Server-Ver"
    /// Origins ("host:port") of the verified moOde server (configured URL + the URLs it redirected to).
    private var allowedHosts = Set<String>()
    /// Only display a server identified as moOde. False in the dev build only (MoodeVerifyServer = NO);
    /// any other value, or a missing key, keeps the check.
    private let verifyServer = (Bundle.main.object(forInfoDictionaryKey: "MoodeVerifyServer") as? String)?
        .uppercased() != "NO"
    /// The current instance was identified as moOde.
    private var isVerified = false
    /// No moOde header: the REST API is checked once the page is loaded (still hidden).
    private var needsProbe = false

    /// A pull may start for the current drag (answer of pullGuardJS at the touched point).
    private var pullAllowed = false
    /// Incremented at each drag start: a late answer for an earlier drag is ignored.
    private var pullTouch = 0

    /// Run when a drag starts on the moOde page, at the touched point (CSS pixels = points): true when
    /// a pull down there may reload the page, as in a browser. moOde scrolls its views inside their own
    /// containers, so the page and every scrolled container under the finger must be at their top;
    /// never on dragged controls (knobs, sliders, form fields). Keep in sync with the Android plugin.
    private static let pullGuardJS = """
        var root = document.scrollingElement;
        if (root && root.scrollTop > 0) return false;
        for (var el = document.elementFromPoint(x, y); el && el.nodeType === 1; el = el.parentElement) {
          if (el.scrollTop > 0) return false;
          if (/^(INPUT|SELECT|TEXTAREA|CANVAS|VIDEO|AUDIO)$/.test(el.tagName) || el.isContentEditable) return false;
          var name = el.id + ' ' + (typeof el.className === 'string' ? el.className : '');
          if (/knob|slider/i.test(name)) return false;
        }
        return true;
        """

    /// Fallback check for moOde versions without the header. Runs in an isolated JS world,
    /// so the page cannot tamper with fetch(). Keep the path in sync with the Android plugin.
    private static let probeJS = """
        const controller = new AbortController();
        const timer = setTimeout(() => controller.abort(), 10000);
        try {
          const response = await fetch('command/?cmd=get_volume', { credentials: 'same-origin', signal: controller.signal });
          if (!response.ok) return false;
          const data = await response.json();
          return data !== null && typeof data === 'object' && 'volume' in data;
        } catch (e) {
          return false;
        } finally {
          clearTimeout(timer);
        }
        """

    /// Injected into moOde pages after each load. Keep in sync with the Android plugin.
    /// - adds an "Instances (app)" entry to moOde's "m" menu
    /// - makes the players listed in moOde's Dashboard open in the app instead of Safari
    /// Returns true when the menu entry is present.
    private static let integrationJS = """
        (function () {
          if (!window.__moodeRemote) {
            window.__moodeRemote = true;
            document.addEventListener('click', function (e) {
              var a = e.target && e.target.closest ? e.target.closest('a[data-ipaddr]') : null;
              if (!a || a.classList.contains('disabled') || !/^https?:/i.test(a.href)) return;
              e.preventDefault();
              e.stopImmediatePropagation();
              location.href = 'moode-remote://open?url=' + encodeURIComponent(a.href) +
                '&name=' + encodeURIComponent(a.getAttribute('data-host') || '');
            }, true);
          }
          if (document.getElementById('moode-remote-instances')) return true;
          var menu = document.querySelector('ul[aria-labelledby="menu-settings"]');
          if (!menu) return false;
          var li = document.createElement('li');
          li.id = 'moode-remote-instances';
          var link = document.createElement('a');
          link.href = '#notarget';
          link.innerHTML = '<i class="fa-solid fa-sharp fa-list sx"></i>Instances (app)';
          link.addEventListener('click', function (e) {
            e.preventDefault();
            var dropdown = menu.closest('.dropdown');
            if (dropdown) dropdown.classList.remove('open');
            location.href = 'moode-remote://instances';
          });
          li.appendChild(link);
          var header = menu.querySelector('#menu-header-player-name');
          menu.insertBefore(li, header ? header.nextSibling : menu.firstChild);
          return true;
        })();
        """

    /// Injected at document start. Keep in sync with the Android plugin (RESYNC_JS).
    /// moOde keeps two long-polls open (engine-mpd.php, engine-cmd.php). While the app is in the
    /// background the system cuts their connections, but the page only notices several seconds
    /// after coming back. On return after a few seconds away, they are aborted: moOde's error path
    /// then reconnects them at once (plus its 3 s delay) and reloads the full status.
    private static let resyncJS = """
        (function () {
          if (window.__moodeRemoteResync) return;
          window.__moodeRemoteResync = true;
          var LONG_POLL = /(^|[/])engine-(mpd|cmd)[.]php/;
          var MIN_AWAY_MS = 3000;
          var inFlight = new Set();
          var hiddenAt = document.visibilityState === 'hidden' ? Date.now() : 0;
          var open = XMLHttpRequest.prototype.open, send = XMLHttpRequest.prototype.send;
          XMLHttpRequest.prototype.open = function (method, url) {
            this.__moodeLongPoll = LONG_POLL.test(String(url));
            return open.apply(this, arguments);
          };
          XMLHttpRequest.prototype.send = function () {
            var xhr = this;
            if (xhr.__moodeLongPoll) {
              inFlight.add(xhr);
              xhr.addEventListener('loadend', function () { inFlight.delete(xhr); });
            }
            return send.apply(this, arguments);
          };
          document.addEventListener('visibilitychange', function () {
            if (document.visibilityState === 'hidden') {
              hiddenAt = Date.now();
              return;
            }
            var away = hiddenAt ? Date.now() - hiddenAt : 0;
            hiddenAt = 0;
            if (away < MIN_AWAY_MS) return;
            var stale = Array.from(inFlight);
            inFlight.clear();
            stale.forEach(function (xhr) { xhr.abort(); });
          });
        })();
        """

    // MARK: - JS methods

    @objc func open(_ call: CAPPluginCall) {
        guard let string = call.getString("url"),
              let url = URL(string: string),
              let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https",
              let host = url.host, !host.isEmpty else {
            call.reject("Invalid URL")
            return
        }
        DispatchQueue.main.async {
            self.ensureContainer()
            // WKWebView history cannot be cleared: a new instance gets a fresh WebView
            // (same persistent data store, so cookies and storage are kept).
            if self.webView == nil || self.homeURL != url {
                self.createWebView()
            }
            self.homeURL = url
            self.hasContent = false
            self.errorReported = false
            self.isVerified = false
            self.needsProbe = false
            self.allowedHosts = [Self.origin(url) ?? host.lowercased()]
            self.webView?.stopLoading()
            self.webView?.isHidden = true // shown once verified as moOde
            self.settingsButton?.isHidden = true
            self.setVisible(true)
            self.spinner?.startAnimating()
            self.webView?.load(URLRequest(url: url))
            call.resolve()
        }
    }

    @objc func show(_ call: CAPPluginCall) {
        DispatchQueue.main.async {
            let canShow = self.webView != nil && self.hasContent
            if canShow { self.setVisible(true) }
            call.resolve(["shown": canShow])
        }
    }

    /// Android only (system Back button). iOS has no equivalent: no-op.
    @objc func moveToBackground(_ call: CAPPluginCall) {
        call.resolve()
    }

    // MARK: - Views

    private func ensureContainer() {
        guard container == nil, let parent = bridge?.viewController?.view else { return }

        let view = UIView()
        view.backgroundColor = background
        view.isHidden = true
        view.translatesAutoresizingMaskIntoConstraints = false
        parent.addSubview(view)
        NSLayoutConstraint.activate([
            view.topAnchor.constraint(equalTo: parent.topAnchor),
            view.bottomAnchor.constraint(equalTo: parent.bottomAnchor),
            view.leadingAnchor.constraint(equalTo: parent.leadingAnchor),
            view.trailingAnchor.constraint(equalTo: parent.trailingAnchor)
        ])

        let spinner = UIActivityIndicatorView(style: .large)
        spinner.color = .lightGray
        spinner.hidesWhenStopped = true
        spinner.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(spinner)
        NSLayoutConstraint.activate([
            spinner.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            spinner.centerYAnchor.constraint(equalTo: view.centerYAnchor)
        ])

        let button = UIButton(type: .system)
        button.isHidden = true // fallback only, see integrationJS
        button.setImage(UIImage(systemName: "gearshape.fill"), for: .normal)
        button.tintColor = .white
        button.backgroundColor = UIColor.black.withAlphaComponent(0.4)
        button.alpha = 0.6
        button.layer.cornerRadius = 18
        let french = Locale.preferredLanguages.first?.lowercased().hasPrefix("fr") == true
        button.accessibilityLabel = french ? "Instances moOde" : "moOde instances"
        button.translatesAutoresizingMaskIntoConstraints = false
        button.addTarget(self, action: #selector(settingsTapped), for: .touchUpInside)
        view.addSubview(button)
        NSLayoutConstraint.activate([
            button.widthAnchor.constraint(equalToConstant: 36),
            button.heightAnchor.constraint(equalToConstant: 36),
            // Top centre, in the empty middle of moOde's header bar.
            button.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            button.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 6)
        ])

        container = view
        self.spinner = spinner
        settingsButton = button
    }

    private func createWebView() {
        isVerified = false
        guard let container = container else { return }
        if let old = webView {
            old.stopLoading()
            old.navigationDelegate = nil
            old.uiDelegate = nil
            old.removeFromSuperview()
        }

        let config = WKWebViewConfiguration()
        config.websiteDataStore = .default() // persistent cookies / localStorage
        config.allowsInlineMediaPlayback = true
        config.preferences.javaScriptCanOpenWindowsAutomatically = false
        // Before moOde's scripts run, so that its first long-polls are tracked too.
        config.userContentController.addUserScript(
            WKUserScript(source: Self.resyncJS, injectionTime: .atDocumentStart, forMainFrameOnly: true))

        let web = WKWebView(frame: .zero, configuration: config)
        web.navigationDelegate = self
        web.uiDelegate = self
        web.allowsBackForwardNavigationGestures = true
        web.isOpaque = false
        web.backgroundColor = background
        web.scrollView.backgroundColor = background
        // moOde uses viewport-fit=cover and env(safe-area-inset-*): let it handle the safe areas.
        web.scrollView.contentInsetAdjustmentBehavior = .never
        web.translatesAutoresizingMaskIntoConstraints = false

        // Pull-to-refresh, guarded by pullGuardJS (see onPan / onPullToRefresh).
        let refresh = UIRefreshControl()
        refresh.tintColor = .lightGray
        refresh.addTarget(self, action: #selector(onPullToRefresh(_:)), for: .valueChanged)
        web.scrollView.refreshControl = refresh
        web.scrollView.alwaysBounceVertical = true
        web.scrollView.panGestureRecognizer.addTarget(self, action: #selector(onPan(_:)))

        container.insertSubview(web, at: 0)
        NSLayoutConstraint.activate([
            web.topAnchor.constraint(equalTo: container.topAnchor),
            web.bottomAnchor.constraint(equalTo: container.bottomAnchor),
            web.leadingAnchor.constraint(equalTo: container.leadingAnchor),
            web.trailingAnchor.constraint(equalTo: container.trailingAnchor)
        ])
        webView = web
    }

    private func setVisible(_ visible: Bool) {
        guard let container = container else { return }
        container.isHidden = !visible
        if visible { container.superview?.bringSubviewToFront(container) }
    }

    // MARK: - Pull-to-refresh

    @objc private func onPan(_ gesture: UIPanGestureRecognizer) {
        guard gesture.state == .began, let web = webView, gesture.view === web.scrollView else { return }
        pullAllowed = false
        pullTouch += 1
        let touch = pullTouch
        guard hasContent, !errorReported else { return }
        // Where the finger went down (the pan begins after a few points of movement).
        let point = gesture.location(in: web)
        let moved = gesture.translation(in: web)
        let start = ["x": Double(point.x - moved.x), "y": Double(point.y - moved.y)]
        web.callAsyncJavaScript(Self.pullGuardJS, arguments: start, in: nil, in: .defaultClient) { [weak self] result in
            guard let self = self, touch == self.pullTouch else { return }
            if case .success(let value) = result { self.pullAllowed = (value as? Bool) == true }
        }
    }

    /// Reloads the current page of the instance (same verified origin, same lock), when allowed.
    @objc private func onPullToRefresh(_ control: UIRefreshControl) {
        guard pullAllowed, hasContent, let web = webView, let url = web.url, isInternal(url) else {
            control.endRefreshing()
            return
        }
        pullAllowed = false
        // A GET of the current address, not reload(): a page displayed after a form submission
        // (Configure pages) must not post the form again.
        web.load(URLRequest(url: url))
    }

    private func stopRefreshing() {
        webView?.scrollView.refreshControl?.endRefreshing()
    }

    @objc private func settingsTapped() {
        setVisible(false)
        notifyListeners("settingsRequested", data: [:])
    }

    /// moode-remote://instances or moode-remote://open?url=…&name=… sent by integrationJS.
    private func handleAppURL(_ url: URL) {
        let components = URLComponents(url: url, resolvingAgainstBaseURL: false)
        switch url.host {
        case "instances":
            settingsTapped()
        case "open":
            // Only accepted from a verified moOde page.
            guard isVerified && hasContent else { return }
            let items = components?.queryItems ?? []
            guard let target = items.first(where: { $0.name == "url" })?.value,
                  let scheme = URL(string: target)?.scheme?.lowercased(), scheme == "http" || scheme == "https" else { return }
            let name = items.first(where: { $0.name == "name" })?.value ?? ""
            notifyListeners("openInstance", data: ["url": target, "name": name])
        default:
            break
        }
    }

    // MARK: - Errors

    private func startTimeout() {
        timeoutTimer?.invalidate()
        timeoutTimer = Timer.scheduledTimer(withTimeInterval: loadTimeout, repeats: false) { [weak self] _ in
            guard let self = self else { return }
            self.reportError(kind: "timeout", code: NSURLErrorTimedOut, message: "Timeout", status: 0, url: self.webView?.url)
            self.webView?.stopLoading()
        }
    }

    private func stopTimeout() {
        timeoutTimer?.invalidate()
        timeoutTimer = nil
    }

    private func reportError(kind: String, code: Int, message: String, status: Int, url: URL?) {
        if errorReported { return }
        errorReported = true
        hasContent = false
        stopTimeout()
        stopRefreshing()
        spinner?.stopAnimating()
        setVisible(false)
        notifyListeners("loadError", data: [
            "kind": kind,
            "code": code,
            "message": message,
            "status": status,
            "url": url?.absoluteString ?? homeURL?.absoluteString ?? ""
        ])
    }

    private func handleNavigationError(_ error: Error, url: URL?) {
        let nsError = error as NSError
        // Cancelled navigations (new load, policy cancel) are not errors.
        if nsError.domain == NSURLErrorDomain && nsError.code == NSURLErrorCancelled { return }
        if nsError.domain == "WebKitErrorDomain" && nsError.code == 102 { return } // frame load interrupted by policy change
        let sslCodes: Set<Int> = [
            NSURLErrorSecureConnectionFailed, NSURLErrorServerCertificateHasBadDate,
            NSURLErrorServerCertificateUntrusted, NSURLErrorServerCertificateHasUnknownRoot,
            NSURLErrorServerCertificateNotYetValid, NSURLErrorClientCertificateRejected,
            NSURLErrorClientCertificateRequired
        ]
        let kind = nsError.domain == NSURLErrorDomain && sslCodes.contains(nsError.code) ? "ssl" : "network"
        let failingURL = (nsError.userInfo[NSURLErrorFailingURLErrorKey] as? URL) ?? url
        reportError(kind: kind, code: nsError.code, message: nsError.localizedDescription, status: 0, url: failingURL)
    }

    // MARK: - Helpers

    /// "host:port" with the scheme's default port when none is given.
    private static func origin(_ url: URL?) -> String? {
        guard let url = url, let host = url.host?.lowercased() else { return nil }
        let port = url.port ?? (url.scheme?.lowercased() == "https" ? 443 : 80)
        return "\(host):\(port)"
    }

    /// A URL belongs to the moOde instance if its origin was verified as moOde (configured URL + its redirects).
    private func isInternal(_ url: URL?) -> Bool {
        guard let origin = Self.origin(url) else { return false }
        return allowedHosts.contains(origin)
    }

    private func notifyVerified(version: String) {
        notifyListeners("verified", data: [
            "url": homeURL?.absoluteString ?? "",
            "version": version.trimmingCharacters(in: .whitespaces)
        ])
    }

    /// Displays the page once the server has been identified as moOde.
    private func reveal() {
        guard isVerified, !errorReported else { return }
        webView?.isHidden = false
        spinner?.stopAnimating()
        hasContent = true
    }

    private func injectIntegration(_ webView: WKWebView) {
        webView.evaluateJavaScript(Self.integrationJS) { [weak self] result, _ in
            self?.settingsButton?.isHidden = (result as? Bool) == true
        }
    }

    /// Fallback identification (moOde without the header): moOde's REST API must answer.
    private func probeRestApi(_ webView: WKWebView) {
        webView.callAsyncJavaScript(Self.probeJS, arguments: [:], in: nil, in: .defaultClient) { [weak self, weak webView] result in
            guard let self = self, let webView = webView, webView === self.webView, !self.errorReported else { return }
            self.needsProbe = false
            if case .success(let value) = result, (value as? Bool) == true {
                self.isVerified = true
                self.notifyVerified(version: "")
                self.reveal()
                self.injectIntegration(webView)
            } else {
                self.reportError(kind: "notmoode", code: 0, message: "", status: 0, url: webView.url)
                webView.loadHTMLString("", baseURL: nil) // stop the non-moOde page
            }
        }
    }

    private func openExternal(_ url: URL) {
        DispatchQueue.main.async {
            UIApplication.shared.open(url, options: [:], completionHandler: nil)
        }
    }

    // MARK: - WKNavigationDelegate

    public func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction,
                        decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        guard let url = navigationAction.request.url, let scheme = url.scheme?.lowercased() else {
            decisionHandler(.allow)
            return
        }
        if scheme == appScheme {
            handleAppURL(url)
            decisionHandler(.cancel)
            return
        }
        if scheme == "http" || scheme == "https" {
            // New windows are handled by createWebViewWith, sub-frames are not restricted.
            guard let frame = navigationAction.targetFrame, frame.isMainFrame else {
                decisionHandler(.allow)
                return
            }
            // Before verification (initial load and its redirects), the final response is checked
            // in decidePolicyFor navigationResponse. Afterwards the WebView is locked on the moOde host(s).
            if !isVerified || isInternal(url) {
                decisionHandler(.allow)
                return
            }
            // Another site: a link tapped by the user opens in Safari; scripted navigations are blocked.
            if navigationAction.navigationType == .linkActivated { openExternal(url) }
            decisionHandler(.cancel)
            return
        }
        if ["about", "data", "blob", "javascript"].contains(scheme) {
            decisionHandler(.allow)
            return
        }
        if scheme != "file" { openExternal(url) } // mailto:, tel:...
        decisionHandler(.cancel)
    }

    public func webView(_ webView: WKWebView, decidePolicyFor navigationResponse: WKNavigationResponse,
                        decisionHandler: @escaping (WKNavigationResponsePolicy) -> Void) {
        guard navigationResponse.isForMainFrame else {
            decisionHandler(.allow)
            return
        }
        let http = navigationResponse.response as? HTTPURLResponse
        // 4xx pages are displayed as served (moOde/nginx page). 5xx on the main document means the
        // server is reachable but broken: show the local error screen.
        if let http = http, http.statusCode >= 500 {
            reportError(kind: "http", code: 0, message: HTTPURLResponse.localizedString(forStatusCode: http.statusCode),
                        status: http.statusCode, url: http.url)
            decisionHandler(.cancel)
            return
        }
        if !isVerified, let http = http { // only HTTP responses (not the blank page loaded after an error)
            if let origin = Self.origin(http.url) { allowedHosts.insert(origin) }
            if http.value(forHTTPHeaderField: moodeHeader) != nil || !verifyServer { // dev build: not checked
                isVerified = true
                notifyVerified(version: http.value(forHTTPHeaderField: moodeVersionHeader) ?? "")
            } else {
                needsProbe = true // checked through the REST API once loaded, page kept hidden
            }
        }
        // Downloads (backups, logs, certificate...) are delegated to Safari.
        let disposition = (http?.value(forHTTPHeaderField: "Content-Disposition") ?? "").lowercased()
        if !navigationResponse.canShowMIMEType || disposition.hasPrefix("attachment") {
            if let url = navigationResponse.response.url { openExternal(url) }
            decisionHandler(.cancel)
            return
        }
        decisionHandler(.allow)
    }

    public func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
        errorReported = false
        startTimeout()
    }

    public func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
        stopTimeout()
        stopRefreshing()
        reveal()
    }

    public func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        stopTimeout()
        guard !errorReported else { return }
        if isVerified {
            injectIntegration(webView)
        } else if needsProbe {
            probeRestApi(webView)
        }
    }

    /// Network-level failure before any content (DNS, connection refused, unreachable host, TLS...).
    public func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        handleNavigationError(error, url: webView.url)
    }

    public func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        // The web process crashed or was killed by the system: reload the instance.
        if let url = homeURL {
            hasContent = false
            spinner?.startAnimating()
            webView.load(URLRequest(url: url))
        }
    }

    // MARK: - WKUIDelegate

    /// target="_blank" / window.open(): moOde only uses them for external pages -> Safari.
    public func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration,
                        for navigationAction: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
        if let url = navigationAction.request.url { openExternal(url) }
        return nil
    }
}
