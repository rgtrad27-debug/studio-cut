package com.studiocut.android;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.provider.MediaStore;
import android.webkit.*;
import android.widget.Toast;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import androidx.media3.common.MediaItem;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.ExportException;
import androidx.media3.transformer.ExportResult;
import androidx.media3.transformer.ProgressHolder;
import androidx.media3.transformer.Transformer;

public class MainActivity extends Activity {
    private static final int PICK_FILES = 4102;
    private ValueCallback<Uri[]> pendingFiles;
    private WebView editor;
    private final ArrayList<Uri> pickedUris = new ArrayList<>();
    private final Handler handler = new Handler();
    private Transformer transformer;
    private File exportFile;
    private Runnable progressTask;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        editor = new WebView(this);
        editor.setBackgroundColor(0xFF090B12);
        WebSettings settings = editor.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setLoadsImagesAutomatically(true);
        editor.addJavascriptInterface(new StudioBridge(), "StudioNative");
        editor.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView view,
                    ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (pendingFiles != null) pendingFiles.onReceiveValue(null);
                pendingFiles = callback;
                try {
                    Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    pick.addCategory(Intent.CATEGORY_OPENABLE);
                    pick.setType("*/*");
                    String[] accepted = params.getAcceptTypes();
                    if (accepted != null && accepted.length > 0) {
                        ArrayList<String> types = new ArrayList<>();
                        for (String type : accepted) {
                            if (type != null && !type.trim().isEmpty()) types.add(type.trim());
                        }
                        if (!types.isEmpty()) pick.putExtra(Intent.EXTRA_MIME_TYPES, types.toArray(new String[0]));
                    }
                    pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE,
                            params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE);
                    pick.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                    startActivityForResult(pick, PICK_FILES);
                } catch (Exception ex) {
                    pendingFiles = null;
                    callback.onReceiveValue(null);
                    Toast.makeText(MainActivity.this, "Não foi possível abrir os arquivos. Tente novamente.", Toast.LENGTH_LONG).show();
                    return false;
                }
                return true;
            }
        });
        editor.setDownloadListener((url, agent, disposition, mime, length) ->
            Toast.makeText(this, "Use a opção Exportar do Studio Cut para gerar o MP4.", Toast.LENGTH_LONG).show());
        setContentView(editor);
        editor.loadUrl("file:///android_asset/index.html");
    }

    private void js(String script) {
        runOnUiThread(() -> { if (editor != null) editor.evaluateJavascript(script, null); });
    }

    private void notifyError(String message) {
        js("window.onNativeExportError && window.onNativeExportError(" + org.json.JSONObject.quote(message) + ")");
    }

    private void exportNative(int index, double startSeconds, double endSeconds) {
        if (transformer != null) { notifyError("Já existe uma exportação em andamento."); return; }
        if (index < 0 || index >= pickedUris.size()) {
            notifyError("Não encontrei o arquivo original deste clipe. Importe o vídeo novamente e tente exportar.");
            return;
        }
        if (endSeconds <= startSeconds) { notifyError("O intervalo de corte do vídeo é inválido."); return; }
        Uri source = pickedUris.get(index);
        try {
            File dir = new File(getCacheDir(), "studio-cut-export");
            if (!dir.exists() && !dir.mkdirs()) throw new Exception("Não foi possível preparar a pasta de exportação.");
            exportFile = new File(dir, "studio-cut-" + System.currentTimeMillis() + ".mp4");
            MediaItem item = new MediaItem.Builder()
                .setUri(source)
                .setClippingConfiguration(new MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(Math.max(0L, Math.round(startSeconds * 1000.0)))
                    .setEndPositionMs(Math.max(1L, Math.round(endSeconds * 1000.0)))
                    .build())
                .build();
            transformer = new Transformer.Builder(this)
                .addListener(new Transformer.Listener() {
                    @Override public void onCompleted(Composition composition, ExportResult result) {
                        finishNativeExport();
                    }
                    @Override public void onError(Composition composition, ExportResult result, ExportException exception) {
                        failNativeExport(exception.getMessage() == null ? "Falha ao processar o vídeo." : exception.getMessage());
                    }
                }).build();
            transformer.start(item, exportFile.getAbsolutePath());
            js("window.onNativeExportStarted && window.onNativeExportStarted()");
            final ProgressHolder holder = new ProgressHolder();
            progressTask = new Runnable() {
                @Override public void run() {
                    if (transformer == null) return;
                    int state = transformer.getProgress(holder);
                    if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                        js("window.onNativeExportProgress && window.onNativeExportProgress(" + holder.progress + ")");
                    }
                    if (transformer != null) handler.postDelayed(this, 500);
                }
            };
            handler.post(progressTask);
        } catch (Exception ex) {
            failNativeExport(ex.getMessage() == null ? "Não foi possível iniciar a exportação." : ex.getMessage());
        }
    }

    private void finishNativeExport() {
        try {
            if (progressTask != null) handler.removeCallbacks(progressTask);
            String saved = saveToGallery(exportFile);
            transformer = null;
            js("window.onNativeExportComplete && window.onNativeExportComplete(" + org.json.JSONObject.quote(saved) + ")");
            Toast.makeText(this, "Vídeo salvo em Movies/Studio Cut", Toast.LENGTH_LONG).show();
        } catch (Exception ex) {
            failNativeExport(ex.getMessage() == null ? "O vídeo foi processado, mas não pôde ser salvo." : ex.getMessage());
        }
    }

    private String saveToGallery(File source) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Video.Media.DISPLAY_NAME, "Studio-Cut-" + System.currentTimeMillis() + ".mp4");
            values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Studio Cut");
            values.put(MediaStore.Video.Media.IS_PENDING, 1);
            Uri target = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
            if (target == null) throw new Exception("Não foi possível criar o arquivo na Galeria.");
            try (FileInputStream in = new FileInputStream(source);
                 OutputStream out = getContentResolver().openOutputStream(target)) {
                if (out == null) throw new Exception("Não foi possível gravar o MP4.");
                byte[] buffer = new byte[1024 * 1024]; int count;
                while ((count = in.read(buffer)) > 0) out.write(buffer, 0, count);
            }
            ContentValues ready = new ContentValues(); ready.put(MediaStore.Video.Media.IS_PENDING, 0);
            getContentResolver().update(target, ready, null, null);
            source.delete();
            return "Movies/Studio Cut";
        }
        File folder = new File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), "Studio Cut");
        if (!folder.exists() && !folder.mkdirs()) throw new Exception("Não foi possível criar a pasta de vídeos.");
        File target = new File(folder, source.getName());
        try (FileInputStream in = new FileInputStream(source); FileOutputStream out = new FileOutputStream(target)) {
            byte[] buffer = new byte[1024 * 1024]; int count;
            while ((count = in.read(buffer)) > 0) out.write(buffer, 0, count);
        }
        source.delete();
        return target.getAbsolutePath();
    }

    private void failNativeExport(String message) {
        if (progressTask != null) handler.removeCallbacks(progressTask);
        if (transformer != null) { try { transformer.cancel(); } catch (Exception ignored) {} }
        transformer = null;
        if (exportFile != null && exportFile.exists()) exportFile.delete();
        notifyError(message);
    }

    private class StudioBridge {
        @JavascriptInterface public int getPickedCount() { return pickedUris.size(); }
        @JavascriptInterface public void exportVideo(int index, double startSeconds, double endSeconds) {
            runOnUiThread(() -> exportNative(index, startSeconds, endSeconds));
        }
        @JavascriptInterface public void cancelExport() {
            runOnUiThread(() -> {
                if (transformer != null) {
                    try { transformer.cancel(); } catch (Exception ignored) {}
                    failNativeExport("Exportação cancelada.");
                }
            });
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == PICK_FILES && pendingFiles != null) {
            Uri[] results = null;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int count = data.getClipData().getItemCount();
                    results = new Uri[count];
                    for (int i = 0; i < count; i++) results[i] = data.getClipData().getItemAt(i).getUri();
                } else if (data.getData() != null) results = new Uri[]{data.getData()};
            }
            if (results != null) {
                for (Uri uri : results) {
                    try { getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
                    catch (Exception ignored) {}
                    pickedUris.add(uri);
                }
            }
            pendingFiles.onReceiveValue(results);
            pendingFiles = null;
        }
    }

    @Override public void onBackPressed() {
        if (transformer != null) { failNativeExport("Exportação cancelada."); return; }
        if (editor != null && editor.canGoBack()) editor.goBack(); else super.onBackPressed();
    }

    @Override protected void onDestroy() {
        if (pendingFiles != null) pendingFiles.onReceiveValue(null);
        if (transformer != null) { try { transformer.cancel(); } catch (Exception ignored) {} }
        if (editor != null) { editor.loadUrl("about:blank"); editor.destroy(); }
        super.onDestroy();
    }
}