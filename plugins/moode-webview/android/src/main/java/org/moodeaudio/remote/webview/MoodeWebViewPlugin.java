package org.moodeaudio.remote.webview;

import android.annotation.SuppressLint;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.SslErrorHandler;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ProgressBar;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.SSLException;
import org.json.JSONObject;

/**
 * Displays the moOde web UI in a dedicated native WebView laid over the Capacitor WebView.
 *
 * The Capacitor WebView only hosts the local screens (instances, error). The moOde page never
 * gets access to the Capacitor bridge. Only one moOde instance is loaded at a time.
 *
 * Before anything is loaded, the server is checked natively (see verifyServer): only a moOde
 * server is ever displayed, and the WebView then stays locked on the verified host(s).
 * The dev (debug) build skips the moOde check: R.bool.moode_verify_server = false.
 *
 * JS API:  open({url, volumeStep}), show() -> {shown}, moveToBackground()
 * Events:  loadError {kind, code, message, status, url}, settingsRequested {},
 *          openInstance {url, name} (player tapped in moOde's Dashboard),
 *          verified {url, version} (server identified as moOde; version from X-Moode-Server-Ver),
 *          backButton {} (system Back while a local screen is displayed)
 * Pull-to-refresh reloads the current moOde page, only when the touched content is at its top.
 * Pause/resume are forwarded to the WebView (the page gets visibilitychange). On return, moOde's
 * long-polls cut while in the background are restarted at once (RESYNC_JS).
 * Native:  handleKeyEvent(KeyEvent), called by MainActivity: hardware volume keys -> moOde volume
 *          (REST API set_volume -up/-dn N, N = volumeStep per press, 1 to 10).
 */
@CapacitorPlugin(name = "MoodeWebView")
public class MoodeWebViewPlugin extends Plugin {

    /** Max time between the start of a page load and its first visible content. */
    private static final long LOAD_TIMEOUT_MS = 30_000;
    /** moOde default theme background, avoids white flashes. */
    private static final int BACKGROUND = Color.rgb(32, 32, 32);

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable timeoutTask = this::onLoadTimeout;

    private FrameLayout container;
    private PullLayout pull;
    private WebView webView;
    private ProgressBar spinner;
    /** Fallback access to the instance list, only shown when moOde's menu cannot be extended. */
    private ImageButton settingsButton;

    /** Scheme used by the injected script to talk to the app (no JS bridge is exposed to the page). */
    private static final String APP_SCHEME = "moode-remote";

    /** HTTP header sent by moOde's nginx on every response (identifies a moOde server). */
    static final String MOODE_HEADER = "X-Moode-Server";
    /** moOde release (e.g. 10.3.8), sent along with MOODE_HEADER by recent moOde versions. */
    static final String MOODE_VERSION_HEADER = "X-Moode-Server-Ver";
    /** Fallback for moOde versions without the header: read-only REST API command. */
    static final String MOODE_PROBE_PATH = "command/?cmd=get_volume";
    private static final int VERIFY_TIMEOUT_MS = 10_000;
    private static final int MAX_REDIRECTS = 5;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    /** Incremented by each open(): results of an outdated verification are ignored. */
    private int generation = 0;
    /** Origins ("host:port") of the verified moOde server (configured URL + the URLs it redirected to). */
    private final Set<String> allowedHosts = new HashSet<>();

    /**
     * Injected into moOde pages after each load. Keep in sync with the iOS plugin.
     * - adds an "Instances (app)" entry to moOde's "m" menu
     * - makes the players listed in moOde's Dashboard open in the app instead of the browser
     * Returns true when the menu entry is present.
     */
    static final String INTEGRATION_JS = """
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
        """;

    /**
     * Injected at document start (fallback: after each load). Keep in sync with the iOS plugin.
     * moOde keeps two long-polls open (engine-mpd.php, engine-cmd.php). While the app is in the
     * background the system cuts their connections, but the page only notices several seconds
     * after coming back (measured: 5 s, then moOde's own 3 s retry delay). On return after a few
     * seconds away, they are aborted: moOde's error path then reconnects them at once (plus its
     * 3 s delay) and reloads the full status.
     */
    static final String RESYNC_JS = """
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
        """;

