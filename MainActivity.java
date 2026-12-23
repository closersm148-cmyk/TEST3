package com.fagra.reader;

import android.annotation.SuppressLint;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.util.LruCache;
import android.webkit.JavascriptInterface;
import android.webkit.MimeTypeMap;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.webkit.WebViewAssetLoader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private static final String APP_HOST = "appassets.androidplatform.net";
    private static final String LIVE_INDEX_URL = "https://raw.githubusercontent.com/closersm148-cmyk/TEST3/main/app/src/main/assets/www/index.html";
    private static final String LIVE_INDEX_FILE = "live_index.html";

    private WebView webView;
    private WebViewAssetLoader assetLoader;
    private ValueCallback<Uri[]> fallbackFileCallback;

    private ActivityResultLauncher<Intent> nativePickerLauncher;
    private ActivityResultLauncher<Intent> webChooserLauncher;

    // Native PdfRenderer + LruCache RAM + prefetch background agar scroll cepat di dalam WebView
    private final Object pdfLock = new Object();
    private String cachedPdfUri = null;
    private ParcelFileDescriptor cachedPdfPfd = null;
    private PdfRenderer cachedPdfRenderer = null;
    private int cachedPdfPageCount = 0;

    private LruCache<String, byte[]> pdfPageCache;
    private final ExecutorService prefetchExecutor = Executors.newSingleThreadExecutor();
    private volatile String activePrefetchUri = null;
    private volatile int activePrefetchCenter = -1;
    private volatile int activePrefetchWidth = 1080;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().setStatusBarColor(Color.parseColor("#07111f"));
        getWindow().setNavigationBarColor(Color.parseColor("#07111f"));

        // Alokasikan cache JPEG halaman PDF hingga ~20% heap (maks 48 MB, min 12 MB)
        long maxHeapBytes = Runtime.getRuntime().maxMemory();
        int cacheBytes = (int) Math.max(12L * 1024 * 1024, Math.min(48L * 1024 * 1024, maxHeapBytes / 5));
        pdfPageCache = new LruCache<String, byte[]>(cacheBytes) {
            @Override
            protected int sizeOf(String key, byte[] value) {
                return value == null ? 0 : value.length;
            }
        };

        nativePickerLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (result.getResultCode() != RESULT_OK || result.getData() == null) return;
                    Intent data = result.getData();
                    List<Uri> uris = new ArrayList<>();
                    ClipData clip = data.getClipData();
                    if (clip != null) {
                        for (int i = 0; i < clip.getItemCount(); i++) {
                            Uri u = clip.getItemAt(i).getUri();
                            if (u != null) uris.add(u);
                        }
                    } else if (data.getData() != null) {
                        uris.add(data.getData());
                    }
                    if (uris.isEmpty()) return;

                    JSONArray arr = new JSONArray();
                    ContentResolver cr = getContentResolver();
                    for (Uri uri : uris) {
                        try {
                            cr.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        } catch (Exception ignored) {
                        }
                        arr.put(queryUriMeta(cr, uri));
                    }
                    final String json = JSONObject.quote(arr.toString());
                    webView.post(() -> webView.evaluateJavascript(
                            "window.__onNativeFilesPicked && window.__onNativeFilesPicked(" + json + ");",
                            null
                    ));
                }
        );

        webChooserLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (fallbackFileCallback == null) return;
                    Uri[] out = null;
                    if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                        Intent data = result.getData();
                        if (data.getClipData() != null) {
                            int count = data.getClipData().getItemCount();
                            out = new Uri[count];
                            for (int i = 0; i < count; i++) {
                                out[i] = data.getClipData().getItemAt(i).getUri();
                            }
                        } else if (data.getData() != null) {
                            out = new Uri[]{data.getData()};
                        }
                    }
                    fallbackFileCallback.onReceiveValue(out);
                    fallbackFileCallback = null;
                }
        );

        assetLoader = new WebViewAssetLoader.Builder()
                .setDomain(APP_HOST)
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#07111f"));
        setContentView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        // Zoom standar bawaan WebView yang ringan (tanpa tombol +/- melayang)
        settings.setSupportZoom(true);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);

        webView.addJavascriptInterface(new FaGraBridge(), "FaGraNative");

        webView.setWebViewClient(new WebViewClient() {
            @Nullable
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri reqUri = request.getUrl();
                if (reqUri != null && APP_HOST.equals(reqUri.getHost())) {
                    String path = reqUri.getPath();
                    // Muat index.html hasil Live Update jika ada
                    if ("/assets/www/index.html".equals(path)) {
                        File live = new File(getFilesDir(), LIVE_INDEX_FILE);
                        if (live.exists() && live.length() > 1024) {
                            try {
                                Map<String, String> headers = new HashMap<>();
                                headers.put("Cache-Control", "no-store");
                                return new WebResourceResponse("text/html", "UTF-8", 200, "OK", headers, new FileInputStream(live));
                            } catch (Exception ignored) {
                            }
                        }
                    }
                    if ("/native-pdf-page".equals(path)) {
                        return serveNativePdfPage(
                                reqUri.getQueryParameter("uri"),
                                reqUri.getQueryParameter("page"),
                                reqUri.getQueryParameter("w")
                        );
                    }
                    if ("/native-file".equals(path)) {
                        return serveNativeContentUri(reqUri.getQueryParameter("uri"));
                    }
                }
                return assetLoader.shouldInterceptRequest(reqUri);
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fallbackFileCallback != null) {
                    fallbackFileCallback.onReceiveValue(null);
                }
                fallbackFileCallback = callback;
                try {
                    Intent intent = params.createIntent();
                    webChooserLauncher.launch(intent);
                    return true;
                } catch (Exception e) {
                    fallbackFileCallback = null;
                    return false;
                }
            }
        });

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                webView.evaluateJavascript(
                        "(function(){ var m=document.getElementById('libraryModal'); if(m && !m.classList.contains('hidden')){ closeLibraryModal(); return 'handled'; } return 'exit'; })()",
                        res -> {
                            if (res == null || !res.contains("handled")) {
                                setEnabled(false);
                                getOnBackPressedDispatcher().onBackPressed();
                            }
                        }
                );
            }
        });

        webView.loadUrl("https://" + APP_HOST + "/assets/www/index.html");
    }

    @Override
    protected void onDestroy() {
        prefetchExecutor.shutdownNow();
        closeCachedPdf();
        if (pdfPageCache != null) {
            pdfPageCache.evictAll();
        }
        super.onDestroy();
    }

    private void closeCachedPdf() {
        synchronized (pdfLock) {
            try {
                if (cachedPdfRenderer != null) cachedPdfRenderer.close();
            } catch (Exception ignored) {}
            try {
                if (cachedPdfPfd != null) cachedPdfPfd.close();
            } catch (Exception ignored) {}
            cachedPdfRenderer = null;
            cachedPdfPfd = null;
            cachedPdfUri = null;
            cachedPdfPageCount = 0;
        }
    }

    private PdfRenderer getOrOpenPdfRenderer(String uriStr) throws Exception {
        if (uriStr.equals(cachedPdfUri) && cachedPdfRenderer != null) {
            return cachedPdfRenderer;
        }
        closeCachedPdf();
        if (pdfPageCache != null) {
            pdfPageCache.evictAll();
        }
        Uri uri = Uri.parse(uriStr);
        ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r");
        if (pfd == null) throw new IllegalStateException("Tidak bisa membuka file PDF.");
        cachedPdfPfd = pfd;
        cachedPdfRenderer = new PdfRenderer(pfd);
        cachedPdfUri = uriStr;
        cachedPdfPageCount = cachedPdfRenderer.getPageCount();
        return cachedPdfRenderer;
    }

    private String makePageCacheKey(String uriStr, int pageIdx, int reqW) {
        return uriStr + "|" + pageIdx + "|" + reqW;
    }

    private byte[] renderPdfPageToJpeg(String uriStr, int pageIdx, int reqW) throws Exception {
        String key = makePageCacheKey(uriStr, pageIdx, reqW);
        byte[] hit = pdfPageCache.get(key);
        if (hit != null) return hit;

        byte[] jpegBytes;
        synchronized (pdfLock) {
            hit = pdfPageCache.get(key);
            if (hit != null) return hit;

            PdfRenderer.Page page = null;
            Bitmap bitmap = null;
            try {
                PdfRenderer renderer = getOrOpenPdfRenderer(uriStr);
                if (pageIdx < 0 || pageIdx >= renderer.getPageCount()) {
                    return null;
                }
                page = renderer.openPage(pageIdx);
                int pw = Math.max(1, page.getWidth());
                int ph = Math.max(1, page.getHeight());
                float scale = (float) reqW / (float) pw;
                int bw = Math.max(1, Math.round(pw * scale));
                int bh = Math.max(1, Math.round(ph * scale));
                if (bh > 5120) {
                    float clamp = 5120f / (float) bh;
                    bh = 5120;
                    bw = Math.max(1, Math.round(bw * clamp));
                }

                bitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(bitmap);
                canvas.drawColor(Color.WHITE);
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);

                ByteArrayOutputStream baos = new ByteArrayOutputStream(bw * bh / 8);
                bitmap.compress(Bitmap.CompressFormat.JPEG, 95, baos);
                jpegBytes = baos.toByteArray();
            } finally {
                if (page != null) {
                    try { page.close(); } catch (Exception ignored) {}
                }
                if (bitmap != null && !bitmap.isRecycled()) {
                    bitmap.recycle();
                }
            }
        }
        if (jpegBytes != null && jpegBytes.length > 0) {
            pdfPageCache.put(key, jpegBytes);
        }
        return jpegBytes;
    }

    private void schedulePrefetch(String uriStr, int centerIdx, int reqW) {
        if (reqW <= 400) return; // Abaikan thumbnail kecil (cover library)
        activePrefetchUri = uriStr;
        activePrefetchCenter = centerIdx;
        activePrefetchWidth = reqW;
        prefetchExecutor.execute(() -> {
            if (!uriStr.equals(activePrefetchUri) || centerIdx != activePrefetchCenter) return;
            int total = cachedPdfPageCount;
            if (total <= 0) return;

            // Fase 1: Prioritas instan di sekitar halaman yang sedang dibuka (±3 halaman)
            int[] nearOffsets = new int[]{1, 2, -1, 3, -2, 4};
            for (int off : nearOffsets) {
                if (!uriStr.equals(activePrefetchUri) || centerIdx != activePrefetchCenter) return;
                int target = centerIdx + off;
                if (target < 0 || target >= total) continue;
                String key = makePageCacheKey(uriStr, target, reqW);
                if (pdfPageCache.get(key) != null) continue;
                try {
                    renderPdfPageToJpeg(uriStr, target, reqW);
                } catch (Exception ignored) {
                    return;
                }
            }

            // Fase 2: Lanjut muat halaman berikutnya di background (PDF tipis bisa langsung full, PDF tebal dibatasi agar RAM aman)
            int maxPrefetch = Math.min(total, 60);
            int prefetched = 0;
            int maxCacheBytes = (int) (pdfPageCache.maxSize() * 0.85);
            for (int step = 5; step < total && prefetched < maxPrefetch; step++) {
                if (!uriStr.equals(activePrefetchUri) || centerIdx != activePrefetchCenter) return;
                if (pdfPageCache.size() >= maxCacheBytes) break;
                int target = centerIdx + step;
                if (target >= total) break;
                String key = makePageCacheKey(uriStr, target, reqW);
                if (pdfPageCache.get(key) != null) continue;
                try {
                    renderPdfPageToJpeg(uriStr, target, reqW);
                    prefetched++;
                } catch (Exception ignored) {
                    break;
                }
            }
        });
    }

    private WebResourceResponse serveNativePdfPage(@Nullable String uriStr, @Nullable String pageStr, @Nullable String wStr) {
        if (uriStr == null || uriStr.isEmpty()) {
            return new WebResourceResponse("text/plain", "UTF-8", 400, "Bad Request", null, null);
        }
        int pageIdx = 0;
        int reqW = 1080;
        try { pageIdx = Integer.parseInt(pageStr); } catch (Exception ignored) {}
        try { reqW = Integer.parseInt(wStr); } catch (Exception ignored) {}
        reqW = Math.max(200, Math.min(2160, reqW));

        try {
            byte[] jpegBytes = renderPdfPageToJpeg(uriStr, pageIdx, reqW);
            if (jpegBytes == null) {
                return new WebResourceResponse("text/plain", "UTF-8", 404, "Page Not Found", null, null);
            }
            schedulePrefetch(uriStr, pageIdx, reqW);
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "public, max-age=300");
            headers.put("Access-Control-Allow-Origin", "https://" + APP_HOST);
            return new WebResourceResponse("image/jpeg", null, 200, "OK", headers, new ByteArrayInputStream(jpegBytes));
        } catch (Exception e) {
            return new WebResourceResponse("text/plain", "UTF-8", 500, "Render Error", null, null);
        }
    }

    private JSONObject queryUriMeta(ContentResolver cr, Uri uri) {
        JSONObject obj = new JSONObject();
        String name = "Dokumen";
        long size = 0L;
        String mime = cr.getType(uri);

        try (Cursor cursor = cr.query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (nameIdx >= 0 && !cursor.isNull(nameIdx)) name = cursor.getString(nameIdx);
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx);
            }
        } catch (Exception ignored) {}

        if (mime == null || mime.isEmpty()) {
            mime = guessMimeFromName(name);
        }
        try {
            obj.put("uri", uri.toString());
            obj.put("name", name);
            obj.put("size", size);
            obj.put("mime", mime);
        } catch (Exception ignored) {}
        return obj;
    }

    private String guessMimeFromName(String name) {
        String lower = name == null ? "" : name.toLowerCase();
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".zip") || lower.endsWith(".cbz")) return "application/zip";
        if (lower.endsWith(".rar") || lower.endsWith(".cbr")) return "application/x-rar-compressed";
        int dot = lower.lastIndexOf('.');
        if (dot >= 0) {
            String ext = lower.substring(dot + 1);
            String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (m != null) return m;
        }
        return "application/octet-stream";
    }

    @Nullable
    private WebResourceResponse serveNativeContentUri(@Nullable String uriStr) {
        if (uriStr == null || uriStr.isEmpty()) {
            return new WebResourceResponse("text/plain", "UTF-8", 400, "Bad Request", null, null);
        }
        try {
            Uri uri = Uri.parse(uriStr);
            ContentResolver cr = getContentResolver();
            String mime = cr.getType(uri);
            if (mime == null || mime.isEmpty()) mime = "application/octet-stream";
            InputStream raw = cr.openInputStream(uri);
            if (raw == null) {
                return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", null, null);
            }
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "no-store");
            headers.put("Access-Control-Allow-Origin", "https://" + APP_HOST);
            return new WebResourceResponse(mime, null, 200, "OK", headers, new BufferedInputStream(raw, 65536));
        } catch (Exception e) {
            return new WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", null, null);
        }
    }

    private void launchDocumentPicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        nativePickerLauncher.launch(intent);
    }

    private String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(data);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private byte[] readAllBytes(InputStream is) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (InputStream bis = new BufferedInputStream(is)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = bis.read(buf)) >= 0) {
                baos.write(buf, 0, n);
            }
        }
        return baos.toByteArray();
    }

    private byte[] readCurrentLocalIndex() {
        File live = new File(getFilesDir(), LIVE_INDEX_FILE);
        if (live.exists() && live.length() > 1024) {
            try (FileInputStream fis = new FileInputStream(live)) {
                return readAllBytes(fis);
            } catch (Exception ignored) {}
        }
        try (InputStream assetIs = getAssets().open("www/index.html")) {
            return readAllBytes(assetIs);
        } catch (Exception ignored) {}
        return null;
    }

    private void runLiveUpdate() {
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(LIVE_INDEX_URL + "?t=" + System.currentTimeMillis());
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(20000);
                conn.setUseCaches(false);
                int code = conn.getResponseCode();
                if (code != 200) {
                    notifyUpdateResult(false, "Gagal mengunduh (HTTP " + code + "). Pastikan repo TEST3 Public.");
                    return;
                }
                byte[] remoteBytes = readAllBytes(conn.getInputStream());
                String check = new String(remoteBytes, 0, Math.min(remoteBytes.length, 512), "UTF-8").toLowerCase();
                if (remoteBytes.length < 2048 || (!check.contains("<!doctype html") && !check.contains("<html"))) {
                    notifyUpdateResult(false, "File update tidak valid.");
                    return;
                }

                // Bandingkan SHA-256 dengan index.html aktif agar tidak menimpa kalau isinya sudah sama
                byte[] localBytes = readCurrentLocalIndex();
                if (localBytes != null) {
                    String remoteHash = sha256Hex(remoteBytes);
                    String localHash = sha256Hex(localBytes);
                    if (!remoteHash.isEmpty() && remoteHash.equals(localHash)) {
                        notifyUpdateResult(false, "Sudah versi terbaru.");
                        return;
                    }
                }

                File tmp = new File(getFilesDir(), LIVE_INDEX_FILE + ".tmp");
                File dest = new File(getFilesDir(), LIVE_INDEX_FILE);
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    fos.write(remoteBytes);
                }
                if (dest.exists()) dest.delete();
                if (!tmp.renameTo(dest)) {
                    try (FileOutputStream fos = new FileOutputStream(dest)) {
                        fos.write(remoteBytes);
                    }
                    tmp.delete();
                }
                notifyUpdateResult(true, "Update berhasil! Memuat versi terbaru...");
            } catch (Exception e) {
                notifyUpdateResult(false, "Gagal terhubung ke GitHub: " + (e.getMessage() == null ? "Cek koneksi internet." : e.getMessage()));
            } finally {
                if (conn != null) conn.disconnect();
            }
        }).start();
    }

    private void notifyUpdateResult(boolean ok, String msg) {
        final String qMsg = JSONObject.quote(msg == null ? "" : msg);
        webView.post(() -> webView.evaluateJavascript(
                "window.__onNativeUpdateResult && window.__onNativeUpdateResult(" + ok + ", " + qMsg + ");",
                null
        ));
    }

    public class FaGraBridge {
        @JavascriptInterface
        public void openFilePicker() {
            runOnUiThread(() -> launchDocumentPicker());
        }

        @JavascriptInterface
        public String getPdfInfo(String uriStr) {
            JSONObject obj = new JSONObject();
            synchronized (pdfLock) {
                PdfRenderer.Page page = null;
                try {
                    PdfRenderer renderer = getOrOpenPdfRenderer(uriStr);
                    int count = renderer.getPageCount();
                    int w = 0;
                    int h = 0;
                    if (count > 0) {
                        page = renderer.openPage(0);
                        w = page.getWidth();
                        h = page.getHeight();
                    }
                    obj.put("pageCount", count);
                    obj.put("width", w);
                    obj.put("height", h);
                } catch (Exception e) {
                    try { obj.put("error", e.getMessage()); } catch (Exception ignored) {}
                } finally {
                    if (page != null) {
                        try { page.close(); } catch (Exception ignored) {}
                    }
                }
            }
            return obj.toString();
        }

        @JavascriptInterface
        public void updateFromGitHub() {
            runLiveUpdate();
        }

        @JavascriptInterface
        public void openAppSettings() {
            runOnUiThread(() -> {
                Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                intent.setData(Uri.fromParts("package", getPackageName(), null));
                startActivity(intent);
            });
        }
    }
}
