package com.itqa.book;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import androidx.webkit.WebViewAssetLoader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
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

    // ---------------------------------------------------------------------
    // Share an answer (PNG image / PDF) with other apps from inside the WebView.
    // The page calls AndroidShare.shareFile(base64, fileName, mime, title);
    // the file is written to the app cache and handed to the Android share sheet
    // through a tiny ContentProvider (no extra XML resource files needed).
    // ---------------------------------------------------------------------
    static final String SHARE_AUTH = "com.itqa.book.share";

    public static class ShareProvider extends ContentProvider {
        @Override
        public boolean onCreate() {
            return true;
        }

        private File resolve(Uri uri) throws FileNotFoundException {
            Context ctx = getContext();
            String name = uri.getLastPathSegment();
            if (ctx == null || name == null) throw new FileNotFoundException();
            try {
                File dir = new File(ctx.getCacheDir(), "share").getCanonicalFile();
                File f = new File(dir, name).getCanonicalFile();
                if (!f.getPath().startsWith(dir.getPath() + File.separator) || !f.isFile()) {
                    throw new FileNotFoundException();
                }
                return f;
            } catch (IOException e) {
                throw new FileNotFoundException();
            }
        }

        @Override
        public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
            return ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY);
        }

        @Override
        public String getType(Uri uri) {
            String n = String.valueOf(uri.getLastPathSegment()).toLowerCase();
            if (n.endsWith(".pdf")) return "application/pdf";
            if (n.endsWith(".png")) return "image/png";
            return "application/octet-stream";
        }

        @Override
        public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
            try {
                File f = resolve(uri);
                String[] cols = projection != null ? projection
                        : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
                MatrixCursor c = new MatrixCursor(cols, 1);
                Object[] row = new Object[cols.length];
                for (int i = 0; i < cols.length; i++) {
                    if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) row[i] = f.getName();
                    else if (OpenableColumns.SIZE.equals(cols[i])) row[i] = f.length();
                }
                c.addRow(row);
                return c;
            } catch (FileNotFoundException e) {
                return null;
            }
        }

        @Override
        public Uri insert(Uri uri, ContentValues values) {
            return null;
        }

        @Override
        public int delete(Uri uri, String selection, String[] selectionArgs) {
            return 0;
        }

        @Override
        public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
            return 0;
        }
    }

    public class ShareBridge {
        @JavascriptInterface
        public void shareFile(final String b64, final String fileName, final String mime, final String title) {
            // Own thread: the shared single-thread executor may be busy downloading updates.
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        byte[] data = Base64.decode(b64, Base64.DEFAULT);
                        String safe = String.valueOf(fileName).replaceAll("[^A-Za-z0-9._-]", "_");
                        if (safe.isEmpty()) safe = "share";
                        File dir = new File(getCacheDir(), "share");
                        if (!dir.isDirectory()) dir.mkdirs();
                        File[] old = dir.listFiles();
                        if (old != null) for (File o : old) o.delete();
                        FileOutputStream fo = new FileOutputStream(new File(dir, safe));
                        try {
                            fo.write(data);
                        } finally {
                            fo.close();
                        }
                        final String fname = safe;
                        final Uri uri = Uri.parse("content://" + SHARE_AUTH + "/" + Uri.encode(safe));
                        final String type = "application/pdf".equals(mime) ? "application/pdf" : "image/png";
                        final String label = (title == null || title.isEmpty()) ? "Turing IT Job Solution" : title;
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    // Self-test: can our own provider open the file it is about to share?
                                    try {
                                        ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r");
                                        long sz = pfd.getStatSize();
                                        pfd.close();
                                        Log.w(TAG, "share self-test OK " + uri + " size=" + sz);
                                        if (sz <= 0) {
                                            Toast.makeText(MainActivity.this, "Share file is empty (0 bytes)", Toast.LENGTH_LONG).show();
                                            return;
                                        }
                                    } catch (Exception te) {
                                        Log.w(TAG, "share self-test FAILED: " + te);
                                        Toast.makeText(MainActivity.this, "Provider error: " + te, Toast.LENGTH_LONG).show();
                                        return;
                                    }
                                    Intent send = new Intent(Intent.ACTION_SEND);
                                    send.setType(type);
                                    send.putExtra(Intent.EXTRA_STREAM, uri);
                                    send.putExtra(Intent.EXTRA_SUBJECT, label);
                                    send.putExtra(Intent.EXTRA_TITLE, fname);
                                    // ClipData carries the real MIME type (resolved through ShareProvider.getType)
                                    // and is what the chooser copies the read-permission grant from.
                                    send.setClipData(ClipData.newUri(getContentResolver(), fname, uri));
                                    send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                                    Intent chooser = Intent.createChooser(send, label);
                                    chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                                    startActivity(chooser);
                                } catch (Exception e) {
                                    Log.w(TAG, "chooser failed: " + e);
                                    Toast.makeText(MainActivity.this, "Share failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
                                }
                            }
                        });
                    } catch (Exception e) {
                        Log.w(TAG, "shareFile failed: " + e);
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                Toast.makeText(MainActivity.this, "Share failed", Toast.LENGTH_SHORT).show();
                            }
                        });
                    }
                }
            }).start();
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
        web.addJavascriptInterface(new ShareBridge(), "AndroidShare");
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
