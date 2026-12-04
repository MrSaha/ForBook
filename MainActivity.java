package com.itqa.book;

import android.app.Activity;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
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

    // The app asks GitHub "has it changed?" on every launch and every time it comes
    // back to the foreground (at most once per MIN_GAP_MS per file). The question is
    // asked with an ETag, so when nothing changed GitHub answers 304 (a few hundred
    // bytes, no download). The 2.6 MB file is downloaded only when it really changed.
    private static final long MIN_GAP_MS = 20L * 1000; // 20 seconds

    private static final String[] FILES = {"questions.json", "index.html"};

    private static final String TAG = "BookUpdate";

    // raw.githubusercontent.com first (same source the website uses, always fresh).
    // CDNs such as jsDelivr cache branch files for hours, so they are tried last.
    private static java.util.List<String> orderedBases() {
        java.util.List<String> first = new java.util.ArrayList<>();
        java.util.List<String> last = new java.util.ArrayList<>();
        for (String b : BuildConfig.BASE_URLS.split(",")) {
            b = b.trim();
            if (b.isEmpty()) continue;
            if (b.contains("jsdelivr") || b.contains("githack") || b.contains("statically")) last.add(b);
            else first.add(b);
        }
        first.addAll(last);
        return first;
    }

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

    // Start a background check unless one just ran (or is running) for this file.
    private void refreshIfStale(final String name) {
        long age = System.currentTimeMillis() - prefs.getLong("at_" + name, 0L);
        if (hasCache(name) && age >= 0 && age < MIN_GAP_MS) return;
        if (!busy.add(name)) return;
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (refresh(name)) {
                        // New data was just stored: show it now instead of next launch.
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (!isFinishing() && !isDestroyed() && web != null) web.reload();
                            }
                        });
                    }
                } catch (Exception ignored) {
                } finally {
                    busy.remove(name);
                }
            }
        });
    }

    // Returns true only when a new copy was downloaded and stored.
    private boolean refresh(String name) {
        boolean have = hasCache(name);
        String etag = have ? prefs.getString("etag_" + name, null) : null;
        for (String base : orderedBases()) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(base + name + "?t=" + System.currentTimeMillis()).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(25000);
                // Conditional request: if the file is unchanged GitHub answers 304
                // and nothing is downloaded.
                if (etag != null) c.setRequestProperty("If-None-Match", etag);
                c.setRequestProperty("Cache-Control", "no-cache");
                int code = c.getResponseCode();
                long now = System.currentTimeMillis();
                if (code == 304 && have) {
                    prefs.edit().putLong("at_" + name, now).apply();
                    return false;
                }
                if (code != 200) {
                    Log.w(TAG, "HTTP " + code + " for " + base + name);
                    continue;
                }
                byte[] d = readAll(c.getInputStream());
                if (!valid(name, d)) {
                    Log.w(TAG, "Invalid content from " + base + name);
                    continue;
                }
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
                return true;
            } catch (Exception e) {
                // offline or error: keep whatever we already have
                Log.w(TAG, "Update failed for " + base + name + ": " + e);
            } finally {
                if (c != null) c.disconnect();
            }
        }
        return false;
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
    protected void onResume() {
        super.onResume();
        if (prefs == null) return;
        for (String n : FILES) refreshIfStale(n);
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
