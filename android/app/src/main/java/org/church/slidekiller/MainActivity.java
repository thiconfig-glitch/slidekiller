package org.church.slidekiller;

import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.webkit.JavascriptInterface;
import android.webkit.MimeTypeMap;
import android.webkit.WebView;
import com.getcapacitor.BridgeActivity;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

public class MainActivity extends BridgeActivity {

    private final List<JSONObject> pendingSharedFiles = new ArrayList<>();
    private final ExecutorService shareExecutor = Executors.newSingleThreadExecutor();

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            WebView.setWebContentsDebuggingEnabled(true);
        } catch (Exception e) {
            e.printStackTrace();
        }

        try {
            if (getBridge() != null && getBridge().getWebView() != null) {
                getBridge().getWebView().addJavascriptInterface(new ShareBridge(), "SlideKillerShare");
            }
        } catch (Exception e) {
            e.printStackTrace();
        }

        handleIncomingIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_SEND.equals(action)
                && !Intent.ACTION_SEND_MULTIPLE.equals(action)
                && !Intent.ACTION_VIEW.equals(action)) {
            return;
        }

        final List<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_SEND.equals(action)) {
            Uri singleUri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (singleUri != null) uris.add(singleUri);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> multiUris = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (multiUris != null) uris.addAll(multiUris);
        } else if (Intent.ACTION_VIEW.equals(action)) {
            Uri dataUri = intent.getData();
            if (dataUri != null) uris.add(dataUri);
        }

        if (uris.isEmpty() && intent.getClipData() != null) {
            ClipData clipData = intent.getClipData();
            for (int i = 0; i < clipData.getItemCount(); i++) {
                Uri itemUri = clipData.getItemAt(i).getUri();
                if (itemUri != null) uris.add(itemUri);
            }
        }

        if (uris.isEmpty()) return;

        final String fallbackMime = intent.getType();

        shareExecutor.execute(() -> {
            cleanupOldSharedImports();
            List<JSONObject> staged = new ArrayList<>();
            long batchId = System.currentTimeMillis();

            for (int i = 0; i < uris.size(); i++) {
                Uri uri = uris.get(i);
                try {
                    JSONObject item = stageSharedUri(uri, fallbackMime, batchId, i);
                    if (item != null) {
                        staged.add(item);
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }

            if (!staged.isEmpty()) {
                synchronized (pendingSharedFiles) {
                    pendingSharedFiles.addAll(staged);
                }
                notifyWebViewSharedFiles();
            }
        });
    }

    private JSONObject stageSharedUri(Uri uri, String fallbackMime, long batchId, int index) throws Exception {
        ContentResolver resolver = getContentResolver();
        String mimeType = resolver.getType(uri);
        if (mimeType == null || mimeType.trim().isEmpty()) {
            mimeType = fallbackMime != null ? fallbackMime : "application/octet-stream";
        }

        String displayName = queryDisplayName(resolver, uri);
        if (displayName == null || displayName.trim().isEmpty()) {
            String lastSeg = uri.getLastPathSegment();
            displayName = (lastSeg != null && !lastSeg.trim().isEmpty()) ? lastSeg : "arquivo_compartilhado";
        }

        // Garante extensão coerente se vier sem extensão (ex: alguns compartilhamentos do WhatsApp/Drive)
        if (!displayName.contains(".") && mimeType != null && !"application/octet-stream".equals(mimeType)) {
            String ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType);
            if (ext != null && !ext.isEmpty()) {
                displayName = displayName + "." + ext;
            }
        }

        String safeFileName = new File(displayName).getName().replaceAll("[\\\\/:*?\"<>|]", "_");
        if (safeFileName.isEmpty()) safeFileName = "arquivo_compartilhado";

        File batchDir = new File(getCacheDir(), "shared_imports/" + batchId + "_" + index);
        if (!batchDir.exists() && !batchDir.mkdirs()) {
            throw new IllegalStateException("Não foi possível criar pasta de cache para importação.");
        }

        File outFile = new File(batchDir, safeFileName);
        long totalBytes = 0;

        try (InputStream in = resolver.openInputStream(uri);
             OutputStream out = new FileOutputStream(outFile)) {
            if (in == null) return null;
            byte[] buffer = new byte[65536];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
                totalBytes += read;
            }
            out.flush();
        }

        JSONObject obj = new JSONObject();
        obj.put("name", safeFileName);
        obj.put("mimeType", mimeType);
        obj.put("size", totalBytes);
        obj.put("path", outFile.getAbsolutePath());
        return obj;
    }

    private String queryDisplayName(ContentResolver resolver, Uri uri) {
        if ("file".equalsIgnoreCase(uri.getScheme()) && uri.getPath() != null) {
            return new File(uri.getPath()).getName();
        }
        try (Cursor cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    return cursor.getString(idx);
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void cleanupOldSharedImports() {
        try {
            File root = new File(getCacheDir(), "shared_imports");
            if (!root.exists() || !root.isDirectory()) return;
            File[] children = root.listFiles();
            if (children == null) return;
            long cutoff = System.currentTimeMillis() - (60 * 60 * 1000L);
            for (File child : children) {
                if (child.lastModified() < cutoff) {
                    deleteRecursively(child);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void deleteRecursively(File f) {
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursively(c);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private void notifyWebViewSharedFiles() {
        runOnUiThread(() -> {
            try {
                if (getBridge() != null && getBridge().getWebView() != null) {
                    getBridge().getWebView().evaluateJavascript(
                        "window.dispatchEvent(new CustomEvent('slidekiller:shared-files'));",
                        null
                    );
                }
            } catch (Exception e) {
                e.printStackTrace();
            }
        });
    }

    public class ShareBridge {
        @JavascriptInterface
        public String getPendingSharedFiles() {
            JSONArray arr = new JSONArray();
            synchronized (pendingSharedFiles) {
                for (JSONObject obj : pendingSharedFiles) {
                    arr.put(obj);
                }
                pendingSharedFiles.clear();
            }
            return arr.toString();
        }
    }
}
