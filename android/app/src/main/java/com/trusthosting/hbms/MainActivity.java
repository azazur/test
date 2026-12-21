package com.trusthosting.hbms;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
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
        s.setUserAgentString(s.getUserAgentString() + " HBMS-Android/" + BuildConfig.VERSION_NAME);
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
            web.loadUrl(BuildConfig.START_URL);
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
        super.onDestroy();
    }
}
