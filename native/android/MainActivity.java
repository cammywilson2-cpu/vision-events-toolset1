package com.visioneventsglasgow.toolset;

import android.Manifest;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.SystemClock;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintManager;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Log;
import android.view.View;
import android.view.Window;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebViewClient;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends BridgeActivity {
    private static final String TAG = "VisionEventsToolset";
    private static final String JS_BRIDGE_NAME = "VisionAndroid";
    private static final int REQUEST_WRITE_EXTERNAL_STORAGE = 4101;
    private static final long PRINT_DEBOUNCE_MS = 400L;

    private final Map<String, PendingTransfer> pendingTransfers = new ConcurrentHashMap<>();
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();

    private boolean nativeBridgeAttached = false;
    private boolean reloadedForJsInterface = false;
    private long lastPrintRequestMs = 0L;
    private PendingLegacySave pendingLegacySave = null;
    private OnBackPressedCallback backPressedCallback;

    private static final class PendingTransfer {
        final File tempFile;
        final FileOutputStream outputStream;
        final String filename;
        final String mimeType;
        String leftoverBase64 = "";

        PendingTransfer(File tempFile, FileOutputStream outputStream, String filename, String mimeType) {
            this.tempFile = tempFile;
            this.outputStream = outputStream;
            this.filename = filename;
            this.mimeType = mimeType;
        }
    }

    private static final class PendingLegacySave {
        final File tempFile;
        final String filename;
        final String mimeType;

        PendingLegacySave(File tempFile, String filename, String mimeType) {
            this.tempFile = tempFile;
            this.filename = filename;
            this.mimeType = mimeType;
        }
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        configureSystemBarsAndInsets();
        configureBackNavigation();
        attachNativeBridgeIfReady();
    }

    @Override
    public void onStart() {
        super.onStart();
        attachNativeBridgeIfReady();
    }

    @Override
    public void onDestroy() {
        for (PendingTransfer transfer : pendingTransfers.values()) {
            closeQuietly(transfer.outputStream);
            deleteQuietly(transfer.tempFile);
        }
        pendingTransfers.clear();
        if (pendingLegacySave != null) {
            deleteQuietly(pendingLegacySave.tempFile);
            pendingLegacySave = null;
        }
        ioExecutor.shutdown();
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    private void configureSystemBarsAndInsets() {
        Window window = getWindow();
        if (window == null) {
            return;
        }

        int appBgColor = Color.parseColor("#f4f4f9");
        WindowCompat.setDecorFitsSystemWindows(window, false);
        window.getDecorView().setBackgroundColor(appBgColor);

        if (Build.VERSION.SDK_INT < 35) {
            window.setStatusBarColor(appBgColor);
            window.setNavigationBarColor(appBgColor);
        }

        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(window, window.getDecorView());
        if (controller != null) {
            controller.setAppearanceLightStatusBars(true);
            controller.setAppearanceLightNavigationBars(true);
        }

        View contentView = findViewById(android.R.id.content);
        if (contentView != null) {
            contentView.setBackgroundColor(appBgColor);
            ViewCompat.setOnApplyWindowInsetsListener(contentView, (view, windowInsets) -> {
                Insets bars = windowInsets.getInsets(
                        WindowInsetsCompat.Type.systemBars()
                                | WindowInsetsCompat.Type.displayCutout()
                                | WindowInsetsCompat.Type.ime()
                );
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return WindowInsetsCompat.CONSUMED;
            });
            ViewCompat.requestApplyInsets(contentView);
        }
    }

    private void configureBackNavigation() {
        backPressedCallback = new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                WebView webView = getBridgeWebView();
                if (webView == null) {
                    performDefaultBack();
                    return;
                }
                webView.evaluateJavascript(
                        "(function(){"
                                + "if(document.body && document.body.classList.contains('report-mode') && typeof closeRiggingReport === 'function'){"
                                + "closeRiggingReport(); return 'closed';"
                                + "}"
                                + "return 'exit';"
                                + "})();",
                        value -> {
                            if (!"\"closed\"".equals(value)) {
                                performDefaultBack();
                            }
                        }
                );
            }
        };
        getOnBackPressedDispatcher().addCallback(this, backPressedCallback);
    }

    private void performDefaultBack() {
        if (backPressedCallback != null) {
            backPressedCallback.setEnabled(false);
        }
        getOnBackPressedDispatcher().onBackPressed();
        if (backPressedCallback != null && !isFinishing()) {
            backPressedCallback.setEnabled(true);
        }
    }

    private WebView getBridgeWebView() {
        if (this.bridge == null) {
            return null;
        }
        return this.bridge.getWebView();
    }

    private void attachNativeBridgeIfReady() {
        if (nativeBridgeAttached) {
            return;
        }
        WebView webView = getBridgeWebView();
        if (webView == null) {
            return;
        }
        nativeBridgeAttached = true;

        WebSettings settings = webView.getSettings();
        settings.setDomStorageEnabled(true);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);

        webView.addJavascriptInterface(new NativeWebBridge(), JS_BRIDGE_NAME);

        BridgeWebViewClient customClient = new BridgeWebViewClient(this.bridge) {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                injectNativeBridgeScript(view);
            }
        };
        this.bridge.setWebViewClient(customClient);
        webView.setWebViewClient(customClient);

        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(
                    String url,
                    String userAgent,
                    String contentDisposition,
                    String mimetype,
                    long contentLength
            ) {
                if (url == null) {
                    return;
                }
                String guessedName = URLUtil.guessFileName(url, contentDisposition, mimetype);
                if (url.startsWith("data:")) {
                    saveDataUrlDirectly(url, guessedName, mimetype);
                } else if (url.startsWith("blob:")) {
                    String js = "if (typeof window.__visionEventsHandleBlobUrl === 'function') {"
                            + "window.__visionEventsHandleBlobUrl("
                            + JSONObject.quote(url) + ","
                            + JSONObject.quote(guessedName) + ","
                            + JSONObject.quote(mimetype == null ? "" : mimetype)
                            + ");"
                            + "}";
                    webView.post(() -> webView.evaluateJavascript(js, null));
                }
            }
        });

        // Inject immediately in case the initial page finished loading before our client attached
        webView.post(() -> injectNativeBridgeScript(webView));
    }

    private void injectNativeBridgeScript(WebView webView) {
        if (webView == null) {
            return;
        }
        webView.evaluateJavascript("typeof window." + JS_BRIDGE_NAME, value -> {
            if ("\"object\"".equals(value)) {
                webView.evaluateJavascript(NATIVE_BRIDGE_JS, null);
            } else if (!reloadedForJsInterface) {
                reloadedForJsInterface = true;
                webView.reload();
            }
        });
    }

    private class NativeWebBridge {
        @JavascriptInterface
        public void printPage(final String rawJobName) {
            long now = SystemClock.elapsedRealtime();
            if (now - lastPrintRequestMs < PRINT_DEBOUNCE_MS) {
                return;
            }
            lastPrintRequestMs = now;

            final String jobName = sanitizeJobName(rawJobName);
            runOnUiThread(() -> {
                WebView webView = getBridgeWebView();
                if (webView == null) {
                    showToast("Unable to start print preview.");
                    return;
                }
                PrintManager printManager = (PrintManager) getSystemService(Context.PRINT_SERVICE);
                if (printManager == null) {
                    showToast("Android Print service is unavailable.");
                    return;
                }
                webView.post(() -> {
                    try {
                        PrintDocumentAdapter adapter = webView.createPrintDocumentAdapter(jobName);
                        PrintAttributes attributes = new PrintAttributes.Builder()
                                .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
                                .setColorMode(PrintAttributes.COLOR_MODE_COLOR)
                                .build();
                        printManager.print(jobName, adapter, attributes);
                    } catch (Exception e) {
                        Log.e(TAG, "Failed to open Android PrintManager", e);
                        showToast("Print failed: " + e.getMessage());
                    }
                });
            });
        }

        @JavascriptInterface
        public String beginFileSave(final String rawFilename, final String rawMimeType) {
            String filename = sanitizeFilename(rawFilename, rawMimeType);
            String mimeType = resolveMimeType(filename, rawMimeType);
            String transferId = UUID.randomUUID().toString();
            try {
                File tempFile = File.createTempFile("vision_export_", ".tmp", getCacheDir());
                FileOutputStream fos = new FileOutputStream(tempFile);
                pendingTransfers.put(transferId, new PendingTransfer(tempFile, fos, filename, mimeType));
                return transferId;
            } catch (IOException e) {
                Log.e(TAG, "Failed to begin file save", e);
                showToast("Export failed: could not prepare file.");
                return "";
            }
        }

        @JavascriptInterface
        public boolean appendFileChunk(final String transferId, final String base64Chunk) {
            if (transferId == null || base64Chunk == null) {
                return false;
            }
            PendingTransfer transfer = pendingTransfers.get(transferId);
            if (transfer == null) {
                return false;
            }
            try {
                String cleaned = transfer.leftoverBase64 + base64Chunk.replaceAll("\\s+", "");
                int decodableLen = cleaned.length() - (cleaned.length() % 4);
                if (decodableLen > 0) {
                    String toDecode = cleaned.substring(0, decodableLen);
                    transfer.leftoverBase64 = cleaned.substring(decodableLen);
                    byte[] decoded = Base64.decode(toDecode, Base64.DEFAULT);
                    transfer.outputStream.write(decoded);
                } else {
                    transfer.leftoverBase64 = cleaned;
                }
                return true;
            } catch (Exception e) {
                Log.e(TAG, "Failed to decode chunk for " + transfer.filename, e);
                abortFileSave(transferId);
                return false;
            }
        }

        @JavascriptInterface
        public void finishFileSave(final String transferId) {
            if (transferId == null) {
                return;
            }
            final PendingTransfer transfer = pendingTransfers.remove(transferId);
            if (transfer == null) {
                return;
            }
            try {
                if (!transfer.leftoverBase64.isEmpty()) {
                    byte[] decoded = Base64.decode(transfer.leftoverBase64, Base64.DEFAULT);
                    transfer.outputStream.write(decoded);
                    transfer.leftoverBase64 = "";
                }
                transfer.outputStream.flush();
                transfer.outputStream.close();
            } catch (Exception e) {
                Log.e(TAG, "Failed to finalize temp file for " + transfer.filename, e);
                closeQuietly(transfer.outputStream);
                deleteQuietly(transfer.tempFile);
                showToast("Export failed: " + e.getMessage());
                return;
            }

            ioExecutor.execute(() -> commitTempFileToDownloads(transfer.tempFile, transfer.filename, transfer.mimeType));
        }

        @JavascriptInterface
        public void abortFileSave(final String transferId) {
            if (transferId == null) {
                return;
            }
            PendingTransfer transfer = pendingTransfers.remove(transferId);
            if (transfer != null) {
                closeQuietly(transfer.outputStream);
                deleteQuietly(transfer.tempFile);
            }
        }

        @JavascriptInterface
        public void notifyError(final String message) {
            if (message != null && !message.trim().isEmpty()) {
                showToast(message.trim());
            }
        }
    }

    private void saveDataUrlDirectly(final String dataUrl, final String rawFilename, final String rawMimeType) {
        ioExecutor.execute(() -> {
            int commaIdx = dataUrl.indexOf(',');
            if (commaIdx < 0) {
                showToast("Export failed: invalid data URL.");
                return;
            }
            String header = dataUrl.substring(5, commaIdx);
            String payload = dataUrl.substring(commaIdx + 1);
            String headerMime = header.split(";")[0];
            String effectiveMime = (rawMimeType != null && !rawMimeType.isEmpty()) ? rawMimeType : headerMime;
            String filename = sanitizeFilename(rawFilename, effectiveMime);
            String resolvedMime = resolveMimeType(filename, effectiveMime);

            File tempFile = null;
            try {
                byte[] bytes;
                if (header.toLowerCase(Locale.US).contains(";base64")) {
                    bytes = Base64.decode(payload, Base64.DEFAULT);
                } else {
                    bytes = Uri.decode(payload).getBytes("UTF-8");
                }
                tempFile = File.createTempFile("vision_direct_", ".tmp", getCacheDir());
                try (FileOutputStream fos = new FileOutputStream(tempFile)) {
                    fos.write(bytes);
                }
                commitTempFileToDownloads(tempFile, filename, resolvedMime);
            } catch (Exception e) {
                Log.e(TAG, "Failed to save data URL", e);
                deleteQuietly(tempFile);
                showToast("Export failed: " + e.getMessage());
            }
        });
    }

    private void commitTempFileToDownloads(File tempFile, String filename, String mimeType) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveViaMediaStoreDownloads(tempFile, filename, mimeType);
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED) {
                saveToLegacyDownloadsDir(tempFile, filename, mimeType);
            } else {
                if (pendingLegacySave != null) {
                    deleteQuietly(pendingLegacySave.tempFile);
                }
                pendingLegacySave = new PendingLegacySave(tempFile, filename, mimeType);
                runOnUiThread(() -> ActivityCompat.requestPermissions(
                        MainActivity.this,
                        new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE},
                        REQUEST_WRITE_EXTERNAL_STORAGE
                ));
            }
        }
    }

    @RequiresApi(api = Build.VERSION_CODES.Q)
    private void saveViaMediaStoreDownloads(File tempFile, String filename, String mimeType) {
        ContentResolver resolver = getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, filename);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mimeType);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);

        Uri itemUri = null;
        try {
            itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (itemUri == null) {
                throw new IOException("MediaStore failed to create Downloads entry.");
            }
            try (InputStream in = new FileInputStream(tempFile);
                 OutputStream out = resolver.openOutputStream(itemUri)) {
                if (out == null) {
                    throw new IOException("Could not open Downloads output stream.");
                }
                copyStream(in, out);
            }
            ContentValues completeValues = new ContentValues();
            completeValues.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(itemUri, completeValues, null, null);

            showToast("Saved to Downloads: " + filename);
        } catch (Exception e) {
            Log.e(TAG, "Failed to save to MediaStore Downloads", e);
            if (itemUri != null) {
                try {
                    resolver.delete(itemUri, null, null);
                } catch (Exception ignored) {
                    // Ignore cleanup failure
                }
            }
            showToast("Failed to save file: " + e.getMessage());
        } finally {
            deleteQuietly(tempFile);
        }
    }

    @SuppressWarnings("deprecation")
    private void saveToLegacyDownloadsDir(File tempFile, String filename, String mimeType) {
        try {
            File downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (!downloadsDir.exists() && !downloadsDir.mkdirs()) {
                throw new IOException("Unable to access Downloads directory.");
            }
            File targetFile = resolveUniqueFile(downloadsDir, filename);
            try (InputStream in = new FileInputStream(tempFile);
                 OutputStream out = new FileOutputStream(targetFile)) {
                copyStream(in, out);
            }
            MediaScannerConnection.scanFile(
                    this,
                    new String[]{targetFile.getAbsolutePath()},
                    new String[]{mimeType},
                    null
            );
            showToast("Saved to Downloads: " + targetFile.getName());
        } catch (Exception e) {
            Log.e(TAG, "Failed to save to legacy Downloads directory", e);
            showToast("Failed to save file: " + e.getMessage());
        } finally {
            deleteQuietly(tempFile);
        }
    }

    @Override
    public void onRequestPermissionsResult(
            int requestCode,
            @NonNull String[] permissions,
            @NonNull int[] grantResults
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_WRITE_EXTERNAL_STORAGE && pendingLegacySave != null) {
            final PendingLegacySave pending = pendingLegacySave;
            pendingLegacySave = null;
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                ioExecutor.execute(() ->
                        saveToLegacyDownloadsDir(pending.tempFile, pending.filename, pending.mimeType)
                );
            } else {
                deleteQuietly(pending.tempFile);
                showToast("Storage permission is required to save files to Downloads.");
            }
        }
    }

    private static File resolveUniqueFile(File directory, String filename) {
        File candidate = new File(directory, filename);
        if (!candidate.exists()) {
            return candidate;
        }
        int dot = filename.lastIndexOf('.');
        String base = (dot > 0) ? filename.substring(0, dot) : filename;
        String ext = (dot > 0) ? filename.substring(dot) : "";
        int counter = 1;
        while (candidate.exists()) {
            candidate = new File(directory, base + " (" + counter + ")" + ext);
            counter++;
        }
        return candidate;
    }

    private static String sanitizeJobName(String rawJobName) {
        String name = (rawJobName == null) ? "" : rawJobName.trim();
        if (name.isEmpty()) {
            name = "Vision_Events_Toolset_Report";
        }
        name = name.replaceAll("[\\\\/:*?\"<>|\\r\\n]+", "_");
        if (name.length() > 80) {
            name = name.substring(0, 80);
        }
        return name;
    }

    private static String sanitizeFilename(String rawFilename, String rawMimeType) {
        String name = (rawFilename == null) ? "" : rawFilename.trim();
        if (!name.isEmpty()) {
            name = new File(name).getName();
            name = name.replaceAll("[\\\\/:*?\"<>|\\r\\n]+", "_");
        }
        if (name.isEmpty() || ".".equals(name) || "..".equals(name)) {
            String ext = ".bin";
            if (rawMimeType != null) {
                String lowerMime = rawMimeType.toLowerCase(Locale.US);
                if (lowerMime.contains("png")) {
                    ext = ".png";
                } else if (lowerMime.contains("jpeg") || lowerMime.contains("jpg")) {
                    ext = ".jpg";
                } else if (lowerMime.contains("pdf")) {
                    ext = ".pdf";
                } else if (lowerMime.contains("text")) {
                    ext = ".txt";
                }
            }
            name = "Vision_Events_Export_" + System.currentTimeMillis() + ext;
        }
        return name;
    }

    private static String resolveMimeType(String filename, String rawMimeType) {
        String lowerName = filename.toLowerCase(Locale.US);
        // Use application/octet-stream for .obj so Android MediaStore keeps the exact .obj extension
        // instead of automatically appending .txt when paired with text/plain.
        if (lowerName.endsWith(".obj")) {
            return "application/octet-stream";
        }
        if (lowerName.endsWith(".png")) {
            return "image/png";
        }
        if (lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (lowerName.endsWith(".pdf")) {
            return "application/pdf";
        }
        if (lowerName.endsWith(".svg")) {
            return "image/svg+xml";
        }
        if (rawMimeType != null && !rawMimeType.trim().isEmpty()) {
            return rawMimeType.trim();
        }
        return "application/octet-stream";
    }

    private static void copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[16384];
        int bytesRead;
        while ((bytesRead = in.read(buffer)) != -1) {
            out.write(buffer, 0, bytesRead);
        }
        out.flush();
    }

    private static void closeQuietly(OutputStream out) {
        if (out != null) {
            try {
                out.close();
            } catch (IOException ignored) {
                // Ignore close failure
            }
        }
    }

    private static void deleteQuietly(File file) {
        if (file != null && file.exists()) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }

    private void showToast(final String message) {
        runOnUiThread(() -> Toast.makeText(MainActivity.this, message, Toast.LENGTH_LONG).show());
    }

    private static final String NATIVE_BRIDGE_JS =
            "(function() {"
                    + "var nativeBridge = window." + JS_BRIDGE_NAME + ";"
                    + "if (!nativeBridge) { return; }"
                    + "if (window.__visionEventsNativeBridgeInstalled) { return; }"
                    + "window.__visionEventsNativeBridgeInstalled = true;"

                    // 1. Hook window.print() to Android PrintManager (Save as PDF)
                    + "window.print = function() {"
                    + "  try {"
                    + "    var projEl = document.getElementById('rigProject');"
                    + "    var proj = (projEl && projEl.value) ? projEl.value.trim() : '';"
                    + "    var jobName = proj ? ('Vision_Events_Rigging_Report_' + proj) : 'Vision_Events_Rigging_Report';"
                    + "    nativeBridge.printPage(jobName);"
                    + "  } catch (err) {"
                    + "    nativeBridge.notifyError('Print failed: ' + (err && err.message ? err.message : err));"
                    + "  }"
                    + "};"

                    // 2. Track Blobs created via URL.createObjectURL so synchronous revokeObjectURL never breaks export
                    + "var blobStore = new Map();"
                    + "if (window.URL && typeof URL.createObjectURL === 'function') {"
                    + "  var origCreateObjectURL = URL.createObjectURL.bind(URL);"
                    + "  var origRevokeObjectURL = typeof URL.revokeObjectURL === 'function' ? URL.revokeObjectURL.bind(URL) : function(){};"
                    + "  URL.createObjectURL = function(obj) {"
                    + "    var url = origCreateObjectURL(obj);"
                    + "    try {"
                    + "      if (obj instanceof Blob) { blobStore.set(url, obj); }"
                    + "    } catch (e) {}"
                    + "    return url;"
                    + "  };"
                    + "  URL.revokeObjectURL = function(url) {"
                    + "    setTimeout(function() {"
                    + "      blobStore.delete(url);"
                    + "      try { origRevokeObjectURL(url); } catch (e) {}"
                    + "    }, 15000);"
                    + "  };"
                    + "}"

                    // Helper: Uint8Array to base64 for non-base64 data URLs
                    + "function uint8ToBase64(bytes) {"
                    + "  var binary = '';"
                    + "  var step = 0x8000;"
                    + "  for (var i = 0; i < bytes.length; i += step) {"
                    + "    var sub = bytes.subarray(i, i + step);"
                    + "    binary += String.fromCharCode.apply(null, sub);"
                    + "  }"
                    + "  return btoa(binary);"
                    + "}"

                    // Helper: parse data: URL into { mime, base64 }
                    + "function parseDataUrl(dataUrl) {"
                    + "  var commaIdx = dataUrl.indexOf(',');"
                    + "  if (commaIdx === -1) { return null; }"
                    + "  var header = dataUrl.substring(5, commaIdx);"
                    + "  var body = dataUrl.substring(commaIdx + 1);"
                    + "  var parts = header.split(';');"
                    + "  var mime = parts[0] || 'application/octet-stream';"
                    + "  var isBase64 = parts.some(function(p) { return p.trim().toLowerCase() === 'base64'; });"
                    + "  if (isBase64) {"
                    + "    return { mime: mime, base64: body.replace(/\\s+/g, '') };"
                    + "  }"
                    + "  var decoded = decodeURIComponent(body);"
                    + "  var bytes = new TextEncoder().encode(decoded);"
                    + "  return { mime: mime, base64: uint8ToBase64(bytes) };"
                    + "}"

                    // Helper: chunked transfer of base64 payload to native Android Downloads writer
                    + "function sendBase64ToAndroid(base64, filename, mimeType) {"
                    + "  var transferId = nativeBridge.beginFileSave(filename || '', mimeType || 'application/octet-stream');"
                    + "  if (!transferId) { return; }"
                    + "  var chunkSize = 262144;" // 256 KB (exact multiple of 4)
                    + "  for (var offset = 0; offset < base64.length; offset += chunkSize) {"
                    + "    var ok = nativeBridge.appendFileChunk(transferId, base64.substring(offset, offset + chunkSize));"
                    + "    if (!ok) {"
                    + "      nativeBridge.notifyError('Export interrupted while writing ' + (filename || 'file'));"
                    + "      return;"
                    + "    }"
                    + "  }"
                    + "  nativeBridge.finishFileSave(transferId);"
                    + "}"

                    // Helper: read Blob via FileReader and stream to Android Downloads
                    + "function saveBlobToAndroid(blob, filename, fallbackMime) {"
                    + "  var reader = new FileReader();"
                    + "  reader.onloadend = function() {"
                    + "    if (typeof reader.result === 'string') {"
                    + "      var parsed = parseDataUrl(reader.result);"
                    + "      if (parsed) {"
                    + "        var mime = (blob && blob.type) || parsed.mime || fallbackMime || 'application/octet-stream';"
                    + "        sendBase64ToAndroid(parsed.base64, filename, mime);"
                    + "        return;"
                    + "      }"
                    + "    }"
                    + "    nativeBridge.notifyError('Failed to read export data.');"
                    + "  };"
                    + "  reader.onerror = function() {"
                    + "    nativeBridge.notifyError('Failed to read export file.');"
                    + "  };"
                    + "  reader.readAsDataURL(blob);"
                    + "}"

                    // Expose blob handler for native DownloadListener fallback
                    + "window.__visionEventsHandleBlobUrl = function(blobUrl, filename, fallbackMime) {"
                    + "  var cachedBlob = blobStore.get(blobUrl);"
                    + "  if (cachedBlob) {"
                    + "    saveBlobToAndroid(cachedBlob, filename, fallbackMime);"
                    + "    return;"
                    + "  }"
                    + "  fetch(blobUrl).then(function(r) { return r.blob(); }).then(function(blob) {"
                    + "    saveBlobToAndroid(blob, filename, fallbackMime);"
                    + "  }).catch(function() {"
                    + "    nativeBridge.notifyError('Failed to export blob file.');"
                    + "  });"
                    + "};"

                    // Core interceptor for blob: and data: anchor downloads
                    + "function handleAnchorDownload(anchor) {"
                    + "  if (!anchor) { return false; }"
                    + "  var href = anchor.getAttribute('href') || anchor.href || '';"
                    + "  if (!href) { return false; }"
                    + "  var filename = anchor.getAttribute('download') || anchor.download || '';"
                    + "  if (href.indexOf('data:') === 0) {"
                    + "    var parsed = parseDataUrl(href);"
                    + "    if (parsed) {"
                    + "      sendBase64ToAndroid(parsed.base64, filename, parsed.mime);"
                    + "      return true;"
                    + "    }"
                    + "  } else if (href.indexOf('blob:') === 0) {"
                    + "    window.__visionEventsHandleBlobUrl(href, filename, 'application/octet-stream');"
                    + "    return true;"
                    + "  }"
                    + "  return false;"
                    + "}"

                    // 3. Intercept programmatic anchor.click() calls (used by downloadOBJ & downloadTestPattern)
                    + "var origAnchorClick = HTMLAnchorElement.prototype.click;"
                    + "HTMLAnchorElement.prototype.click = function() {"
                    + "  if (handleAnchorDownload(this)) { return; }"
                    + "  return origAnchorClick.apply(this, arguments);"
                    + "};"

                    // 4. Intercept direct user taps on blob:/data: download links
                    + "document.addEventListener('click', function(event) {"
                    + "  var target = event.target;"
                    + "  while (target && target !== document && target.tagName !== 'A') {"
                    + "    target = target.parentElement;"
                    + "  }"
                    + "  if (target && target.tagName === 'A' && handleAnchorDownload(target)) {"
                    + "    event.preventDefault();"
                    + "    event.stopPropagation();"
                    + "  }"
                    + "}, true);"
                    + "})();";
}