    private String homeUrl;
    private boolean visible = false;
    /** True once the current instance displayed a page without error. */
    private boolean hasContent = false;
    /** An error was already reported for the current navigation. */
    private boolean errorReported = false;
    /** Clear the back history once the first page of a new instance has loaded. */
    private boolean clearHistoryPending = false;

    private ValueCallback<Uri[]> fileCallback;
    private ActivityResultLauncher<Intent> fileChooserLauncher;

    // ------------------------------------------------------------------ hardware volume keys

    /** Minimum delay between two volume steps while a key is held down. */
    private static final long VOLUME_REPEAT_MS = 120;
    private long lastVolumeStep = 0;
    /** The current volume key press is handled by the app (decided on the first key-down). */
    private boolean volumeKeyHandled = false;

    /**
     * Called by MainActivity.dispatchKeyEvent (main thread). While the moOde UI is displayed, the
     * volume keys drive moOde's volume instead of the phone's; elsewhere they keep their usual role.
     * Returns true when the event is consumed.
     */
    public boolean handleKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_VOLUME_DOWN) return false;
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (event.getRepeatCount() == 0) volumeKeyHandled = visible && hasContent && webView != null;
            if (!volumeKeyHandled) return false;
            long now = SystemClock.uptimeMillis();
            if (event.getRepeatCount() == 0 || now - lastVolumeStep >= VOLUME_REPEAT_MS) {
                lastVolumeStep = now;
                stepMoodeVolume(code == KeyEvent.KEYCODE_VOLUME_UP);
            }
            return true;
        }
        return volumeKeyHandled; // matching key-up
    }

    /** Volume change per key press (set_volume -up/-dn N), set per instance by open({volumeStep}). */
    static final int MAX_VOLUME_STEP = 10;
    private int volumeStep = 1;
    /** Volume change not sent yet (+ up, - down). Main thread only. */
    private int pendingVolumeSteps = 0;
    private boolean volumeRequestInFlight = false;

    /**
     * Always goes through moOde's REST API (set_volume -up/-dn N): moOde then routes the change to
     * the right place (DAC / MPD / CamillaDSP via vol.sh, or the active renderer), so the volume
     * stays in sync across them. moOde's UI refreshes itself from its own notifications.
     * Steps pressed while a request is in flight are grouped into the next request.
     */
    private void stepMoodeVolume(boolean up) {
        pendingVolumeSteps += up ? volumeStep : -volumeStep;
        if (!volumeRequestInFlight) flushVolumeSteps();
    }

    private void flushVolumeSteps() {
        String pageUrl = webView != null && webView.getUrl() != null ? webView.getUrl() : homeUrl;
        if (pendingVolumeSteps == 0 || pageUrl == null) return;
        final int steps = pendingVolumeSteps;
        pendingVolumeSteps = 0;
        volumeRequestInFlight = true;
        executor.execute(() -> {
            sendRestVolume(pageUrl, steps);
            handler.post(() -> {
                volumeRequestInFlight = false;
                flushVolumeSteps();
            });
        });
    }

    /** moOde REST API on the page's (verified) origin: set_volume -up N / -dn N. */
    private static void sendRestVolume(String pageUrl, int steps) {
        HttpURLConnection c = null;
        try {
            String cmd = URLEncoder.encode(steps > 0 ? "set_volume -up " + steps : "set_volume -dn " + (-steps), "UTF-8");
            c = (HttpURLConnection) new URL(new URL(pageUrl), "command/?cmd=" + cmd).openConnection();
            c.setConnectTimeout(VERIFY_TIMEOUT_MS);
            c.setReadTimeout(VERIFY_TIMEOUT_MS);
            c.getResponseCode();
        } catch (IOException ignored) {
            // Best effort: the next key press will try again.
        } finally {
            if (c != null) c.disconnect();
        }
    }

    @Override
    public void load() {
        // Must be registered before the activity is STARTED (load() runs during onCreate).
        fileChooserLauncher = getActivity().registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                if (fileCallback != null) {
                    fileCallback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result.getResultCode(), result.getData()));
                    fileCallback = null;
                }
            }
        );

        getActivity()
            .getOnBackPressedDispatcher()
            .addCallback(
                getActivity(),
                new OnBackPressedCallback(true) {
                    @Override
                    public void handleOnBackPressed() {
                        onBackPressed();
                    }
                }
            );
    }

    // ------------------------------------------------------------------ JS methods

    @PluginMethod
    public void open(PluginCall call) {
        String url = call.getString("url");
        Uri uri = url == null ? null : Uri.parse(url);
        if (uri == null || !isHttp(uri) || uri.getHost() == null || uri.getHost().isEmpty()) {
            call.reject("Invalid URL");
            return;
        }
        Integer step = call.getInt("volumeStep", 1);
        final int stepForInstance = Math.max(1, Math.min(MAX_VOLUME_STEP, step == null ? 1 : step));
        getBridge()
            .executeOnMainThread(() -> {
                ensureViews();
                volumeStep = stepForInstance;
                pendingVolumeSteps = 0; // nothing pending may reach the newly opened instance
                if (homeUrl != null && !homeUrl.equals(url)) {
                    clearHistoryPending = true; // switching instance: drop the previous history
                }
                homeUrl = url;
                hasContent = false;
                webView.stopLoading();
                // Hide the previous page until the new one is displayed.
                webView.setVisibility(View.INVISIBLE);
                settingsButton.setVisibility(View.GONE);
                setVisible(true);
                spinner.setVisibility(View.VISIBLE);
                startNavigation();
                allowedHosts.clear();
                // Check that the server is moOde before loading anything in the WebView.
                final int gen = ++generation;
                final boolean verify = getContext().getResources().getBoolean(R.bool.moode_verify_server);
                executor.execute(() -> {
                    Verification result = verifyServer(url, verify);
                    handler.post(() -> onVerified(gen, url, result));
                });
                call.resolve();
            });
    }

    @PluginMethod
    public void show(PluginCall call) {
        getBridge()
            .executeOnMainThread(() -> {
                boolean canShow = webView != null && hasContent;
                if (canShow) setVisible(true);
                JSObject ret = new JSObject();
                ret.put("shown", canShow);
                call.resolve(ret);
            });
    }

    @PluginMethod
    public void moveToBackground(PluginCall call) {
        getBridge()
            .executeOnMainThread(() -> {
                getActivity().moveTaskToBack(true);
                call.resolve();
            });
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void handleOnPause() {
        CookieManager.getInstance().flush();
        // The page gets visibilitychange -> hidden (moOde stops its UI timers)...
        if (webView != null) webView.onPause();
    }

    @Override
    protected void handleOnResume() {
        // ...and visible again on return: moOde resyncs itself (scripts-panels.js visChange()).
        // No automatic reload: slow, and it would lose the position in the library.
        if (webView != null) webView.onResume();
    }

    @Override
    protected void handleOnDestroy() {
        executor.shutdownNow();
        handler.removeCallbacks(timeoutTask);
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
    }

    // ------------------------------------------------------------------ views

    @SuppressLint("SetJavaScriptEnabled")
    private void ensureViews() {
        if (container != null) return;

        container = new FrameLayout(getContext());
        container.setBackgroundColor(BACKGROUND);
        container.setVisibility(View.GONE);
        container.setClickable(true); // never let touches fall through to the local UI

        // System bars / display cutout: padded natively so that moOde does not depend on
        // the Android WebView version supporting env(safe-area-inset-*).
        ViewCompat.setOnApplyWindowInsetsListener(container, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return new WindowInsetsCompat.Builder(insets)
                .setInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout(), Insets.NONE)
                .build();
        });

        webView = new WebView(getContext());
        webView.setBackgroundColor(BACKGROUND);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        s.setSupportMultipleWindows(true); // target=_blank / window.open -> onCreateWindow
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);

        CookieManager.getInstance().setAcceptCookie(true);

        // Before moOde's scripts run, so that its first long-polls are tracked too.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(webView, RESYNC_JS, Collections.singleton("*"));
        }

        webView.setWebViewClient(new MoodeClient());
        webView.setWebChromeClient(new MoodeChromeClient());
        // Downloads (backups, logs, certificate...) are delegated to the system browser.
        webView.setDownloadListener((url, userAgent, contentDisposition, mimeType, length) -> openExternal(Uri.parse(url)));

        pull = new PullLayout(getContext());
        pull.setColorSchemeColors(Color.WHITE);
        pull.setProgressBackgroundColorSchemeColor(Color.rgb(64, 64, 64));
        pull.setOnChildScrollUpCallback((parent, child) -> !pull.downPhase && !pullAllowed);
        pull.setOnRefreshListener(this::reloadPage);
        pull.addView(webView, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        webView.setOnTouchListener(this::onWebViewTouch);
        container.addView(pull, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        spinner = new ProgressBar(getContext());
        spinner.setIndeterminate(true);
        container.addView(spinner, new FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER));

        ImageButton settings = new ImageButton(getContext());
        settings.setVisibility(View.GONE);
        settings.setImageResource(R.drawable.moode_ic_settings);
        settings.setBackgroundResource(R.drawable.moode_settings_bg);
        settings.setAlpha(0.6f);
        settings.setPadding(dp(7), dp(7), dp(7), dp(7));
        settings.setScaleType(ImageButton.ScaleType.FIT_CENTER);
        settings.setContentDescription(getContext().getString(R.string.moode_instances));
        settings.setOnClickListener(v -> requestSettings());
        // Top centre, in the empty middle of moOde's header bar.
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(36), dp(36), Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        lp.topMargin = dp(6);
        container.addView(settings, lp);
        settingsButton = settings;

        ViewGroup root = getActivity().findViewById(android.R.id.content);
        root.addView(container, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        ViewCompat.requestApplyInsets(container);
    }

    // ------------------------------------------------------------------ pull-to-refresh

    /**
     * Run at each touch-down on the moOde page, at the touched point (CSS pixels): true when a pull
     * down there may reload the page, as in a browser. moOde scrolls its views inside their own
     * containers (library, queue, Configure pages), so the document alone is not enough: the page and
     * every scrolled container under the finger must be at their top. Never on controls that are
     * dragged (volume / time knobs, sliders, form fields). Keep in sync with the iOS plugin.
     */
    private static final String PULL_GUARD_JS = """
        (function (x, y) {
          var root = document.scrollingElement;
          if (root && root.scrollTop > 0) return false;
          for (var el = document.elementFromPoint(x, y); el && el.nodeType === 1; el = el.parentElement) {
            if (el.scrollTop > 0) return false;
            if (/^(INPUT|SELECT|TEXTAREA|CANVAS|VIDEO|AUDIO)$/.test(el.tagName) || el.isContentEditable) return false;
            var name = el.id + ' ' + (typeof el.className === 'string' ? el.className : '');
            if (/knob|slider/i.test(name)) return false;
          }
          return true;
        })(%.1f, %.1f)""";

    /** A pull may start for the current touch (answer of PULL_GUARD_JS). */
    private boolean pullAllowed = false;
    /** Incremented at each touch-down: a late answer for an earlier touch is ignored. */
    private int pullTouch = 0;

    /**
     * SwipeRefreshLayout only starts tracking a gesture when the child cannot scroll up at
     * touch-down, before the page has answered: it is let through at touch-down (downPhase), and
     * the pull itself only starts once pullAllowed is true.
     */
    static final class PullLayout extends SwipeRefreshLayout {
        boolean downPhase = false;

        PullLayout(android.content.Context context) {
            super(context);
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            downPhase = ev.getActionMasked() == MotionEvent.ACTION_DOWN;
            try {
                return super.onInterceptTouchEvent(ev);
            } finally {
                downPhase = false;
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private boolean onWebViewTouch(View v, MotionEvent ev) {
        if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
            pullAllowed = false;
            final int touch = ++pullTouch;
            if (hasContent && !errorReported && !pull.isRefreshing()) {
                float density = getContext().getResources().getDisplayMetrics().density;
                String js = String.format(Locale.ROOT, PULL_GUARD_JS, ev.getX() / density, ev.getY() / density);
                webView.evaluateJavascript(js, result -> {
                    if (touch == pullTouch) pullAllowed = "true".equals(result);
                });
            }
        }
        return false; // the page always gets the touch
    }

    /** Pull-to-refresh: reloads the current page of the instance (same verified origin, same lock). */
    private void reloadPage() {
        pullAllowed = false;
        String url = webView == null ? null : webView.getUrl();
        if (url == null || !hasContent || !isInternal(Uri.parse(url))) {
            pull.setRefreshing(false);
            return;
        }
        startNavigation();
        // A GET of the current address, not reload(): a page displayed after a form submission
        // (Configure pages) must not post the form again.
        webView.loadUrl(url);
    }

    private void stopRefreshing() {
        if (pull != null) pull.setRefreshing(false);
    }

    private void setVisible(boolean show) {
        visible = show;
        container.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) {
            container.bringToFront();
            webView.requestFocus();
        }
    }

    private void requestSettings() {
        setVisible(false);
        notifyListeners("settingsRequested", new JSObject());
    }

    /** moode-remote://instances or moode-remote://open?url=…&name=… sent by INTEGRATION_JS. */
    private void handleAppUrl(Uri uri) {
        if ("instances".equals(uri.getHost())) {
            requestSettings();
        } else if ("open".equals(uri.getHost())) {
            // Only accepted from a verified moOde page (the WebView never displays anything else).
            if (!hasContent) return;
            String url = uri.getQueryParameter("url");
            if (url == null || !isHttp(Uri.parse(url))) return;
            JSObject data = new JSObject();
            data.put("url", url);
            data.put("name", uri.getQueryParameter("name"));
            notifyListeners("openInstance", data);
        }
    }

    private void onBackPressed() {
        if (visible && webView != null && webView.canGoBack()) {
            webView.goBack();
        } else if (!visible && hasListeners("backButton")) {
            notifyListeners("backButton", new JSObject()); // local screens handle their own navigation
        } else {
            getActivity().moveTaskToBack(true); // stay on the moOde interface, app goes to background
        }
    }

    // ------------------------------------------------------------------ moOde verification

    static final class Verification {
        /** moode | notmoode | network | ssl | timeout | http */
        String kind = "network";
        int status = 0;
        String message = "";
        String finalUrl;
        String version = "";
        final Set<String> hosts = new HashSet<>();
    }

    /**
     * Runs on a background thread. Follows redirects (HTTP -> HTTPS, DynDNS...), then identifies
     * moOde by its X-Moode-Server header or, for versions without it, by its REST API.
     * verify = false (dev build, R.bool.moode_verify_server): any server is accepted once reached.
     * Uses the app's network security config (cleartext allowed, user CAs trusted, TLS validated).
     */
    static Verification verifyServer(String url, boolean verify) {
        Verification v = new Verification();
        try {
            URL current = new URL(url);
            v.hosts.add(origin(current));
            for (int i = 0; i <= MAX_REDIRECTS; i++) {
                HttpURLConnection c = (HttpURLConnection) current.openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(VERIFY_TIMEOUT_MS);
                c.setReadTimeout(VERIFY_TIMEOUT_MS);
                try {
                    int status = c.getResponseCode();
                    String location = c.getHeaderField("Location");
                    if (status >= 300 && status < 400 && location != null) {
                        current = new URL(current, location);
                        String protocol = current.getProtocol();
                        if (!"http".equals(protocol) && !"https".equals(protocol)) break;
                        v.hosts.add(origin(current));
                        continue;
                    }
                    v.finalUrl = current.toString();
                    String version = c.getHeaderField(MOODE_VERSION_HEADER);
                    if (version != null) v.version = version.trim();
                    if (c.getHeaderField(MOODE_HEADER) != null) {
                        v.kind = "moode";
                    } else if (status >= 500) {
                        v.kind = "http";
                        v.status = status;
                        v.message = String.valueOf(c.getResponseMessage());
                    } else if (!verify) {
                        v.kind = "moode"; // dev build: not checked
                    } else {
                        v.kind = probeRestApi(current) ? "moode" : "notmoode";
                    }
                    return v;
                } finally {
                    c.disconnect();
                }
            }
            v.kind = "notmoode";
            v.message = "Too many redirects";
        } catch (SSLException e) {
            v.kind = "ssl";
            v.message = String.valueOf(e.getMessage());
        } catch (SocketTimeoutException e) {
            v.kind = "timeout";
            v.message = "Timeout";
        } catch (IOException | RuntimeException e) {
            v.kind = "network";
            v.message = String.valueOf(e.getMessage());
        }
        return v;
    }

    /** True if <base>/command/?cmd=get_volume answers moOde's JSON ({"volume": ...}). */
    private static boolean probeRestApi(URL base) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(base, MOODE_PROBE_PATH).openConnection();
            c.setInstanceFollowRedirects(true);
            c.setConnectTimeout(VERIFY_TIMEOUT_MS);
            c.setReadTimeout(VERIFY_TIMEOUT_MS);
            if (c.getResponseCode() != 200) return false;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[1024];
                int n;
                while ((n = in.read(buf)) > 0 && out.size() < 16_384) out.write(buf, 0, n);
            }
            return new JSONObject(out.toString(StandardCharsets.UTF_8.name())).has("volume");
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private void onVerified(int gen, String url, Verification v) {
        if (gen != generation || errorReported || webView == null) return; // outdated or timed out
        if ("moode".equals(v.kind)) {
            allowedHosts.addAll(v.hosts);
            webView.loadUrl(v.finalUrl != null ? v.finalUrl : url);
            JSObject data = new JSObject();
            data.put("url", url);
            data.put("version", v.version);
            notifyListeners("verified", data);
        } else {
            reportError(v.kind, 0, v.message, v.status, v.finalUrl != null ? v.finalUrl : url);
        }
    }

    // ------------------------------------------------------------------ errors

    /**
     * Called when a main-frame navigation starts. Android's onPageStarted() is only fired when the
     * navigation commits, so it cannot be used to detect a server that never answers.
     */
    private void startNavigation() {
        errorReported = false;
        handler.removeCallbacks(timeoutTask);
        handler.postDelayed(timeoutTask, LOAD_TIMEOUT_MS);
    }

    private void onLoadTimeout() {
        if (webView == null) return;
        webView.stopLoading();
        reportError("timeout", -8, "Timeout", 0, homeUrl);
    }

    private void reportError(String kind, int code, String message, int status, String url) {
        if (errorReported) return;
        errorReported = true;
        hasContent = false;
        handler.removeCallbacks(timeoutTask);
        stopRefreshing();
        spinner.setVisibility(View.GONE);
        setVisible(false);
        JSObject data = new JSObject();
        data.put("kind", kind);
        data.put("code", code);
        data.put("message", message);
        data.put("status", status);
        data.put("url", url);
        notifyListeners("loadError", data);
    }

    // ------------------------------------------------------------------ helpers

    private int dp(int v) {
        return Math.round(v * getContext().getResources().getDisplayMetrics().density);
    }

    private static boolean isHttp(Uri uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        return scheme.equals("http") || scheme.equals("https");
    }

    /** "host:port" with the scheme's default port when none is given. */
    static String origin(URL url) {
        int port = url.getPort() == -1 ? url.getDefaultPort() : url.getPort();
        return url.getHost().toLowerCase(Locale.ROOT) + ":" + port;
    }

    /** A URL belongs to the moOde instance if its origin was verified as moOde (configured URL + its redirects). */
    private boolean isInternal(Uri uri) {
        try {
            return allowedHosts.contains(origin(new URL(uri.toString())));
        } catch (IOException e) {
            return false;
        }
    }

    private void openExternal(Uri uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        // Never hand out local or intent:// URIs to other apps.
        if (scheme.isEmpty() || scheme.equals("intent") || scheme.equals("file") || scheme.equals("content")) return;
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, uri);
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            getActivity().startActivity(intent);
        } catch (ActivityNotFoundException ignored) {
            // No app can handle it: ignore.
        }
    }

    // ------------------------------------------------------------------ WebViewClient

    private class MoodeClient extends WebViewClient {

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            if (!request.isForMainFrame()) return false;
            Uri uri = request.getUrl();
            if (APP_SCHEME.equalsIgnoreCase(uri.getScheme())) {
                handleAppUrl(uri);
                return true;
            }
            if (isHttp(uri)) {
                // The WebView is locked on the verified moOde host(s).
                if (isInternal(uri)) {
                    if (!request.isRedirect()) startNavigation();
                    return false;
                }
                // Another site: a link tapped by the user opens in the system browser;
                // redirects and scripted navigations to other hosts are blocked.
                handler.removeCallbacks(timeoutTask);
                if (request.hasGesture() && !request.isRedirect()) openExternal(uri);
                return true;
            }
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (scheme.equals("about") || scheme.equals("data") || scheme.equals("blob") || scheme.equals("javascript")) return false;
            openExternal(uri); // mailto:, tel:...
            return true;
        }

        @Override
        public void onPageCommitVisible(WebView view, String url) {
            handler.removeCallbacks(timeoutTask);
            stopRefreshing();
            spinner.setVisibility(View.GONE);
            if (!errorReported) {
                hasContent = true;
                view.setVisibility(View.VISIBLE);
            }
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            handler.removeCallbacks(timeoutTask);
            stopRefreshing();
            spinner.setVisibility(View.GONE);
            if (clearHistoryPending && !errorReported) {
                clearHistoryPending = false;
                view.clearHistory();
            }
            CookieManager.getInstance().flush();
            if (!errorReported) {
                view.evaluateJavascript(RESYNC_JS, null); // no-op when injected at document start
                view.evaluateJavascript(INTEGRATION_JS, result -> {
                    if (settingsButton != null) settingsButton.setVisibility("true".equals(result) ? View.GONE : View.VISIBLE);
                });
            }
        }

        /** Network-level failure (DNS, connection refused, unreachable host...). */
        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            if (!request.isForMainFrame()) return;
            reportError("network", error.getErrorCode(), String.valueOf(error.getDescription()), 0, request.getUrl().toString());
        }

        /**
         * The server answered with an HTTP error. 4xx pages are displayed as served (moOde/nginx page);
         * 5xx on the main document means the server is reachable but broken: show the local error screen.
         */
        @Override
        public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse response) {
            if (!request.isForMainFrame() || response.getStatusCode() < 500) return;
            reportError("http", 0, response.getReasonPhrase(), response.getStatusCode(), request.getUrl().toString());
        }

        /** TLS errors are never bypassed: the load is cancelled. Self-signed certificates must be installed on the device. */
        @Override
        public void onReceivedSslError(WebView view, SslErrorHandler sslHandler, SslError error) {
            sslHandler.cancel();
            if (isInternal(Uri.parse(error.getUrl()))) {
                reportError("ssl", error.getPrimaryError(), "SSL error", 0, error.getUrl());
            }
        }

        @Override
        public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
            // The renderer crashed or was killed: rebuild the WebView instead of killing the app.
            boolean wasVisible = visible;
            handler.removeCallbacks(timeoutTask);
            ViewGroup root = getActivity().findViewById(android.R.id.content);
            root.removeView(container);
            webView.destroy();
            webView = null;
            container = null;
            pull = null;
            spinner = null;
            visible = false;
            hasContent = false;
            if (wasVisible && homeUrl != null) {
                ensureViews();
                setVisible(true);
                spinner.setVisibility(View.VISIBLE);
                startNavigation();
                webView.loadUrl(homeUrl);
            }
            return true;
        }
    }

    // ------------------------------------------------------------------ WebChromeClient

    private class MoodeChromeClient extends WebChromeClient {

        /** target="_blank" / window.open(): moOde only uses them for external pages -> system browser. */
        @Override
        public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
            WebView popup = new WebView(view.getContext());
            popup.setWebViewClient(
                new WebViewClient() {
                    @Override
                    public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
                        openExternal(request.getUrl());
                        handler.post(v::destroy);
                        return true;
                    }
                }
            );
            WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
            transport.setWebView(popup);
            resultMsg.sendToTarget();
            return true;
        }

        /** <input type="file"> (radio logos, backup restore, certificate upload...). */
        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
            if (fileCallback != null) fileCallback.onReceiveValue(null);
            fileCallback = callback;
            Intent intent = params.createIntent();
            if (params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            }
            try {
                fileChooserLauncher.launch(intent);
            } catch (ActivityNotFoundException e) {
                fileCallback = null;
                callback.onReceiveValue(null);
            }
            return true;
        }
    }
}
