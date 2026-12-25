package com.executor.videostudio;

import android.util.Log;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.File;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * On-device, 100% free & offline Whisper word-level timestamp plugin.
 * Requires libwhisper_jni.so built with Android NDK + whisper.cpp
 * and quantized model file (recommended: ggml-base-q5_1.bin ~57 MB).
 */
@CapacitorPlugin(name = "WhisperLocal")
public class WhisperLocalPlugin extends Plugin {
    private static final String TAG = "WhisperLocal";
    private static volatile boolean libLoaded = false;

    static {
        try {
            System.loadLibrary("whisper_jni");
            libLoaded = true;
        } catch (UnsatisfiedLinkError e) {
            Log.e(TAG, "whisper_jni native lib not found: " + e.getMessage());
            libLoaded = false;
        }
    }

    // Native entry point implemented in whisper_jni.cpp
    // Returns JSON string: { "words": [{ "word": "...", "start": 1.23, "end": 1.56 }], "text": "..." }
    private native String nativeTranscribeWav(String modelPath, String wavPath, String language, int threads);

    @PluginMethod
    public void isAvailable(PluginCall call) {
        String modelPath = resolveModelPath(call.getString("modelName", "ggml-base-q5_1.bin"));
        File mf = new File(modelPath);
        JSObject ret = new JSObject();
        ret.put("libLoaded", libLoaded);
        ret.put("modelExists", mf.exists() && mf.length() > 1_000_000L);
        ret.put("modelPath", modelPath);
        ret.put("modelSizeMb", mf.exists() ? (mf.length() / (1024.0 * 1024.0)) : 0.0);
        call.resolve(ret);
    }

    @PluginMethod
    public void transcribe(PluginCall call) {
        if (!libLoaded) {
            call.reject("Native libwhisper_jni.so not compiled in this APK yet.");
            return;
        }
        String wavPath = call.getString("wavPath");
        if (wavPath == null || wavPath.trim().isEmpty()) {
            call.reject("wavPath (16kHz mono PCM WAV) is required.");
            return;
        }
        File wf = new File(wavPath);
        if (!wf.exists() || wf.length() < 100L) {
            call.reject("Audio WAV file not found: " + wavPath);
            return;
        }
        String modelName = call.getString("modelName", "ggml-base-q5_1.bin");
        String modelPath = resolveModelPath(modelName);
        File mf = new File(modelPath);
        if (!mf.exists() || mf.length() < 1_000_000L) {
            call.reject("Whisper model missing at: " + modelPath + " (place ggml-base-q5_1.bin in app files dir).");
            return;
        }
        String language = call.getString("language", "hi");
        int threads = Math.max(1, Math.min(6, Runtime.getRuntime().availableProcessors() - 1));

        new Thread(() -> {
            try {
                String rawJson = nativeTranscribeWav(modelPath, wavPath, language, threads);
                if (rawJson == null || rawJson.trim().isEmpty()) {
                    call.reject("Whisper returned empty output.");
                    return;
                }
                JSONObject parsed = new JSONObject(rawJson);
                JSObject ret = new JSObject();
                ret.put("text", parsed.optString("text", ""));
                JSArray wordsArr = new JSArray();
                JSONArray srcWords = parsed.optJSONArray("words");
                if (srcWords != null) {
                    for (int i = 0; i < srcWords.length(); i++) {
                        JSONObject w = srcWords.optJSONObject(i);
                        if (w == null) continue;
                        JSObject jw = new JSObject();
                        jw.put("word", w.optString("word", "").trim());
                        jw.put("start", w.optDouble("start", 0.0));
                        jw.put("end", w.optDouble("end", 0.0));
                        wordsArr.put(jw);
                    }
                }
                ret.put("words", wordsArr);
                call.resolve(ret);
            } catch (Exception e) {
                Log.e(TAG, "transcribe failed: " + e.getMessage(), e);
                call.reject("Whisper transcribe failed: " + e.getMessage(), e);
            }
        }, "whisper-transcribe").start();
    }

    private String resolveModelPath(String modelName) {
        File internalDir = new File(getContext().getFilesDir(), "whisper");
        if (!internalDir.exists()) internalDir.mkdirs();
        File f1 = new File(internalDir, modelName);
        if (f1.exists()) return f1.getAbsolutePath();
        File extDir = getContext().getExternalFilesDir("whisper");
        if (extDir != null) {
            File f2 = new File(extDir, modelName);
            if (f2.exists()) return f2.getAbsolutePath();
        }
        return f1.getAbsolutePath();
    }
}
