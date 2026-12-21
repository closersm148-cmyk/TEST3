package com.fagra.reader;

import android.annotation.SuppressLint;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.provider.Settings;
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
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class MainActivity extends AppCompatActivity {

    private static final String APP_HOST = "appassets.androidplatform.net";
    private WebView webView;
    private WebViewAssetLoader assetLoader;
    private ValueCallback<Uri[]> fallbackFileCallback;

    private ActivityResultLauncher<Intent> nativePickerLauncher;
    private ActivityResultLauncher<Intent> webChooserLauncher;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().setStatusBarColor(Color.parseColor("#07111f"));
        getWindow().setNavigationBarColor(Color.parseColor("#07111f"));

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

        webView.addJavascriptInterface(new FaGraBridge(), "FaGraNative");

        webView.setWebViewClient(new WebViewClient() {
            @Nullable
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri reqUri = request.getUrl();
                if (reqUri != null && APP_HOST.equals(reqUri.getHost()) && "/native-file".equals(reqUri.getPath())) {
                    return serveNativeContentUri(reqUri.getQueryParameter("uri"), request.getRequestHeaders());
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

    private static String getHeaderIgnoreCase(Map<String, String> headers, String key) {
        if (headers == null) return null;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(key)) {
                return entry.getValue();
            }
        }
        return null;
    }

    @Nullable
    private WebResourceResponse serveNativeContentUri(@Nullable String uriStr, Map<String, String> reqHeaders) {
        if (uriStr == null || uriStr.isEmpty()) {
            return new WebResourceResponse("text/plain", "UTF-8", 400, "Bad Request", null, null);
        }
        try {
            Uri uri = Uri.parse(uriStr);
            ContentResolver cr = getContentResolver();
            String mime = cr.getType(uri);
            if (mime == null || mime.isEmpty()) mime = "application/octet-stream";

            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "no-store");
            headers.put("Access-Control-Allow-Origin", "https://" + APP_HOST);
            headers.put("Accept-Ranges", "bytes");

            String rangeHeader = getHeaderIgnoreCase(reqHeaders, "Range");
            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                ParcelFileDescriptor pfd = cr.openFileDescriptor(uri, "r");
                if (pfd != null) {
                    long total = pfd.getStatSize();
                    if (total > 0) {
                        String spec = rangeHeader.substring("bytes=".length()).split(",")[0].trim();
                        String[] parts = spec.split("-", -1);
                        long start = parts[0].isEmpty() ? 0 : Long.parseLong(parts[0]);
                        long end = (parts.length < 2 || parts[1].isEmpty()) ? (total - 1) : Long.parseLong(parts[1]);
                        if (start < 0) start = 0;
                        if (end >= total) end = total - 1;
                        if (start > end) {
                            pfd.close();
                            headers.put("Content-Range", "bytes */" + total);
                            return new WebResourceResponse("text/plain", "UTF-8", 416, "Range Not Satisfiable", headers, null);
                        }
                        long length = end - start + 1;
                        FileInputStream fis = new FileInputStream(pfd.getFileDescriptor());
                        fis.getChannel().position(start);
                        headers.put("Content-Range", "bytes " + start + "-" + end + "/" + total);
                        headers.put("Content-Length", String.valueOf(length));
                        InputStream limited = new LimitedPfdInputStream(fis, pfd, length);
                        return new WebResourceResponse(mime, null, 206, "Partial Content", headers, limited);
                    }
                    pfd.close();
                }
            }

            InputStream raw = cr.openInputStream(uri);
            if (raw == null) {
                return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", null, null);
            }
            return new WebResourceResponse(mime, null, 200, "OK", headers, new BufferedInputStream(raw, 65536));
        } catch (Exception e) {
            return new WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", null, null);
        }
    }

    private static final class LimitedPfdInputStream extends InputStream {
        private final InputStream in;
        private final ParcelFileDescriptor pfd;
        private long remaining;

        LimitedPfdInputStream(InputStream in, ParcelFileDescriptor pfd, long length) {
            this.in = new BufferedInputStream(in, 32768);
            this.pfd = pfd;
            this.remaining = length;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) return -1;
            int b = in.read();
            if (b >= 0) remaining--;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) return -1;
            int toRead = (int) Math.min(len, remaining);
            int n = in.read(b, off, toRead);
            if (n > 0) remaining -= n;
            return n;
        }

        @Override
        public void close() throws IOException {
            try {
                in.close();
            } finally {
                pfd.close();
            }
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

    public class FaGraBridge {
        @JavascriptInterface
        public void openFilePicker() {
            runOnUiThread(() -> launchDocumentPicker());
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
