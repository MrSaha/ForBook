package com.itqa.book;

import android.app.Activity;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import androidx.webkit.WebViewAssetLoader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    // How long a downloaded copy counts as fresh. Inside this window the app
    // makes NO network request at all. Change to taste (12 hours by default).
    private static final long TTL_MS = 12L * 60 * 60 * 1000;

    private static final String[] FILES = {"questions.json", "index.html"};

    private WebView web;
    private SharedPreferences prefs;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Set<String> busy = ConcurrentHashMap.newKeySet();

    private File cacheOf(String name) {
        return new File(getFilesDir(), name);
    }

    private boolean hasCache(String name) {
        File f = cacheOf(name);
        return f.isFile() && f.length() > 0;
    }

    private WebResourceResponse respond(String name, InputStream in) {
        String mime = name.endsWith(".json") ? "application/json" : "text/html";
        Map<String, String> h = new HashMap<>();
        h.put("Cache-Control", "no-store");
        h.put("Access-Control-Allow-Origin", "*");
        return new WebResourceResponse(mime, "UTF-8", 200, "OK", h, in);
    }

    private WebResourceResponse fromCache(String name) {
        if (!hasCache(name)) return null;
        try {
            return respond(name, new FileInputStream(cacheOf(name)));
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) bo.write(buf, 0, n);
            return bo.toByteArray();
        } finally {
            in.close();
        }
    }

    // Reject error pages / truncated files so they never replace a good cache.
    private static boolean valid(String name, byte[] d) throws Exception {
        String head = new String(d, 0, Math.min(d.length, 300), "UTF-8").trim().toLowerCase();
        return name.endsWith(".json")
                ? (d.length > 1000 && head.startsWith("{"))
                : (head.contains("<!doctype html") || head.contains("<html"));
    }

    // Start a background refresh only if the cached copy is missing or older than TTL_MS.
    private void refreshIfStale(final String name) {
        long age = System.currentTimeMillis() - prefs.getLong("at_" + name, 0L);
        if (hasCache(name) && age >= 0 && age < TTL_MS) return;
        if (!busy.add(name)) return;
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    refresh(name);
                } catch (Exception ignored) {
                } finally {
                    busy.remove(name);
                }
            }
        });
    }

    private void refresh(String name) {
        boolean have = hasCache(name);
        String etag = have ? prefs.getString("etag_" + name, null) : null;
        for (String base : BuildConfig.BASE_URLS.split(",")) {
            base = base.trim();
            if (base.isEmpty()) continue;
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(base + name).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(25000);
                // Conditional request: if the file is unchanged GitHub answers 304
                // and nothing is downloaded.
                if (etag != null) c.setRequestProperty("If-None-Match", etag);
                int code = c.getResponseCode();
                long now = System.currentTimeMillis();
                if (code == 304 && have) {
                    prefs.edit().putLong("at_" + name, now).apply();
                    return;
                }
                if (code != 200) continue;
                byte[] d = readAll(c.getInputStream());
                if (!valid(name, d)) continue;
                // Write to a temp file first so a failure never corrupts the old cache.
                File tmp = new File(getFilesDir(), name + ".tmp");
                FileOutputStream f = new FileOutputStream(tmp);
                try {
                    f.write(d);
                } finally {
                    f.close();
                }
                if (!tmp.renameTo(cacheOf(name))) {
                    tmp.delete();
                    continue;
                }
                prefs.edit()
                        .putString("etag_" + name, c.getHeaderField("ETag"))
                        .putLong("at_" + name, now)
                        .apply();
                return;
            } catch (Exception e) {
                // offline or error: keep whatever we already have
            } finally {
                if (c != null) c.disconnect();
            }
        }
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("data_cache", MODE_PRIVATE);

        // A new APK ships newer bundled files than an old cache may hold: start clean.
        if (prefs.getInt("ver", -1) != BuildConfig.VERSION_CODE) {
            for (String n : FILES) cacheOf(n).delete();
            prefs.edit().clear().putInt("ver", BuildConfig.VERSION_CODE).apply();
        }

        web = new WebView(this);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                String p = u.getPath();
                if (p != null && (p.endsWith("/questions.json") || p.endsWith("/index.html"))) {
                    String name = p.substring(p.lastIndexOf('/') + 1);
                    refreshIfStale(name);               // background, only when stale
                    WebResourceResponse res = fromCache(name);
                    if (res != null) return res;        // cache first
                }
                // No cache yet (first launch): use the copy bundled inside the APK.
                return loader.shouldInterceptRequest(u);
            }
        });
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html");
    }

    @Override
    protected void onDestroy() {
        io.shutdown();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack(); else super.onBackPressed();
    }
}
