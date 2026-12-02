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
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.content.SharedPreferences;
import java.net.HttpURLConnection;
import java.net.URL;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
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
    private static final String AI_KEY_ALIAS = "StudioCutGeminiApiKey";
    private static final String AI_PREFS = "studio_cut_secure_settings";
    private ValueCallback<Uri[]> pendingFiles;
    private WebView editor;
    private final ArrayList<Uri> pickedUris = new ArrayList<>();
    private final Handler handler = new Handler();
    private Transformer transformer;
    private volatile boolean transcriptionBusy = false;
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


    // Chave da IA criptografada com AES-GCM usando chave não exportável do Android Keystore.
    private SecretKey getAiSecretKey() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(AI_KEY_ALIAS)) return (SecretKey) store.getKey(AI_KEY_ALIAS, null);
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(AI_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build());
        return generator.generateKey();
    }

    private void storeAiKey(String value) throws Exception {
        if (value == null || value.trim().isEmpty()) throw new Exception("A chave Gemini está vazia.");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getAiSecretKey());
        byte[] encrypted = cipher.doFinal(value.trim().getBytes(StandardCharsets.UTF_8));
        String packed = Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP) + "." +
                Base64.encodeToString(encrypted, Base64.NO_WRAP);
        getSharedPreferences(AI_PREFS, MODE_PRIVATE).edit().putString("gemini_key", packed).apply();
    }

    private String readAiKey() throws Exception {
        String packed = getSharedPreferences(AI_PREFS, MODE_PRIVATE).getString("gemini_key", "");
        if (packed.isEmpty()) return "";
        String[] parts = packed.split("\\.", 2);
        if (parts.length != 2) throw new Exception("A chave Gemini salva está inválida. Salve novamente.");
        byte[] iv = Base64.decode(parts[0], Base64.NO_WRAP);
        byte[] data = Base64.decode(parts[1], Base64.NO_WRAP);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, getAiSecretKey(), new GCMParameterSpec(128, iv));
        return new String(cipher.doFinal(data), StandardCharsets.UTF_8);
    }

    private void runGemini(String prompt) {
        String apiKey;
        try { apiKey = readAiKey(); }
        catch (Exception ex) { notifyAiError("Não foi possível ler a chave protegida: " + ex.getMessage()); return; }
        if (apiKey.isEmpty()) { notifyAiError("Configure sua chave Gemini na aba IA."); return; }
        new Thread(() -> {
            HttpURLConnection connection = null;
            try {
                URL endpoint = new URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash:generateContent");
                connection = (HttpURLConnection) endpoint.openConnection();
                connection.setRequestMethod("POST");
                connection.setConnectTimeout(20000);
                connection.setReadTimeout(90000);
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                connection.setRequestProperty("x-goog-api-key", apiKey);
                org.json.JSONArray parts = new org.json.JSONArray().put(new org.json.JSONObject().put("text", prompt));
                org.json.JSONArray contents = new org.json.JSONArray().put(new org.json.JSONObject()
                        .put("role", "user").put("parts", parts));
                org.json.JSONObject body = new org.json.JSONObject().put("contents", contents)
                        .put("generationConfig", new org.json.JSONObject().put("maxOutputTokens", 1400));
                byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
                try (OutputStream out = connection.getOutputStream()) { out.write(payload); }
                int status = connection.getResponseCode();
                InputStream stream = status >= 200 && status < 300 ? connection.getInputStream() : connection.getErrorStream();
                StringBuilder response = new StringBuilder();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    String line; while ((line = reader.readLine()) != null) response.append(line);
                }
                org.json.JSONObject json = new org.json.JSONObject(response.toString());
                if (status < 200 || status >= 300) {
                    String message = json.optJSONObject("error") == null ? "Erro HTTP " + status :
                            json.optJSONObject("error").optString("message", "Erro HTTP " + status);
                    notifyAiError(message); return;
                }
                org.json.JSONArray candidates = json.optJSONArray("candidates");
                if (candidates == null || candidates.length() == 0) { notifyAiError("A IA não retornou conteúdo. Tente novamente."); return; }
                org.json.JSONObject content = candidates.getJSONObject(0).optJSONObject("content");
                org.json.JSONArray responseParts = content == null ? null : content.optJSONArray("parts");
                StringBuilder answer = new StringBuilder();
                if (responseParts != null) for (int i = 0; i < responseParts.length(); i++) {
                    String part = responseParts.getJSONObject(i).optString("text", "");
                    if (!part.isEmpty()) { if (answer.length() > 0) answer.append("\\n"); answer.append(part); }
                }
                if (answer.length() == 0) notifyAiError("A IA não produziu uma resposta em texto.");
                else js("window.onNativeAiResult && window.onNativeAiResult(" + org.json.JSONObject.quote(answer.toString()) + ")");
            } catch (Exception ex) {
                notifyAiError(ex.getMessage() == null ? "Falha de conexão com o Gemini." : ex.getMessage());
            } finally { if (connection != null) connection.disconnect(); }
        }, "StudioCut-Gemini").start();
    }

    private void notifyAiError(String message) {
        js("window.onNativeAiError && window.onNativeAiError(" + org.json.JSONObject.quote(message) + ")");
    }

    private void transcribeVideo(int index) {
        if (transcriptionBusy) { notifyAiError("Já existe uma transcrição em andamento."); return; }
        if (index < 0 || index >= pickedUris.size()) { notifyAiError("Não encontrei o vídeo original. Importe-o novamente."); return; }
        transcriptionBusy = true; final Uri source = pickedUris.get(index);
        new Thread(() -> { HttpURLConnection connection = null; try {
            String apiKey = readAiKey(); if (apiKey.isEmpty()) throw new Exception("Configure sua chave Gemini na aba IA.");
            long size; try (android.content.res.AssetFileDescriptor afd = getContentResolver().openAssetFileDescriptor(source, "r")) { size = afd == null ? -1 : afd.getLength(); }
            if (size > 50L*1024L*1024L) throw new Exception("O vídeo precisa ter até 50 MB para a transcrição automática.");
            byte[] video; try (InputStream in=getContentResolver().openInputStream(source); ByteArrayOutputStream b=new ByteArrayOutputStream()) { if(in==null) throw new Exception("Não foi possível ler o vídeo."); byte[] buf=new byte[65536]; int n; while((n=in.read(buf))!=-1)b.write(buf,0,n); video=b.toByteArray(); }
            if(video.length==0)throw new Exception("O vídeo selecionado está vazio ou não pode ser lido."); if(video.length>50L*1024L*1024L)throw new Exception("O vídeo precisa ter até 50 MB para a transcrição automática.");
            connection=(HttpURLConnection)new URL("https://generativelanguage.googleapis.com/upload/v1beta/files").openConnection(); connection.setRequestMethod("POST"); connection.setDoOutput(true); connection.setConnectTimeout(30000); connection.setReadTimeout(60000);
            connection.setRequestProperty("x-goog-api-key",apiKey); connection.setRequestProperty("X-Goog-Upload-Protocol","resumable"); connection.setRequestProperty("X-Goog-Upload-Command","start"); connection.setRequestProperty("X-Goog-Upload-Header-Content-Length",String.valueOf(video.length)); String sourceMime=getContentResolver().getType(source); if(sourceMime==null||!sourceMime.startsWith("video/"))sourceMime="video/mp4"; connection.setRequestProperty("X-Goog-Upload-Header-Content-Type",sourceMime); connection.setRequestProperty("Content-Type","application/json");
            byte[] meta=new org.json.JSONObject().put("file",new org.json.JSONObject().put("display_name","StudioCut-"+System.currentTimeMillis())).toString().getBytes(StandardCharsets.UTF_8); try(OutputStream out=connection.getOutputStream()){out.write(meta);}
            int status=connection.getResponseCode(); if(status<200||status>=300)throw new Exception("Falha ao iniciar envio do vídeo (HTTP "+status+")."); String upload=connection.getHeaderField("X-Goog-Upload-URL"); connection.disconnect(); connection=null; if(upload==null||upload.isEmpty())throw new Exception("O serviço não forneceu o endereço de envio.");
            connection=(HttpURLConnection)new URL(upload).openConnection(); connection.setRequestMethod("POST"); connection.setDoOutput(true); connection.setConnectTimeout(30000); connection.setReadTimeout(180000); connection.setRequestProperty("Content-Length",String.valueOf(video.length)); connection.setRequestProperty("X-Goog-Upload-Offset","0"); connection.setRequestProperty("X-Goog-Upload-Command","upload, finalize"); try(OutputStream out=connection.getOutputStream()){out.write(video);}
            status=connection.getResponseCode(); InputStream fs=status>=200&&status<300?connection.getInputStream():connection.getErrorStream(); String ft=readStream(fs); if(status<200||status>=300)throw new Exception("Falha ao enviar vídeo (HTTP "+status+"): "+ft); org.json.JSONObject fj=new org.json.JSONObject(ft); if(fj.has("file"))fj=fj.getJSONObject("file"); String uri=fj.optString("uri",""),mime=fj.optString("mimeType",sourceMime),fileName=fj.optString("name",""); if(uri.isEmpty()||fileName.isEmpty())throw new Exception("O serviço não confirmou o arquivo enviado."); connection.disconnect(); connection=null; boolean active=false; for(int attempt=0;attempt<24;attempt++){connection=(HttpURLConnection)new URL("https://generativelanguage.googleapis.com/v1beta/"+fileName).openConnection();connection.setRequestMethod("GET");connection.setConnectTimeout(20000);connection.setReadTimeout(20000);connection.setRequestProperty("x-goog-api-key",apiKey);int fsStatus=connection.getResponseCode();String stateText=readStream(fsStatus>=200&&fsStatus<300?connection.getInputStream():connection.getErrorStream());connection.disconnect();connection=null;if(fsStatus==429||fsStatus==500||fsStatus==502||fsStatus==503||fsStatus==504){Thread.sleep(2000L*(attempt+1));continue;}if(fsStatus<200||fsStatus>=300)throw new Exception("Falha ao verificar processamento do vídeo (HTTP "+fsStatus+"): "+stateText);org.json.JSONObject stateJson=new org.json.JSONObject(stateText);String state=stateJson.optString("state","");if("ACTIVE".equals(state)){active=true;break;}if("FAILED".equals(state))throw new Exception("O Gemini não conseguiu processar o vídeo.");Thread.sleep(2500);}if(!active)throw new Exception("O processamento do vídeo demorou demais. Tente um vídeo menor.");
            String prompt="Transcreva todas as falas audíveis deste vídeo. Detecte automaticamente o idioma falado. Não use microfone nem invente falas. Responda somente JSON válido: {\"language\":\"idioma\",\"segments\":[{\"start\":0.0,\"end\":2.5,\"text\":\"fala exata\"}]}. Tempos em segundos sincronizados com o vídeo. Divida em trechos curtos. Se não houver fala, segments vazio.";
            org.json.JSONArray parts=new org.json.JSONArray().put(new org.json.JSONObject().put("text",prompt)).put(new org.json.JSONObject().put("file_data",new org.json.JSONObject().put("mime_type",mime).put("file_uri",uri)));
            org.json.JSONObject body=new org.json.JSONObject().put("contents",new org.json.JSONArray().put(new org.json.JSONObject().put("role","user").put("parts",parts))).put("generationConfig",new org.json.JSONObject().put("responseMimeType","application/json").put("maxOutputTokens",8192));
            String rt=null; String lastError=""; String[] models={"gemini-3.8-flash","gemini-3.5-flash-lite"};
            for(String model:models){ boolean done=false; for(int attempt=0;attempt<4&&!done;attempt++){
                connection=(HttpURLConnection)new URL("https://generativelanguage.googleapis.com/v1beta/models/"+model+":generateContent").openConnection();
                connection.setRequestMethod("POST"); connection.setDoOutput(true); connection.setConnectTimeout(30000); connection.setReadTimeout(240000); connection.setRequestProperty("Content-Type","application/json; charset=utf-8"); connection.setRequestProperty("x-goog-api-key",apiKey);
                try(OutputStream out=connection.getOutputStream()){out.write(body.toString().getBytes(StandardCharsets.UTF_8));}
                status=connection.getResponseCode(); rt=readStream(status>=200&&status<300?connection.getInputStream():connection.getErrorStream()); connection.disconnect(); connection=null;
                if(status>=200&&status<300){done=true;break;}
                lastError="HTTP "+status+": "+rt;
                if(status==429||status==503){Thread.sleep(2500L*(attempt+1));continue;}
                if(status==404||status==400)break;
                throw new Exception("Gemini não conseguiu transcrever ("+lastError+").");
            } if(done)break; }
            if(rt==null||!(status>=200&&status<300))throw new Exception("O serviço de transcrição está temporariamente indisponível. "+lastError+" Tente novamente em alguns minutos.");
            org.json.JSONObject response=new org.json.JSONObject(rt); org.json.JSONArray candidates=response.optJSONArray("candidates"); if(candidates==null||candidates.length()==0)throw new Exception("A IA não retornou transcrição."); org.json.JSONArray answerParts=candidates.getJSONObject(0).getJSONObject("content").getJSONArray("parts");StringBuilder answerBuilder=new StringBuilder();for(int pi=0;pi<answerParts.length();pi++)answerBuilder.append(answerParts.getJSONObject(pi).optString("text",""));String answer=answerBuilder.toString().trim();
            if(answer.startsWith("```")){int first=answer.indexOf("\n"); if(first>=0)answer=answer.substring(first+1); int last=answer.lastIndexOf("```"); if(last>=0)answer=answer.substring(0,last).trim();} org.json.JSONObject parsed=new org.json.JSONObject(answer); js("window.onNativeTranscriptResult && window.onNativeTranscriptResult("+org.json.JSONObject.quote(parsed.toString())+")");
        } catch(Exception ex){notifyAiError(ex.getMessage()==null?"Falha ao transcrever o áudio do vídeo.":ex.getMessage());} finally{if(connection!=null)connection.disconnect();transcriptionBusy=false;} }, "StudioCut-Transcription").start();
    }
    private String readStream(InputStream stream) throws Exception { if(stream==null)return ""; StringBuilder b=new StringBuilder(); try(BufferedReader r=new BufferedReader(new InputStreamReader(stream,StandardCharsets.UTF_8))){String line;while((line=r.readLine())!=null)b.append(line);}return b.toString(); }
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

    private String saveToGallery(File source) throws Exception { return saveToGallery(source, "video/mp4", ".mp4"); }

    private String saveToGallery(File source, String mimeType, String extension) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Video.Media.DISPLAY_NAME, "Studio-Cut-" + System.currentTimeMillis() + extension);
            values.put(MediaStore.Video.Media.MIME_TYPE, mimeType);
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
        File target = new File(folder, "Studio-Cut-" + System.currentTimeMillis() + extension);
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
        @JavascriptInterface public String getAiKey() {
            try { return readAiKey(); } catch (Exception ignored) { return ""; }
        }
        @JavascriptInterface public void saveAiKey(String key) {
            try { storeAiKey(key); }
            catch (Exception ex) { notifyAiError(ex.getMessage() == null ? "Não foi possível proteger a chave." : ex.getMessage()); }
        }
        @JavascriptInterface public void askAi(String prompt) { runGemini(prompt == null ? "" : prompt); }
        @JavascriptInterface public void transcribeVideo(int index) { MainActivity.this.transcribeVideo(index); }
        @JavascriptInterface public void saveExportBase64(String data, String mimeType, String extension) {
            new Thread(() -> {
                File temp = null;
                try {
                    if (data == null || data.isEmpty()) throw new Exception("O arquivo exportado está vazio.");
                    byte[] bytes = Base64.decode(data, Base64.DEFAULT);
                    if (bytes.length < 1024) throw new Exception("O vídeo exportado parece incompleto.");
                    String ext = ".webm".equalsIgnoreCase(extension) ? ".webm" : ".mp4";
                    String mime = "video/webm".equalsIgnoreCase(mimeType) ? "video/webm" : "video/mp4";
                    File dir = new File(getCacheDir(), "studio-cut-export"); if (!dir.exists() && !dir.mkdirs()) throw new Exception("Não foi possível preparar o arquivo.");
                    temp = new File(dir, "export-" + System.currentTimeMillis() + ext);
                    try (FileOutputStream out = new FileOutputStream(temp)) { out.write(bytes); }
                    String location = saveToGallery(temp, mime, ext);
                    js("window.onNativeBlobSaved && window.onNativeBlobSaved(" + org.json.JSONObject.quote(location) + ")");
                    runOnUiThread(() -> Toast.makeText(MainActivity.this, "Vídeo salvo em Movies/Studio Cut", Toast.LENGTH_LONG).show());
                } catch (Exception ex) {
                    if (temp != null && temp.exists()) temp.delete();
                    js("window.onNativeBlobSaveError && window.onNativeBlobSaveError(" + org.json.JSONObject.quote(ex.getMessage() == null ? "Não foi possível salvar o vídeo." : ex.getMessage()) + ")");
                }
            }, "StudioCut-Save").start();
        }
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