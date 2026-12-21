package com.trusthosting.hbms;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.CancellationSignal;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.graphics.Bitmap;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.text.Html;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.CookieManager;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ProgressBar;
import android.widget.Toast;

import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import androidx.webkit.WebSettingsCompat;
import androidx.webkit.WebViewFeature;

/**
 * HBMS in an app: shows billing.trust-hosting.com (Staff: /staff/, Customer: /portal/).
 * Only that site opens inside the app; WhatsApp, email, phone and other sites open in their own apps.
 * Logins stay saved (cookies), files can be uploaded (payment proof, Excel) and PDFs / Excel files download.
 */
public class MainActivity extends Activity {
    private static final int FILE_REQUEST = 1001;
    private static final int STORAGE_REQUEST = 1002;

    private WebView web;
    private SwipeRefreshLayout swipe;
    private ProgressBar bar;
    private ValueCallback<Uri[]> fileCallback;
    private String failedUrl;
    private String[] pendingDownload;

    // 1.2: fingerprint / face sign-in like bKash / Nagad
    private static final String KEY_ALIAS = "hbms_quick_login";
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private boolean sawLoginPage;
    private String userAgent = "";
    private boolean offeredThisRun;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_main);

        if (Build.VERSION.SDK_INT >= 30) {
            // Draw under the system bars on every Android version and keep the page out of them (and the keyboard)
            getWindow().setDecorFitsSystemWindows(false);
            View root = findViewById(R.id.root);
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                Insets b = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
                v.setPadding(b.left, b.top, b.right, b.bottom);
                return WindowInsets.CONSUMED;
            });
        }

        web = findViewById(R.id.web);
        swipe = findViewById(R.id.swipe);
        bar = findViewById(R.id.bar);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setSupportZoom(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        // "QuickLogin" tells the site's fingerprint / face buttons to use this phone's own prompt (1.2)
        s.setUserAgentString(s.getUserAgentString() + " HBMS-Android/" + BuildConfig.VERSION_NAME
                + (biometricReady() ? " QuickLogin" : ""));
        userAgent = s.getUserAgentString();  // for the app's own requests (WebView itself is UI-thread only)
        CookieManager.getInstance().setAcceptCookie(true);
        // 1.1: "Sign in with fingerprint or face" — the phone's own fingerprint / face unlock (passkeys). The site
        // lists this app in /.well-known/assetlinks.json, so passkeys made for billing.trust-hosting.com work here.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_AUTHENTICATION)) {
            WebSettingsCompat.setWebAuthenticationSupport(s, WebSettingsCompat.WEB_AUTHENTICATION_SUPPORT_FOR_APP);
        }

        web.setWebViewClient(new Client());
        web.setWebChromeClient(new Chrome());
        web.setDownloadListener((url, agent, disposition, mime, length) -> download(url, agent, disposition, mime));

        swipe.setColorSchemeResources(R.color.orange, R.color.green);
        swipe.setOnChildScrollUpCallback((parent, child) -> web.getScrollY() > 0);  // pull down only at the top
        swipe.setOnRefreshListener(() -> {
            if (failedUrl != null) {
                web.loadUrl(failedUrl);
            } else {
                web.reload();
            }
        });

        if (state == null || web.restoreState(state) == null) {
            if (quickKey() != null && biometricReady()) {
                quickLogin(null);  // like bKash: open the app → fingerprint / face → in
            } else {
                web.loadUrl(BuildConfig.START_URL);
            }
        }
    }

    // ------------------------------------------------------------------ which pages stay inside the app
    static boolean ours(Uri u) {
        return u != null && "https".equalsIgnoreCase(u.getScheme()) && BuildConfig.HOST.equalsIgnoreCase(u.getHost());
    }

    private void openOutside(Uri u) {
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase();
        if (!(scheme.equals("https") || scheme.equals("http") || scheme.equals("mailto") || scheme.equals("tel")
                || scheme.equals("sms") || scheme.equals("whatsapp") || scheme.equals("tg") || scheme.equals("geo"))) {
            return;  // intent:, javascript:, file: … are never opened
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, u));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show();
        }
    }

    private class Client extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri u = request.getUrl();
            if ("hbms-app".equalsIgnoreCase(u.getScheme())) {
                appLink(u);  // the site's "fingerprint / face" buttons inside this app
                return true;
            }
            if (ours(u)) {
                return false;
            }
            openOutside(u);
            return true;
        }

        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            bar.setVisibility(View.VISIBLE);
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            bar.setVisibility(View.GONE);
            swipe.setRefreshing(false);
            CookieManager.getInstance().flush();
            if (url != null && url.startsWith("https://")) {
                failedUrl = null;
                afterPage(Uri.parse(url));
            }
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            if (request.isForMainFrame()) {
                failedUrl = request.getUrl().toString();
                showOffline(view);
            }
        }
    }

    private void showOffline(WebView view) {
        String retry = Html.escapeHtml(failedUrl == null ? BuildConfig.START_URL : failedUrl);
        String html = "<html><head><meta name='viewport' content='width=device-width,initial-scale=1'></head>"
                + "<body style='font-family:sans-serif;text-align:center;padding:48px 24px;color:#0f1f14'>"
                + "<h2 style='color:#15803d'>" + Html.escapeHtml(getString(R.string.offline_title)) + "</h2>"
                + "<p>" + Html.escapeHtml(getString(R.string.offline_text)) + "</p>"
                + "<p><a href='" + retry + "' style='display:inline-block;background:#f97316;color:#fff;"
                + "padding:12px 28px;border-radius:8px;text-decoration:none'>"
                + Html.escapeHtml(getString(R.string.retry)) + "</a></p></body></html>";
        view.loadDataWithBaseURL(null, html, "text/html", "utf-8", null);
        swipe.setRefreshing(false);
    }

    // ------------------------------------------------------------------ uploads (payment proof, Excel)
    private class Chrome extends WebChromeClient {
        @Override
        public void onProgressChanged(WebView view, int progress) {
            bar.setProgress(progress);
            bar.setVisibility(progress < 100 ? View.VISIBLE : View.GONE);
        }

        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
            if (fileCallback != null) {
                fileCallback.onReceiveValue(null);
            }
            fileCallback = callback;
            Intent pick = params.createIntent();
            pick.setType("*/*");  // the page's accept list (.pdf, .jpg, .xlsx …) is checked again by the server
            pick.addCategory(Intent.CATEGORY_OPENABLE);
            try {
                startActivityForResult(Intent.createChooser(pick, null), FILE_REQUEST);
            } catch (ActivityNotFoundException e) {
                fileCallback = null;
                Toast.makeText(MainActivity.this, R.string.no_app, Toast.LENGTH_SHORT).show();
                return false;
            }
            return true;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == FILE_REQUEST) {
            if (fileCallback != null) {
                fileCallback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data));
                fileCallback = null;
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    // ------------------------------------------------------------------ downloads (invoice PDF, statements, Excel)
    private void download(String url, String agent, String disposition, String mime) {
        Uri u = Uri.parse(url);
        if (!ours(u)) {
            openOutside(u);
            return;
        }
        if (Build.VERSION.SDK_INT < 29 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            pendingDownload = new String[]{url, agent, disposition, mime};
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, STORAGE_REQUEST);
            return;
        }
        String name = URLUtil.guessFileName(url, disposition, mime);
        try {
            DownloadManager.Request req = new DownloadManager.Request(u);
            String cookies = CookieManager.getInstance().getCookie(url);
            if (cookies != null) {
                req.addRequestHeader("Cookie", cookies);  // the logged-in session, so the file comes as on the page
            }
            req.addRequestHeader("User-Agent", agent);
            if (mime != null) {
                req.setMimeType(mime);
            }
            req.setTitle(name);
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
            DownloadManager dm = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
            dm.enqueue(req);
            Toast.makeText(this, getString(R.string.downloading, name), Toast.LENGTH_SHORT).show();
        } catch (RuntimeException e) {
            Toast.makeText(this, R.string.download_failed, Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        if (requestCode == STORAGE_REQUEST && pendingDownload != null) {
            String[] d = pendingDownload;
            pendingDownload = null;
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
                download(d[0], d[1], d[2], d[3]);
            } else {
                Toast.makeText(this, R.string.download_failed, Toast.LENGTH_LONG).show();
            }
            return;
        }
        super.onRequestPermissionsResult(requestCode, permissions, results);
    }

    // ------------------------------------------------------------------ 1.2: fingerprint / face (like bKash / Nagad)
    // The app keeps a key in the phone's secure hardware (Android Keystore: it can never be copied out). After
    // Android's own fingerprint / face prompt says yes, it signs a one-time question from the billing server, which
    // then signs the person in. The server keeps only the public half; "Remove" on the site switches it off.

    private SharedPreferences prefs() {
        return getSharedPreferences("quick_login", MODE_PRIVATE);
    }

    private String quickKey() {
        return prefs().getString("key", null);
    }

    private boolean biometricReady() {
        if (Build.VERSION.SDK_INT < 29) {
            return false;
        }
        BiometricManager bm = getSystemService(BiometricManager.class);
        if (bm == null) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= 30) {
            return bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) == BiometricManager.BIOMETRIC_SUCCESS;
        }
        return bm.canAuthenticate() == BiometricManager.BIOMETRIC_SUCCESS;
    }

    private String base(String path) {
        return "https://" + BuildConfig.HOST + path;
    }

    private String loginUrl() {
        return base("staff".equals(BuildConfig.AREA) ? "/staff/app-login/" : "/portal/app-login/");
    }

    private String enrollUrl() {
        return loginUrl() + "enroll/";
    }

    private void loadStart(String next) {
        web.loadUrl(next != null && next.startsWith("/") ? base(next) : BuildConfig.START_URL);
    }

    /** Android's own prompt: fingerprint (also under the display) or face — whichever the phone has turned on. */
    private void askBiometric(String subtitle, Runnable ok, Runnable cancel) {
        final boolean[] done = {false};
        Runnable once = () -> {
            if (!done[0]) {
                done[0] = true;
                cancel.run();
            }
        };
        BiometricPrompt.Builder b = new BiometricPrompt.Builder(this)
                .setTitle(getString(R.string.app_name))
                .setSubtitle(subtitle)
                .setNegativeButton(getString(R.string.use_password), getMainExecutor(), (d, w) -> once.run());
        if (Build.VERSION.SDK_INT >= 30) {
            b.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK);  // face or fingerprint
        }
        b.setConfirmationRequired(false);  // face: in at once, no extra "Confirm" tap
        b.build().authenticate(new CancellationSignal(), getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
            @Override
            public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                if (!done[0]) {
                    done[0] = true;
                    ok.run();
                }
            }

            @Override
            public void onAuthenticationError(int code, CharSequence message) {
                once.run();
            }
        });
    }

    private void showWaiting() {
        String html = "<html><head><meta name='viewport' content='width=device-width,initial-scale=1'></head>"
                + "<body style='font-family:sans-serif;text-align:center;padding:30vh 24px 0;color:#15803d'>"
                + "<div style='font-size:64px'>&#128274;</div><p>" + Html.escapeHtml(getString(R.string.touch_or_look))
                + "</p></body></html>";
        web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null);
    }

    private void quickLogin(String next) {
        String key = quickKey();
        if (key == null) {
            Toast.makeText(this, R.string.not_set_up, Toast.LENGTH_LONG).show();
            loadStart(next);
            return;
        }
        if (!biometricReady()) {
            Toast.makeText(this, R.string.no_biometric, Toast.LENGTH_LONG).show();
            loadStart(next);
            return;
        }
        showWaiting();
        io.execute(() -> {
            try {
                JSONObject ask = new JSONObject().put("step", "challenge").put("key", key);
                Reply r = post(loginUrl(), ask, false);
                if (!r.json.optBoolean("ok")) {
                    if (r.json.optBoolean("forget")) {
                        forgetKey();
                    }
                    String why = r.json.optString("error", getString(R.string.network_problem));
                    runOnUiThread(() -> {
                        Toast.makeText(this, why, Toast.LENGTH_LONG).show();
                        loadStart(next);
                    });
                    return;
                }
                String challenge = r.json.getString("challenge");
                runOnUiThread(() -> askBiometric(getString(R.string.touch_or_look),
                        () -> io.execute(() -> finishQuickLogin(key, challenge, next)),
                        () -> loadStart(next)));
            } catch (Exception e) {
                runOnUiThread(() -> {
                    Toast.makeText(this, R.string.network_problem, Toast.LENGTH_LONG).show();
                    loadStart(next);
                });
            }
        });
    }

    private void finishQuickLogin(String key, String challenge, String next) {
        try {
            Signature sig = Signature.getInstance("SHA256withECDSA");
            sig.initSign(privateKey());
            sig.update(("HBMS-APP-LOGIN:" + challenge).getBytes(StandardCharsets.UTF_8));
            JSONObject body = new JSONObject().put("key", key).put("next", next == null ? "" : next)
                    .put("signature", b64(sig.sign()));
            Reply r = post(loginUrl(), body, false);
            if (r.json.optBoolean("ok")) {
                CookieManager cm = CookieManager.getInstance();
                for (String c : r.cookies) {
                    cm.setCookie(base("/"), c);  // the new session: the site shows the person signed in
                }
                cm.flush();
                String to = r.json.optString("next", "");
                runOnUiThread(() -> loadStart(to));
                return;
            }
            if (r.json.optBoolean("forget")) {
                forgetKey();
            }
            String why = r.json.optString("error", getString(R.string.network_problem));
            runOnUiThread(() -> {
                Toast.makeText(this, why, Toast.LENGTH_LONG).show();
                loadStart(next);
            });
        } catch (Exception e) {
            runOnUiThread(() -> {
                Toast.makeText(this, R.string.network_problem, Toast.LENGTH_LONG).show();
                loadStart(next);
            });
        }
    }

    /** After a page loads: right after a password sign-in, offer fingerprint / face once. */
    private void afterPage(Uri u) {
        String path = u.getPath() == null ? "" : u.getPath();
        boolean staff = "staff".equals(BuildConfig.AREA);
        String area = staff ? "/staff/" : "/portal/";
        boolean loginPage = path.startsWith(area + "login") || path.startsWith(area + "mfa");
        if (loginPage) {
            sawLoginPage = true;
            return;
        }
        if (sawLoginPage && path.startsWith(area) && !path.startsWith(area + "logout")
                && !path.startsWith(area + "password")) {
            sawLoginPage = false;
            offerEnroll(false);
        }
    }

    private void offerEnroll(boolean force) {
        if (!biometricReady() || quickKey() != null) {
            return;
        }
        if (!force && (offeredThisRun || prefs().getBoolean("declined", false))) {
            return;
        }
        offeredThisRun = true;
        new AlertDialog.Builder(this)
                .setTitle(R.string.offer_title)
                .setMessage(R.string.offer_text)
                .setPositiveButton(R.string.offer_yes, (d, w) -> enroll())
                .setNegativeButton(R.string.offer_later, null)
                .setNeutralButton(R.string.offer_never, (d, w) -> prefs().edit().putBoolean("declined", true).apply())
                .show();
    }

    private void enroll() {
        if (!biometricReady()) {
            Toast.makeText(this, R.string.no_biometric, Toast.LENGTH_LONG).show();
            return;
        }
        askBiometric(getString(R.string.confirm_setup), () -> io.execute(() -> {
            try {
                KeyPair pair = makeKey();
                JSONObject body = new JSONObject()
                        .put("public_key", b64(pair.getPublic().getEncoded()))
                        .put("name", (Build.MANUFACTURER + " " + Build.MODEL).trim());
                Reply r = post(enrollUrl(), body, true);
                if (r.json.optBoolean("ok")) {
                    prefs().edit().putString("key", r.json.getString("key")).remove("declined").apply();
                    runOnUiThread(() -> {
                        Toast.makeText(this, R.string.setup_done, Toast.LENGTH_LONG).show();
                        web.reload();
                    });
                } else {
                    deleteKey();
                    String why = r.json.optString("error", "");
                    runOnUiThread(() -> Toast.makeText(this, getString(R.string.setup_failed, why), Toast.LENGTH_LONG).show());
                }
            } catch (Exception e) {
                deleteKey();
                runOnUiThread(() -> Toast.makeText(this, getString(R.string.setup_failed, e.getClass().getSimpleName()),
                        Toast.LENGTH_LONG).show());
            }
        }), () -> { });
    }

    private void appLink(Uri u) {
        Uri parts = Uri.parse("hbms-app://" + u.getEncodedSchemeSpecificPart());
        String what = parts.getHost() == null ? "" : parts.getHost();
        if (what.equals("enroll")) {
            if (quickKey() != null) {
                Toast.makeText(this, R.string.setup_done, Toast.LENGTH_SHORT).show();
                return;
            }
            enroll();
        } else if (what.equals("login")) {
            if (quickKey() == null) {
                Toast.makeText(this, R.string.not_set_up, Toast.LENGTH_LONG).show();
                return;
            }
            quickLogin(parts.getQueryParameter("next"));
        }
    }

    private KeyPair makeKey() throws Exception {
        deleteKey();
        KeyPairGenerator g = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore");
        g.initialize(new KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build());
        return g.generateKeyPair();
    }

    private PrivateKey privateKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        return (PrivateKey) ks.getKey(KEY_ALIAS, null);
    }

    private void deleteKey() {
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            if (ks.containsAlias(KEY_ALIAS)) {
                ks.deleteEntry(KEY_ALIAS);
            }
        } catch (Exception ignored) {
            // nothing to remove
        }
    }

    private void forgetKey() {
        prefs().edit().remove("key").apply();
        deleteKey();
    }

    private static String b64(byte[] data) {
        return Base64.encodeToString(data, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
    }

    private static final class Reply {
        JSONObject json = new JSONObject();
        List<String> cookies = new ArrayList<>();
    }

    /** POST JSON to the billing server. withSession: send the signed-in cookies + CSRF token (setting up). */
    private Reply post(String url, JSONObject body, boolean withSession) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setRequestMethod("POST");
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setInstanceFollowRedirects(false);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("User-Agent", userAgent);
            c.setRequestProperty("Origin", base(""));
            c.setRequestProperty("Referer", BuildConfig.START_URL);
            if (withSession) {
                String cookies = CookieManager.getInstance().getCookie(base("/"));
                if (cookies != null) {
                    c.setRequestProperty("Cookie", cookies);
                    for (String part : cookies.split(";")) {
                        String p = part.trim();
                        if (p.startsWith("csrftoken=")) {
                            c.setRequestProperty("X-CSRFToken", p.substring("csrftoken=".length()));
                        }
                    }
                }
            }
            try (OutputStream out = c.getOutputStream()) {
                out.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = c.getResponseCode();
            Reply r = new Reply();
            for (Map.Entry<String, List<String>> h : c.getHeaderFields().entrySet()) {
                if (h.getKey() != null && h.getKey().equalsIgnoreCase("Set-Cookie")) {
                    r.cookies.addAll(h.getValue());
                }
            }
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in != null) {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                int n;
                while ((n = in.read(chunk)) > 0) {
                    buf.write(chunk, 0, n);
                }
                in.close();
                try {
                    r.json = new JSONObject(buf.toString("UTF-8"));
                } catch (Exception notJson) {
                    r.json = new JSONObject().put("ok", false)
                            .put("error", code == 302 || code == 403 ? "Sign in again with your password first." : "HTTP " + code);
                }
            }
            return r;
        } finally {
            c.disconnect();
        }
    }

    // ------------------------------------------------------------------ back button, saving the page
    @Override
    public void onBackPressed() {
        if (web.canGoBack()) {
            web.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    protected void onPause() {
        CookieManager.getInstance().flush();
        web.onPause();
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        web.onResume();
    }

    @Override
    protected void onDestroy() {
        if (fileCallback != null) {
            fileCallback.onReceiveValue(null);
            fileCallback = null;
        }
        web.destroy();
        io.shutdown();
        super.onDestroy();
    }
}
