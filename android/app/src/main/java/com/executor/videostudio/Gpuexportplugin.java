package com.executor.videostudio;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.content.ContentResolver;
import android.content.Context;
import android.content.ContentValues;
import android.media.MediaMuxer;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.opengl.Matrix;
import android.view.Surface;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.BufferedOutputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@CapacitorPlugin(name = "GpuExport")
public class GpuExportPlugin extends Plugin {
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private volatile boolean cancelled = false;
    private final java.util.concurrent.atomic.AtomicLong activeRunId = new java.util.concurrent.atomic.AtomicLong(0L);

    private static final float[] FULL_QUAD = {
        -1f, -1f, 0f, 0f,
         1f, -1f, 1f, 0f,
        -1f,  1f, 0f, 1f,
         1f,  1f, 1f, 1f
    };

    private static final String VS_OES =
        "attribute vec2 aPos;\n" +
        "attribute vec2 aTex;\n" +
        "uniform mat4 uSTMatrix;\n" +
        "uniform vec4 uRect;\n" +
        "uniform vec4 uCrop;\n" +
        "uniform float uFlipH;\n" +
        "uniform float uRotRad;\n" +
        "varying vec2 vTex;\n" +
        "varying vec2 vLocal;\n" +
        "void main() {\n" +
        "  vec2 pos = vec2(mix(uRect.x, uRect.z, (aPos.x + 1.0) * 0.5), mix(uRect.y, uRect.w, (aPos.y + 1.0) * 0.5));\n" +
        "  gl_Position = vec4(pos, 0.0, 1.0);\n" +
        "  vLocal = aTex;\n" +
        "  vec2 t = aTex - 0.5;\n" +
        "  if (uFlipH > 0.5) t.x = -t.x;\n" +
        "  if (abs(uRotRad) > 0.01) {\n" +
        "    float cs = cos(uRotRad); float sn = sin(uRotRad);\n" +
        "    t = vec2(t.x * cs - t.y * sn, t.x * sn + t.y * cs);\n" +
        "  }\n" +
        "  vec2 cTex = uCrop.xy + (t + 0.5) * uCrop.zw;\n" +
        "  vTex = (uSTMatrix * vec4(cTex, 0.0, 1.0)).xy;\n" +
        "}";

    private static final String FS_OES =
        "#extension GL_OES_EGL_image_external : require\n" +
        "precision mediump float;\n" +
        "varying vec2 vTex;\n" +
        "varying vec2 vLocal;\n" +
        "uniform samplerExternalOES uTex;\n" +
        "uniform float uBright;\n" +
        "uniform float uContrast;\n" +
        "uniform float uSat;\n" +
        "uniform float uGray;\n" +
        "uniform float uWarm;\n" +
        "uniform float uOpacity;\n" +
        "uniform vec2 uBoxPx;\n" +
        "uniform float uCornerPx;\n" +
        "uniform float uBorderPx;\n" +
        "uniform vec3 uBorderClr;\n" +
        "void main() {\n" +
        "  vec4 c = texture2D(uTex, vTex);\n" +
        "  c.rgb *= uBright;\n" +
        "  c.rgb = (c.rgb - 0.5) * uContrast + 0.5;\n" +
        "  float luma = dot(c.rgb, vec3(0.299, 0.587, 0.114));\n" +
        "  c.rgb = mix(vec3(luma), c.rgb, uSat);\n" +
        "  if (uWarm > 0.01) {\n" +
        "    vec3 sepia = vec3(dot(c.rgb, vec3(0.393, 0.769, 0.189)), dot(c.rgb, vec3(0.349, 0.686, 0.168)), dot(c.rgb, vec3(0.272, 0.534, 0.131)));\n" +
        "    c.rgb = mix(c.rgb, sepia, uWarm);\n" +
        "  }\n" +
        "  if (uGray > 0.5) c.rgb = vec3(luma);\n" +
        "  vec3 rgb = clamp(c.rgb, 0.0, 1.0);\n" +
        "  float alpha = c.a * uOpacity;\n" +
        "  if (uCornerPx > 0.5 || uBorderPx > 0.5) {\n" +
        "    vec2 halfB = uBoxPx * 0.5;\n" +
        "    vec2 p = (vLocal - 0.5) * uBoxPx;\n" +
        "    float r = min(uCornerPx, min(halfB.x, halfB.y));\n" +
        "    vec2 q = abs(p) - (halfB - vec2(r));\n" +
        "    float d = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;\n" +
        "    if (d > 1.0) discard;\n" +
        "    float edgeAA = 1.0 - smoothstep(-0.5, 1.0, d);\n" +
        "    if (uBorderPx > 0.2 && d > -uBorderPx) {\n" +
        "      float bMix = smoothstep(-uBorderPx - 1.0, -uBorderPx + 0.5, d);\n" +
        "      rgb = mix(rgb, uBorderClr, bMix);\n" +
        "    }\n" +
        "    alpha *= edgeAA;\n" +
        "  }\n" +
        "  gl_FragColor = vec4(rgb, alpha);\n" +
        "}";

    private static final String VS_2D =
        "attribute vec2 aPos;\n" +
        "attribute vec2 aTex;\n" +
        "varying vec2 vTex;\n" +
        "void main() {\n" +
        "  gl_Position = vec4(aPos, 0.0, 1.0);\n" +
        "  vTex = vec2(aTex.x, 1.0 - aTex.y);\n" +
        "}";

    private static final String FS_2D =
        "precision mediump float;\n" +
        "varying vec2 vTex;\n" +
        "uniform sampler2D uTex;\n" +
        "void main() {\n" +
        "  gl_FragColor = texture2D(uTex, vTex);\n" +
        "}";

    private static final String VS_TRANS =
        "attribute vec2 aPos;\n" +
        "attribute vec2 aTex;\n" +
        "uniform vec4 uRect;\n" +
        "varying vec2 vTex;\n" +
        "void main() {\n" +
        "  vec2 pos = vec2(mix(uRect.x, uRect.z, (aPos.x + 1.0) * 0.5), mix(uRect.y, uRect.w, (aPos.y + 1.0) * 0.5));\n" +
        "  gl_Position = vec4(pos, 0.0, 1.0);\n" +
        "  vTex = aTex;\n" +
        "}";

    private static final String FS_TRANS =
        "precision mediump float;\n" +
        "varying vec2 vTex;\n" +
        "uniform sampler2D uTex;\n" +
        "uniform float uAlpha;\n" +
        "void main() {\n" +
        "  vec4 c = texture2D(uTex, vTex);\n" +
        "  gl_FragColor = vec4(c.rgb, c.a * uAlpha);\n" +
        "}";

    private static final String VS_GL_TRANS =
        "attribute vec2 aPos;\n" +
        "attribute vec2 aTex;\n" +
        "varying vec2 vTex;\n" +
        "void main() {\n" +
        "  gl_Position = vec4(aPos, 0.0, 1.0);\n" +
        "  vTex = aTex;\n" +
        "}";

    private static final String FS_GL_TRANS =
        "precision mediump float;\n" +
        "varying vec2 vTex;\n" +
        "uniform sampler2D uTexA;\n" +
        "uniform sampler2D uTexB;\n" +
        "uniform float uProg;\n" +
        "uniform float uDir;\n" +
        "uniform int uMode;\n" +
        "vec2 safeUv(vec2 uv) {\n" +
        "  vec2 m = mod(uv, 2.0);\n" +
        "  return vec2(m.x > 1.0 ? 2.0 - m.x : m.x, m.y > 1.0 ? 2.0 - m.y : m.y);\n" +
        "}\n" +
        "vec4 getA(vec2 uv) {\n" +
        "  return texture2D(uTexA, safeUv(uv));\n" +
        "}\n" +
        "vec4 getB(vec2 uv) {\n" +
        "  return texture2D(uTexB, safeUv(uv));\n" +
        "}\n" +
        "vec2 zoomUv(vec2 uv, float sc) { return (uv - 0.5) / max(0.01, sc) + 0.5; }\n" +
        "vec2 rotZoomUv(vec2 uv, float sc, float ang) {\n" +
        "  vec2 d = uv - 0.5; float cs = cos(ang); float sn = sin(ang);\n" +
        "  return vec2(d.x * cs - d.y * sn, d.x * sn + d.y * cs) / max(0.01, sc) + 0.5;\n" +
        "}\n" +
        "void main() {\n" +
        "  float p = clamp(uProg, 0.0, 1.0);\n" +
        "  vec4 col = vec4(0.0, 0.0, 0.0, 1.0);\n" +
        "  if (uMode == 1) {\n" +
        "    col = (vTex.x + p < 1.0) ? getA(vTex + vec2(p, 0.0)) : getB(vTex - vec2(1.0 - p, 0.0));\n" +
        "  } else if (uMode == 2) {\n" +
        "    float b = sin(p * 3.14159) * 0.016;\n" +
        "    vec4 acc = vec4(0.0);\n" +
        "    for (int i = -2; i <= 2; i++) {\n" +
        "      float ox = float(i) * b;\n" +
        "      vec2 uv = vTex + vec2(ox, 0.0);\n" +
        "      acc += (uv.x + p < 1.0) ? getA(uv + vec2(p, 0.0)) : getB(uv - vec2(1.0 - p, 0.0));\n" +
        "    }\n" +
        "    col = acc * 0.2;\n" +
        "  } else if (uMode == 3) {\n" +
        "    col = (vTex.x - p > 0.0) ? getA(vTex - vec2(p, 0.0)) : getB(vTex + vec2(1.0 - p, 0.0));\n" +
        "  } else if (uMode == 4) {\n" +
        "    col = (vTex.y - p > 0.0) ? getA(vTex - vec2(0.0, p)) : getB(vTex + vec2(0.0, 1.0 - p));\n" +
        "  } else if (uMode == 5) {\n" +
        "    col = (vTex.y + p < 1.0) ? getA(vTex + vec2(0.0, p)) : getB(vTex - vec2(0.0, 1.0 - p));\n" +
        "  } else if (uMode == 6) {\n" +
        "    col = mix(getA(zoomUv(vTex, 1.0 + 0.22 * p)), getB(zoomUv(vTex, 1.16 - 0.16 * p)), p);\n" +
        "  } else if (uMode == 7) {\n" +
        "    col = mix(getA(zoomUv(vTex, 1.0 + 0.16 * p)), getB(rotZoomUv(vTex, 0.84 + 0.16 * p, (1.0 - p) * 0.22 * uDir)), p);\n" +
        "  } else if (uMode == 8) {\n" +
        "    float dist = length(vTex - 0.5) / 0.72;\n" +
        "    float m = 1.0 - smoothstep(p - 0.025, p + 0.025, dist);\n" +
        "    col = mix(getA(vTex), getB(vTex), m);\n" +
        "  } else if (uMode == 9) {\n" +
        "    float m = 1.0 - smoothstep(p * 0.5 - 0.015, p * 0.5 + 0.015, abs(vTex.x - 0.5));\n" +
        "    col = mix(getA(vTex), getB(vTex), m);\n" +
        "  } else if (uMode == 10) {\n" +
        "    float m = 1.0 - smoothstep(p - 0.02, p + 0.02, 1.0 - vTex.y);\n" +
        "    col = mix(getA(vTex), getB(vTex), m);\n" +
        "  } else if (uMode == 11) {\n" +
        "    float m = 1.0 - smoothstep(p - 0.02, p + 0.02, vTex.x);\n" +
        "    col = mix(getA(vTex), getB(vTex), m);\n" +
        "  } else if (uMode == 12) {\n" +
        "    float d = (vTex.x + (1.0 - vTex.y) * 0.14) / 1.14;\n" +
        "    float m = 1.0 - smoothstep(p - 0.015, p + 0.015, d);\n" +
        "    col = mix(getA(vTex), getB(vTex), m);\n" +
        "  } else if (uMode == 13) {\n" +
        "    float amt = sin(p * 3.14159) * 0.026;\n" +
        "    float sl = step(0.5, fract(sin(floor(vTex.y * 18.0) * 12.9898 + p * 40.0) * 43758.5453)) * 2.0 - 1.0;\n" +
        "    vec2 gUv = vTex + vec2(sl * amt, 0.0);\n" +
        "    vec4 cA = vec4(getA(gUv + vec2(amt, 0.0)).r, getA(gUv).g, getA(gUv - vec2(amt, 0.0)).b, 1.0);\n" +
        "    vec4 cB = vec4(getB(gUv - vec2(amt, 0.0)).r, getB(gUv).g, getB(gUv + vec2(amt, 0.0)).b, 1.0);\n" +
        "    col = mix(cA, cB, p);\n" +
        "  } else if (uMode == 14) {\n" +
        "    float bA = p * 0.007; float bB = (1.0 - p) * 0.009;\n" +
        "    vec4 cA = (getA(vTex) + getA(vTex + vec2(bA, 0.0)) + getA(vTex - vec2(bA, 0.0)) + getA(vTex + vec2(0.0, bA)) + getA(vTex - vec2(0.0, bA))) * 0.2;\n" +
        "    vec4 cB = (getB(vTex) + getB(vTex + vec2(bB, 0.0)) + getB(vTex - vec2(bB, 0.0)) + getB(vTex + vec2(0.0, bB)) + getB(vTex - vec2(0.0, bB))) * 0.2;\n" +
        "    col = mix(cA, cB, p);\n" +
        "  } else if (uMode == 15) {\n" +
        "    float pk = sin(p * 3.14159) * 0.58;\n" +
        "    col = mix(getA(vTex), getB(vTex), p) + vec4(pk, pk * 0.90, pk * 0.75, 0.0);\n" +
        "  } else if (uMode == 16) {\n" +
        "    vec4 cA = getA(vTex); float lm = dot(cA.rgb, vec3(0.299, 0.587, 0.114));\n" +
        "    cA.rgb = mix(cA.rgb, vec3(lm), min(1.0, p * 1.4));\n" +
        "    col = mix(cA, getB(vTex), p);\n" +
        "  } else {\n" +
        "    col = mix(getA(vTex), getB(vTex), p);\n" +
        "  }\n" +
        "  gl_FragColor = vec4(clamp(col.rgb, 0.0, 1.0), 1.0);\n" +
        "}";

    private static final String VS_IMG =
        "attribute vec2 aPos;\n" +
        "attribute vec2 aTex;\n" +
        "uniform vec4 uRect;\n" +
        "uniform vec4 uCrop;\n" +
        "uniform float uFlipH;\n" +
        "uniform float uRotRad;\n" +
        "varying vec2 vTex;\n" +
        "varying vec2 vLocal;\n" +
        "void main() {\n" +
        "  vec2 pos = vec2(mix(uRect.x, uRect.z, (aPos.x + 1.0) * 0.5), mix(uRect.y, uRect.w, (aPos.y + 1.0) * 0.5));\n" +
        "  gl_Position = vec4(pos, 0.0, 1.0);\n" +
        "  vLocal = aTex;\n" +
        "  vec2 t = aTex - 0.5;\n" +
        "  if (uFlipH > 0.5) t.x = -t.x;\n" +
        "  if (abs(uRotRad) > 0.01) {\n" +
        "    float cs = cos(uRotRad); float sn = sin(uRotRad);\n" +
        "    t = vec2(t.x * cs - t.y * sn, t.x * sn + t.y * cs);\n" +
        "  }\n" +
        "  vec2 cTex = uCrop.xy + (t + 0.5) * uCrop.zw;\n" +
        "  vTex = vec2(cTex.x, 1.0 - cTex.y);\n" +
        "}";

    private static final String FS_IMG = FS_OES
        .replace("#extension GL_OES_EGL_image_external : require\n", "")
        .replace("samplerExternalOES", "sampler2D");

    static class ClipSeg {
        double start, end, speed, volume = 1.0, scale, opacity, bright, contrast, sat, warm, gray;
        String layout, mask, pipBorderColor, transition;
        double xPct, yPct, splitInnerX = -1, splitInnerY = -1, splitInnerZoom = 1.0, pipX, pipY, pipBoxScale, pipInnerZoom, pipInnerX, pipInnerY, pipBorderWidth;
        double cropT, cropB, cropL, cropR, rotate;
        boolean flipH, manualPos, manualPip, isCircle;
        boolean isGap = false;
        double gapDur = 0.0;
        boolean holdFrame = false;
        long manualPipAt;
    }

    static class CamSeg {
        double start, end, intensity;
        String effect;
    }

    static class OverlaySeg {
        double start, end;
        String path;
        String arLayout;
        double arDx = 0, arDy = 0, arZoom = 1.0, pipAlpha = 1.0;
        boolean arTrans = false;
        ClipSeg pipClip;
    }

    static class BrollVidSeg {
        double start, end, speed, inPoint, opacity = 1.0;
        String path, layout, transition = "fade", fit = "cover";
        ClipSeg clip;
    }

    static class BrollImgSeg {
        double start, end, opacity = 1.0;
        String path, layout, transition = "fade", motion = "zoom-in";
        ClipSeg clip;
    }

    static class VideoDecoderHelper {
        MediaExtractor extractor;
        MediaCodec codec;
        SurfaceTexture st;
        Surface surf;
        int texId;
        int vidW = 720, vidH = 1280;
        boolean inputDone = false, outputDone = false;
        long lastPtsUs = -1;
        final Object sync = new Object();
        boolean avail = false;
        final float[] stMatrix = new float[16];

        void open(android.content.Context ctx, String path) throws Exception {
            Matrix.setIdentityM(stMatrix, 0);
            int[] t = new int[1];
            GLES20.glGenTextures(1, t, 0);
            texId = t[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

            st = new SurfaceTexture(texId);
            st.setOnFrameAvailableListener(s -> {
                synchronized (sync) { avail = true; sync.notifyAll(); }
            });
            surf = new Surface(st);

            extractor = new MediaExtractor();
            if (path.startsWith("content://") || path.startsWith("file://")) {
                extractor.setDataSource(ctx, Uri.parse(path), null);
            } else {
                extractor.setDataSource(path);
            }
            int trk = -1;
            MediaFormat fmt = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("video/")) { trk = i; fmt = f; break; }
            }
            if (trk < 0 || fmt == null) throw new RuntimeException("No video track");
            extractor.selectTrack(trk);

            int rawW = fmt.getInteger(MediaFormat.KEY_WIDTH);
            int rawH = fmt.getInteger(MediaFormat.KEY_HEIGHT);
            int rot = fmt.containsKey(MediaFormat.KEY_ROTATION) ? fmt.getInteger(MediaFormat.KEY_ROTATION) : 0;
            if (rot == 90 || rot == 270) { vidW = rawH; vidH = rawW; }
            else { vidW = rawW; vidH = rawH; }

            codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME));
            codec.configure(fmt, surf, null, 0);
            codec.start();
        }

        java.util.concurrent.atomic.AtomicLong runGuard = null;
        long boundRunId = 0L;
        long frameUs = 33_333L;

        void decodeTo(long targetUs) {
            if (codec == null || extractor == null) return;
            try {
                long _tolUs = Math.max(4_000L, Math.round(frameUs * 0.45));
                if (lastPtsUs >= 0 && Math.abs(lastPtsUs - targetUs) < _tolUs) {
                    return;
                }
                if (lastPtsUs >= 0 && (targetUs < lastPtsUs - 200_000L || targetUs > lastPtsUs + 2_000_000L)) {
                    extractor.seekTo(Math.max(0L, targetUs), MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                    codec.flush();
                    inputDone = false;
                    outputDone = false;
                    lastPtsUs = -1;
                }
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                int decodedGuard = 0;
                int tryAgainGuard = 0;
                while (!outputDone && (runGuard == null || runGuard.get() == boundRunId) && decodedGuard < 1200 && tryAgainGuard < 240) {
                    if (!inputDone) {
                        int inIdx = codec.dequeueInputBuffer(8000);
                        if (inIdx >= 0) {
                            ByteBuffer b = codec.getInputBuffer(inIdx);
                            int sz = extractor.readSampleData(b, 0);
                            if (sz < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sz, extractor.getSampleTime(), 0);
                                extractor.advance();
                            }
                        }
                    }
                    int outIdx = codec.dequeueOutputBuffer(info, 10000);
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        tryAgainGuard++;
                        continue;
                    }
                    if (outIdx >= 0) {
                        tryAgainGuard = 0;
                        decodedGuard++;
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true;
                        long _renLeadUs = Math.max(2_000L, Math.round(frameUs * 0.25));
                        boolean render = info.size > 0 && (info.presentationTimeUs >= targetUs - _renLeadUs || (outputDone && lastPtsUs < 0));
                        if (render) {
                            synchronized (sync) { avail = false; }
                            codec.releaseOutputBuffer(outIdx, true);
                            lastPtsUs = info.presentationTimeUs;
                            boolean gotFrame = false;
                            synchronized (sync) {
                                long dl = System.currentTimeMillis() + 600;
                                while (!avail && System.currentTimeMillis() < dl) {
                                    try { sync.wait(10); } catch (InterruptedException ignored) { break; }
                                }
                                gotFrame = avail;
                            }
                            if (gotFrame) {
                                st.updateTexImage();
                                st.getTransformMatrix(stMatrix);
                            } else {
                                android.util.Log.w("GpuExport", "SurfaceTexture frame timeout at pts=" + info.presentationTimeUs);
                            }
                            break;
                        } else {
                            codec.releaseOutputBuffer(outIdx, false);
                            lastPtsUs = info.presentationTimeUs;
                        }
                    }
                }
                if (!outputDone && decodedGuard >= 1200) {
                    android.util.Log.w("GpuExport", "decodeTo hit GOP guard at targetUs=" + targetUs + " lastPtsUs=" + lastPtsUs);
                }
            } catch (Exception decEx) {
                android.util.Log.e("GpuExport", "decodeTo error at targetUs=" + targetUs + ": " + decEx.getMessage(), decEx);
            }
        }

        void release() {
            if (codec != null) { try { codec.stop(); codec.release(); } catch (Exception ignored) {} codec = null; }
            if (extractor != null) { try { extractor.release(); } catch (Exception ignored) {} extractor = null; }
            if (surf != null) { try { surf.release(); } catch (Exception ignored) {} surf = null; }
            if (st != null) { try { st.release(); } catch (Exception ignored) {} st = null; }
            if (texId != 0) { try { GLES20.glDeleteTextures(1, new int[]{texId}, 0); } catch (Exception ignored) {} texId = 0; }
        }
    }

    @PluginMethod
    public void applyOtaUpdate(PluginCall call) {
        File otaDir = new File(getContext().getFilesDir(), "ota_www");
        if (new File(otaDir, "index.html").exists()) {
            getActivity().runOnUiThread(() -> {
                getBridge().setServerBasePath(otaDir.getAbsolutePath());
                call.resolve();
            });
        } else {
            call.reject("OTA file missing");
        }
    }

    @PluginMethod
    public void cancel(PluginCall call) {
        activeRunId.incrementAndGet();
        cancelled = true;
        call.resolve();
    }

    @PluginMethod
    public void exportVideo(PluginCall call) {
        final long myRunId = activeRunId.incrementAndGet();
        cancelled = false;
        String arollPath = call.getString("arollPath");
        String audioWavPath = call.getString("audioWavPath");
        String outPath = call.getString("outPath");
        final String[] stage = {"init"};
        int w = Math.max(16, call.getInt("width", 720) & ~15);
        int h = Math.max(16, call.getInt("height", 1280) & ~15);
        int fps = call.getInt("fps", 24);
        int bitrate = call.getInt("bitrate", 8000000);
        double outDur = call.getDouble("outDuration", 1.0);
        String clipsJson = call.getString("clipsJson", "[]");
        String overlaysJson = call.getString("overlaysJson", "[]");
        String brollVidsJson = call.getString("brollVidsJson", "[]");
        String brollImgsJson = call.getString("brollImgsJson", "[]");
        String camJson = call.getString("camJson", "[]");
        boolean topProgBar = call.getBoolean("topProgBar", false);
        boolean mixArollAudio = call.getBoolean("mixArollAudio", false);
        double voiceVol = call.getDouble("voiceVol", 1.0);
        final boolean autoDuckEnabled = call.getBoolean("autoDuck", false);
        final double autoDuckDb = Math.max(0.0, Math.min(24.0, call.getDouble("duckDb", 12.0)));
        final String musicEffectsJson = call.getString("musicEffectsJson", "[]");
        final List<double[]> mfxRanges = new java.util.ArrayList<>();
        final List<Integer> mfxKinds = new java.util.ArrayList<>(); // 1=silence, 2=duck, 3=muffle
        try {
            org.json.JSONArray mArr = new org.json.JSONArray(musicEffectsJson);
            for (int mi = 0; mi < mArr.length(); mi++) {
                org.json.JSONObject mo = mArr.optJSONObject(mi);
                if (mo == null) continue;
                double ms = mo.has("start") ? mo.optDouble("start", 0) : mo.optDouble("time", 0);
                double md = mo.optDouble("duration", 1.2);
                double me = mo.has("end") ? mo.optDouble("end", ms + md) : (ms + md);
                String mk = (mo.optString("type", "") + " " + mo.optString("effect", "") + " " + mo.optString("kind", "")).toLowerCase();
                int code = (mk.contains("silence") || mk.contains("drop")) ? 1 : (mk.contains("duck") ? 2 : ((mk.contains("muffle") || mk.contains("lowpass") || mk.contains("underwater")) ? 3 : 0));
                if (code > 0 && me > ms) { mfxRanges.add(new double[]{ms, me}); mfxKinds.add(code); }
            }
        } catch (Exception ignored) {}

        if (arollPath == null || outPath == null) {
            call.reject("Missing arollPath or outPath");
            return;
        }

        executor.submit(() -> {
            MediaCodec vEnc = null, aEnc = null;
            MediaMuxer muxer = null;
            EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
            EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
            EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
            VideoDecoderHelper arDec = new VideoDecoderHelper();
            VideoDecoderHelper brDec = null;
            String activeBrPath = "";
            int ovTexId = 0;
            int brImgTexId = 0, brImgW = 1, brImgH = 1;
            String loadedBrImgPath = "";
            File arPcmTmp = null;
            File aacTmpFile = null;
            java.io.DataOutputStream aacDos = null;
            java.io.DataInputStream aacDis = null;
            int[] fboIds = new int[2];
        int[] freezeFboArr = new int[1];
        int[] freezeTexArr = new int[1];
        boolean hasFreezeFrame = false;
            int[] fboTexIds = new int[2];

            try {
                List<ClipSeg> clips = parseClips(clipsJson);
                List<OverlaySeg> overlays = parseOverlays(overlaysJson);
                List<BrollVidSeg> brollVids = parseBrollVids(brollVidsJson);
                List<BrollImgSeg> brollImgs = parseBrollImgs(brollImgsJson);
                List<CamSeg> camCues = parseCams(camJson);

                File outFile = new File(outPath);
                if (outFile.getParentFile() != null) outFile.getParentFile().mkdirs();

                boolean hasWavAudio = audioWavPath != null && new File(audioWavPath).exists();
                muxer = new MediaMuxer(outPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);

                // Configure Hardware Video Encoder
                MediaFormat vFmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
                vFmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                vFmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
                vFmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
                vFmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
                stage[0] = "video-encoder-init";
                vEnc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                vEnc.configure(vFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                Surface encSurface = vEnc.createInputSurface();
                vEnc.start();

                // Setup EGL on Encoder Surface
                stage[0] = "egl-init";
                eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
                int[] ver = new int[2];
                EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1);
                int[] cfgAttr = {
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    0x3142, 1, // EGL_RECORDABLE_ANDROID
                    EGL14.EGL_NONE
                };
                EGLConfig[] cfgs = new EGLConfig[1];
                int[] num = new int[1];
                EGL14.eglChooseConfig(eglDisplay, cfgAttr, 0, cfgs, 0, 1, num, 0);
                if (num[0] == 0 || cfgs[0] == null) {
                    int[] fallbackAttr = {
                        EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_NONE
                    };
                    EGL14.eglChooseConfig(eglDisplay, fallbackAttr, 0, cfgs, 0, 1, num, 0);
                }
                if (num[0] == 0 || cfgs[0] == null) throw new RuntimeException("No matching EGLConfig");
                eglContext = EGL14.eglCreateContext(eglDisplay, cfgs[0], EGL14.EGL_NO_CONTEXT, new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
                eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, cfgs[0], encSurface, new int[]{EGL14.EGL_NONE}, 0);
                EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext);

                int progOes = buildProgram(VS_OES, FS_OES);
                int prog2d = buildProgram(VS_2D, FS_2D);
                int progImg = buildProgram(VS_IMG, FS_IMG);
                int progTrans = buildProgram(VS_TRANS, FS_TRANS);
                int progGlTrans = buildProgram(VS_GL_TRANS, FS_GL_TRANS);
                GLES20.glGenFramebuffers(2, fboIds, 0);
                GLES20.glGenTextures(2, fboTexIds, 0);
                for (int fi = 0; fi < 2; fi++) {
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTexIds[fi]);
                    GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[fi]);
                    GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fboTexIds[fi], 0);
                }
                GLES20.glGenFramebuffers(1, freezeFboArr, 0);
                GLES20.glGenTextures(1, freezeTexArr, 0);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, freezeTexArr[0]);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, freezeFboArr[0]);
                GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, freezeTexArr[0], 0);
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                int[] brImgTexArr = new int[1];
                GLES20.glGenTextures(1, brImgTexArr, 0);
                brImgTexId = brImgTexArr[0];
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, brImgTexId);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
                int[] prevBrImgTexArr = new int[1];
                GLES20.glGenTextures(1, prevBrImgTexArr, 0);
                int prevBrImgTexId = prevBrImgTexArr[0];
                String loadedPrevBrImgPath = "";
                int prevBrImgW = 1, prevBrImgH = 1;
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, prevBrImgTexId);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

                int[] ovTexArr = new int[1];
                GLES20.glGenTextures(1, ovTexArr, 0);
                ovTexId = ovTexArr[0];
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ovTexId);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

                stage[0] = "aroll-open";
                arDec.open(getContext(), arollPath);

                int wavSr = 48000;
                if (hasWavAudio) {
                    try (FileInputStream hdrFis = new FileInputStream(audioWavPath)) {
                        byte[] hdr = new byte[44];
                        if (hdrFis.read(hdr) >= 28) {
                            int parsedSr = (hdr[24] & 0xFF) | ((hdr[25] & 0xFF) << 8) | ((hdr[26] & 0xFF) << 16) | ((hdr[27] & 0xFF) << 24);
                            if (parsedSr >= 8000 && parsedSr <= 96000) wavSr = parsedSr;
                        }
                    } catch (Exception ignored) {}
                }
                if (mixArollAudio && voiceVol > 0.001) {
                    stage[0] = "aroll-audio-extract";
                    arPcmTmp = extractArollPcm(getContext(), arollPath, clips, voiceVol, wavSr);
                }
                boolean hasArPcm = arPcmTmp != null && arPcmTmp.exists() && arPcmTmp.length() > 0;
                boolean hasAudio = hasWavAudio || hasArPcm;
                // Configure Audio Encoder if WAV or native A-Roll audio exists
                int aTrack = -1, vTrack = -1;
                boolean muxerStarted = false;
                if (hasAudio) {
                    MediaFormat aFmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, wavSr, 2);
                    aFmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
                    aFmt.setInteger(MediaFormat.KEY_BIT_RATE, 192000);
                    aFmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
                    aEnc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
                    aEnc.configure(aFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    aEnc.start();
                }

                // Wait for encoder format before muxer start if needed
                List<byte[]> pendingVData = new ArrayList<>();
                List<MediaCodec.BufferInfo> pendingVInfo = new ArrayList<>();
                MediaFormat vOutFmt = null;
                MediaFormat aOutFmt = null;

                // Encode Audio first into memory/muxer or interleaved?
                // Interleaving: we can encode all audio buffers first, collect aac packets, then muxer starts as soon as both formats are known!
                aacTmpFile = File.createTempFile("exec_aac_", ".bin", getContext().getCacheDir());
                int aacTotalPkts = 0;
                int aacReadIdx = 0;
                byte[] nextAacBuf = null;
                MediaCodec.BufferInfo nextAacInfo = new MediaCodec.BufferInfo();
                boolean hasNextAac = false;
                byte[] aacScratch = new byte[16384];
                stage[0] = "audio-encode";
                if (hasAudio && aEnc != null) {
                    aacDos = new java.io.DataOutputStream(new java.io.BufferedOutputStream(new java.io.FileOutputStream(aacTmpFile), 32768));
                    FileInputStream wavFis = hasWavAudio ? new FileInputStream(audioWavPath) : null;
                    FileInputStream arFis = hasArPcm ? new FileInputStream(arPcmTmp) : null;
                    try {
                        if (wavFis != null) wavFis.skip(44); // WAV header
                        byte[] wavBuf = new byte[4096];
                        byte[] arBuf = new byte[4096];
                        byte[] mixBuf = new byte[4096];
                        boolean wavDone = (wavFis == null);
                        boolean arDone = (arFis == null);
                        boolean aInDone = false, aOutDone = false;
                        long samplesRead = 0;
                        final double duckFloor = autoDuckEnabled ? Math.pow(10.0, -autoDuckDb / 20.0) : 1.0;
                        final double lpAlpha = 1.0 - Math.exp(-2.0 * Math.PI * 480.0 / wavSr);
                        double duckEnv = 1.0, lpL = 0.0, lpR = 0.0, voicePeakEnv = 0.0;
                        MediaCodec.BufferInfo aInfo = new MediaCodec.BufferInfo();
                        while (!aOutDone && !cancelled && activeRunId.get() == myRunId) {
                            if (!aInDone) {
                                int inIdx = aEnc.dequeueInputBuffer(5000);
                                if (inIdx >= 0) {
                                    ByteBuffer ib = aEnc.getInputBuffer(inIdx);
                                    int chunkMax = Math.min(mixBuf.length, ib.capacity()) & ~3;
                                    int rw = 0, ra = 0;
                                    if (!wavDone) {
                                        rw = wavFis.read(wavBuf, 0, chunkMax);
                                        if (rw <= 0) { rw = 0; wavDone = true; }
                                    }
                                    if (!arDone) {
                                        ra = arFis.read(arBuf, 0, chunkMax);
                                        if (ra <= 0) { ra = 0; arDone = true; }
                                    }
                                    int r = Math.max(rw, ra) & ~3;
                                    if (r <= 0) {
                                        aEnc.queueInputBuffer(inIdx, 0, 0, (samplesRead * 1_000_000L) / wavSr, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                        aInDone = true;
                                    } else {
                                        if (rw > 0 && ra > 0) {
                                            final boolean applyStemDsp = autoDuckEnabled || !mfxRanges.isEmpty();
                                            for (int bi = 0; bi < r; bi += 4) {
                                                int s1L = (bi + 1 < rw) ? (short) ((wavBuf[bi] & 0xFF) | (wavBuf[bi + 1] << 8)) : 0;
                                                int s1R = (bi + 3 < rw) ? (short) ((wavBuf[bi + 2] & 0xFF) | (wavBuf[bi + 3] << 8)) : 0;
                                                int s2L = (bi + 1 < ra) ? (short) ((arBuf[bi] & 0xFF) | (arBuf[bi + 1] << 8)) : 0;
                                                int s2R = (bi + 3 < ra) ? (short) ((arBuf[bi + 2] & 0xFF) | (arBuf[bi + 3] << 8)) : 0;
                                                if (applyStemDsp) {
                                                    double tSec = (double) (samplesRead + (bi / 4)) / wavSr;
                                                    double tgt = 1.0;
                                                    boolean muffle = false;
                                                    if (autoDuckEnabled) {
                                                        double vp = Math.max(Math.abs(s2L), Math.abs(s2R)) / 32768.0;
                                                        voicePeakEnv = (vp > voicePeakEnv) ? (voicePeakEnv + 0.12 * (vp - voicePeakEnv)) : (voicePeakEnv * 0.9992);
                                                        if (voicePeakEnv > 0.035) tgt = Math.min(tgt, duckFloor);
                                                    }
                                                    for (int mi = 0; mi < mfxRanges.size(); mi++) {
                                                        double[] rg = mfxRanges.get(mi);
                                                        if (tSec >= rg[0] && tSec <= rg[1]) {
                                                            int kc = mfxKinds.get(mi);
                                                            if (kc == 1) tgt = 0.0;
                                                            else if (kc == 2) tgt = Math.min(tgt, 0.31);
                                                            else if (kc == 3) { tgt = Math.min(tgt, 0.60); muffle = true; }
                                                        }
                                                    }
                                                    duckEnv += (tgt - duckEnv) * 0.0025;
                                                    double mL = s1L * duckEnv;
                                                    double mR = s1R * duckEnv;
                                                    if (muffle) {
                                                        lpL += lpAlpha * (mL - lpL);
                                                        lpR += lpAlpha * (mR - lpR);
                                                        mL = lpL; mR = lpR;
                                                    } else {
                                                        lpL = mL; lpR = mR;
                                                    }
                                                    s1L = (int) Math.round(mL);
                                                    s1R = (int) Math.round(mR);
                                                }
                                                int sumL = s1L + s2L;
                                                int sumR = s1R + s2R;
                                                if (sumL > 32767) sumL = 32767; else if (sumL < -32768) sumL = -32768;
                                                if (sumR > 32767) sumR = 32767; else if (sumR < -32768) sumR = -32768;
                                                mixBuf[bi] = (byte) (sumL & 0xFF);
                                                mixBuf[bi + 1] = (byte) ((sumL >> 8) & 0xFF);
                                                if (bi + 3 < r) {
                                                    mixBuf[bi + 2] = (byte) (sumR & 0xFF);
                                                    mixBuf[bi + 3] = (byte) ((sumR >> 8) & 0xFF);
                                                }
                                            }
                                        } else if (rw > 0) {
                                            System.arraycopy(wavBuf, 0, mixBuf, 0, r);
                                        } else {
                                            System.arraycopy(arBuf, 0, mixBuf, 0, r);
                                        }
                                        ib.clear();
                                        ib.put(mixBuf, 0, r);
                                        long pts = (samplesRead * 1_000_000L) / wavSr;
                                        samplesRead += r / 4; // 16-bit stereo = 4 bytes/sample
                                        aEnc.queueInputBuffer(inIdx, 0, r, pts, 0);
                                    }
                                }
                            }
                            int outIdx = aEnc.dequeueOutputBuffer(aInfo, 5000);
                            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                aOutFmt = aEnc.getOutputFormat();
                            } else if (outIdx >= 0) {
                                if ((aInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) aOutDone = true;
                                if ((aInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && aInfo.size > 0) {
                                    ByteBuffer ob = aEnc.getOutputBuffer(outIdx);
                                    if (aInfo.size > aacScratch.length) aacScratch = new byte[aInfo.size];
                                    ob.position(aInfo.offset);
                                    ob.get(aacScratch, 0, aInfo.size);
                                    aacDos.writeInt(aInfo.size);
                                    aacDos.writeLong(aInfo.presentationTimeUs);
                                    aacDos.writeInt(aInfo.flags);
                                    aacDos.write(aacScratch, 0, aInfo.size);
                                    aacTotalPkts++;
                                }
                                aEnc.releaseOutputBuffer(outIdx, false);
                            }
                        }
                    } finally {
                        if (wavFis != null) { try { wavFis.close(); } catch (Exception ignored) {} }
                        if (arFis != null) { try { arFis.close(); } catch (Exception ignored) {} }
                        if (aacDos != null) { try { aacDos.flush(); aacDos.close(); } catch (Exception ignored) {} aacDos = null; }
                    }
                    aEnc.stop(); aEnc.release(); aEnc = null;
                    if (aacTotalPkts > 0) {
                        aacDis = new java.io.DataInputStream(new java.io.BufferedInputStream(new java.io.FileInputStream(aacTmpFile), 32768));
                        int nSz = aacDis.readInt();
                        long nPts = aacDis.readLong();
                        int nFlags = aacDis.readInt();
                        if (nextAacBuf == null || nSz > nextAacBuf.length) nextAacBuf = new byte[Math.max(nSz, 4096)];
                        aacDis.readFully(nextAacBuf, 0, nSz);
                        nextAacInfo.set(0, nSz, nPts, nFlags);
                        hasNextAac = true;
                        aacReadIdx = 1;
                    }
                }

                int totalFrames = Math.max(1, (int) Math.ceil(outDur * fps));
                long frameDurNs = 1_000_000_000L / fps;
                String loadedOvPath = "";
                MediaCodec.BufferInfo vInfo = new MediaCodec.BufferInfo();
                int aPktIdx = 0;

                FloatBuffer fb = ByteBuffer.allocateDirect(FULL_QUAD.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
                fb.put(FULL_QUAD).position(0);

                boolean hasAnyHoldGap = false;
                for (ClipSeg csCheck : clips) {
                    if (csCheck != null && csCheck.isGap && csCheck.holdFrame) { hasAnyHoldGap = true; break; }
                }
                stage[0] = "gpu-frame-loop";
                for (int fIdx = 0; fIdx < totalFrames && !cancelled && activeRunId.get() == myRunId; fIdx++) {
                    double outT = fIdx / (double) fps;
                    ClipSeg activeClip = findClipAt(clips, outT);
                    double srcT = mapOutToSrc(clips, outT);
                    float camSc = getCameraScaleAt(camCues, srcT);

                    boolean inGapSeg = (activeClip != null && activeClip.isGap);
                    if (activeClip != null && (!inGapSeg || (activeClip.holdFrame && !hasFreezeFrame))) {
                        arDec.runGuard = activeRunId; arDec.boundRunId = myRunId;
                        arDec.frameUs = Math.max(8_000L, Math.round(1_000_000.0 / Math.max(1, fps)));
                        arDec.decodeTo((long) (srcT * 1_000_000.0));
                    }

                    BrollImgSeg activeBrImg = findBrollImgAt(brollImgs, outT);
                    if (activeBrImg != null && !activeBrImg.path.equals(loadedBrImgPath)) {
                        Bitmap ibmp = BitmapFactory.decodeFile(activeBrImg.path);
                        if (ibmp != null) {
                            brImgW = Math.max(1, ibmp.getWidth());
                            brImgH = Math.max(1, ibmp.getHeight());
                            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, brImgTexId);
                            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, ibmp, 0);
                            ibmp.recycle();
                            loadedBrImgPath = activeBrImg.path;
                        }
                    }

                    BrollVidSeg activeBr = findBrollVidAt(brollVids, outT);
                    if (activeBr != null) {
                        if (brDec == null || !activeBr.path.equals(activeBrPath)) {
                            if (brDec != null) brDec.release();
                            brDec = new VideoDecoderHelper();
                            brDec.open(getContext(), activeBr.path);
                            activeBrPath = activeBr.path;
                        }
                        double bt = Math.max(0.0, activeBr.inPoint + (outT - activeBr.start) * activeBr.speed);
                        brDec.runGuard = activeRunId; brDec.boundRunId = myRunId;
                        brDec.frameUs = Math.max(8_000L, Math.round(1_000_000.0 / Math.max(1, fps)));
                        brDec.decodeTo((long) (bt * 1_000_000.0));
                    }

                    OverlaySeg activeOv = findOverlayAt(overlays, outT);
                    if (activeOv != null && !activeOv.path.equals(loadedOvPath)) {
                        Bitmap bmp = BitmapFactory.decodeFile(activeOv.path);
                        if (bmp != null) {
                            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ovTexId);
                            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
                            bmp.recycle();
                            loadedOvPath = activeOv.path;
                        }
                    }

                    if (hasAnyHoldGap && activeClip != null && (!inGapSeg || !hasFreezeFrame) && arDec.lastPtsUs >= 0 && freezeFboArr[0] != 0) {
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, freezeFboArr[0]);
                        GLES20.glViewport(0, 0, w, h);
                        GLES20.glClearColor(0f, 0f, 0f, 1f);
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                        drawOesQuad(progOes, fb, arDec, applyArPos(new float[]{-1f, -1f, 1f, 1f}, activeClip), activeClip, w, h, 0.5f, 0f, 0f, camSc, false, 1f);
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                        hasFreezeFrame = true;
                    }
                    GLES20.glViewport(0, 0, w, h);
                    GLES20.glClearColor(0f, 0f, 0f, 1f);
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                    GLES20.glEnable(GLES20.GL_BLEND);
                    GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);

                    String ovArLay = (activeOv != null && activeOv.arLayout != null && !"auto".equals(activeOv.arLayout)) ? activeOv.arLayout : "auto";
                    String lay = activeBr != null ? activeBr.layout : (activeBrImg != null ? activeBrImg.layout : (!"auto".equals(ovArLay) ? ovArLay : (activeClip != null ? activeClip.layout : "fullscreen")));
                    boolean drawArPipAfterOv = false;
                    boolean brDrivesSplit = (activeBr != null && brDec != null && ("split-top".equals(activeBr.layout) || "split-bottom".equals(activeBr.layout) || "split-left".equals(activeBr.layout) || "split-right".equals(activeBr.layout)));
                    boolean brImgDrivesSplit = (activeBr == null && activeBrImg != null && !loadedBrImgPath.isEmpty() && ("split-top".equals(activeBrImg.layout) || "split-bottom".equals(activeBrImg.layout) || "split-left".equals(activeBrImg.layout) || "split-right".equals(activeBrImg.layout)));
                    boolean ovDrivesSplit = ("split-top".equals(ovArLay) || "split-bottom".equals(ovArLay) || "split-left".equals(ovArLay) || "split-right".equals(ovArLay));
                    boolean brollDrivesSplit = brDrivesSplit || brImgDrivesSplit || ovDrivesSplit;
                    float brAlpha = 1f, brZoom = 1f, brDx = 0f, brDy = 0f;
                    float brImgAlpha = 1f, brImgZoom = 1f, brImgDx = 0f, brImgDy = 0f, brImgPanX = 0f;
                    float arTransZoom = 1f, arTransDx = 0f, arTransDy = 0f;
                    boolean brImgInWin = false, brImgOutWin = false;
                    float brImgEase = 0f, brImgRawU = 0f;
                    String brImgTransName = "fade";
                    if (activeBr == null && activeBrImg != null && !loadedBrImgPath.isEmpty()) {
                        double durImg = Math.max(0.1, activeBrImg.end - activeBrImg.start);
                        double cueProg = Math.max(0.0, Math.min(1.0, (outT - activeBrImg.start) / durImg));
                        String mot = activeBrImg.motion != null ? activeBrImg.motion : "zoom-in";
                        if ("zoom-in".equals(mot) || "ken-burns".equals(mot)) brImgZoom = (float)(1.0 + 0.10 * cueProg);
                        else if ("zoom-out".equals(mot)) brImgZoom = (float)(1.10 - 0.10 * cueProg);
                        else if ("pan-left".equals(mot)) { brImgZoom = 1.08f; brImgPanX = (float)((0.5 - cueProg) * 0.06); }
                        else if ("pan-right".equals(mot)) { brImgZoom = 1.08f; brImgPanX = (float)((cueProg - 0.5) * 0.06); }
                        double hTr = ("cut".equals(activeBrImg.transition) || durImg < 1.0) ? 0.0 : Math.min(0.34, durImg * 0.28);
                        boolean hasAdjNextImg = false, hasAdjShortPrevImg = false;
                        for (BrollImgSeg ob : brollImgs) {
                            if (ob != activeBrImg && Math.abs(ob.start - activeBrImg.end) < 0.14) hasAdjNextImg = true;
                            if (ob != activeBrImg && Math.abs(ob.end - activeBrImg.start) < 0.14 && (ob.end - ob.start) < 1.0) hasAdjShortPrevImg = true;
                        }
                        for (BrollVidSeg ob : brollVids) {
                            if (Math.abs(ob.start - activeBrImg.end) < 0.14) hasAdjNextImg = true;
                            if (Math.abs(ob.end - activeBrImg.start) < 0.14 && (ob.end - ob.start) < 1.0) hasAdjShortPrevImg = true;
                        }
                        if (hTr > 0.01) {
                            String bTr = activeBrImg.transition != null ? activeBrImg.transition : "fade";
                            brImgTransName = bTr;
                            boolean isSpImg = "split-top".equals(lay) || "split-bottom".equals(lay) || "split-left".equals(lay) || "split-right".equals(lay);
                            double multImg = "whip-pan".equals(bTr) ? 2.3 : 2.0;
                            if (!hasAdjShortPrevImg && outT < activeBrImg.start + hTr) {
                                brImgInWin = true;
                                double u = Math.max(0.0, Math.min(1.0, (outT - (activeBrImg.start - hTr)) / (2.0 * hTr)));
                                float ease = (float)(u * u * u * (u * (u * 6.0 - 15.0) + 10.0));
                                brImgRawU = (float) u;
                                brImgEase = ease;
                                if ("fade".equals(bTr) || "dissolve".equals(bTr)) brImgAlpha = ease;
                                else if ("zoom".equals(bTr) || "zoom-in".equals(bTr)) { brImgAlpha = ease; brImgZoom *= (float)(0.86 + 0.14 * ease); arTransZoom = isSpImg ? (float)(0.86 + 0.14 * ease) : (float)(1.0 + 0.14 * ease); }
                                else if ("slide".equals(bTr) || "whip-pan".equals(bTr)) { brImgDx = (float)((1.0 - ease) * multImg); arTransDx = isSpImg ? brImgDx : (float)(-ease * multImg); }
                                else if ("slide-left".equals(bTr)) { brImgDx = -(1f - ease) * 2f; arTransDx = isSpImg ? brImgDx : (ease * 2f); }
                                else if ("slide-up".equals(bTr)) { brImgDy = -(1f - ease) * 2f; arTransDy = isSpImg ? brImgDy : (ease * 2f); }
                                else if ("slide-down".equals(bTr)) { brImgDy = (1f - ease) * 2f; arTransDy = isSpImg ? brImgDy : (-ease * 2f); }
                                else brImgAlpha = ease;
                            } else if (!hasAdjNextImg && outT > activeBrImg.end - hTr) {
                                brImgOutWin = true;
                                double u = Math.max(0.0, Math.min(1.0, (outT - (activeBrImg.end - hTr)) / (2.0 * hTr)));
                                float outS = (float)(u * u * u * (u * (u * 6.0 - 15.0) + 10.0));
                                brImgRawU = (float) u;
                                brImgEase = outS;
                                float outA = 1f - outS;
                                if ("fade".equals(bTr) || "dissolve".equals(bTr)) brImgAlpha = outA;
                                else if ("zoom".equals(bTr) || "zoom-in".equals(bTr)) { brImgAlpha = outA; brImgZoom *= (float)(1.0 + 0.14 * outS); arTransZoom = isSpImg ? (float)(1.0 + 0.14 * outS) : (float)(0.86 + 0.14 * outS); }
                                else if ("slide".equals(bTr) || "whip-pan".equals(bTr)) { brImgDx = (float)(-outS * multImg); arTransDx = isSpImg ? brImgDx : (float)((1.0 - outS) * multImg); }
                                else if ("slide-left".equals(bTr)) { brImgDx = outS * 2f; arTransDx = isSpImg ? brImgDx : (-(1f - outS) * 2f); }
                                else if ("slide-up".equals(bTr)) { brImgDy = outS * 2f; arTransDy = isSpImg ? brImgDy : (-(1f - outS) * 2f); }
                                else if ("slide-down".equals(bTr)) { brImgDy = -outS * 2f; arTransDy = isSpImg ? brImgDy : ((1f - outS) * 2f); }
                                else brImgAlpha = outA;
                            }
                        }
                        brImgAlpha *= (float) activeBrImg.opacity;
                    }
                    float pipAlpha = (activeOv != null) ? (float) Math.max(0.0, Math.min(1.0, activeOv.pipAlpha)) : 1f;
                    if (ovDrivesSplit && activeOv != null && activeOv.arTrans) {
                        arTransDx = (float) activeOv.arDx;
                        arTransDy = (float) activeOv.arDy;
                        arTransZoom = (float) activeOv.arZoom;
                    }
                    boolean brVidInWin = false, brVidOutWin = false;
                    float brVidEase = 0f, brVidRawU = 0f;
                    String brVidTransName = "fade";
                    if (activeBr != null) {
                        double brDur = Math.max(0.0, activeBr.end - activeBr.start);
                        String bTr = activeBr.transition != null ? activeBr.transition : "fade";
                        brVidTransName = bTr;
                        double half = ("cut".equals(bTr) || brDur < 1.0) ? 0.0 : Math.min(0.34, brDur * 0.28);
                        boolean hasAdjNext = false;
                        boolean hasAdjPrev = false;
                        boolean hasAdjShortPrev = false;
                        for (BrollVidSeg ob : brollVids) {
                            if (ob != activeBr && Math.abs(ob.start - activeBr.end) < 0.14) hasAdjNext = true;
                            if (ob != activeBr && Math.abs(ob.end - activeBr.start) < 0.14) {
                                hasAdjPrev = true;
                                if ((ob.end - ob.start) < 1.0) hasAdjShortPrev = true;
                            }
                        }
                        for (BrollImgSeg ob : brollImgs) {
                            if (Math.abs(ob.start - activeBr.end) < 0.14) hasAdjNext = true;
                            if (Math.abs(ob.end - activeBr.start) < 0.14) {
                                hasAdjPrev = true;
                                if ((ob.end - ob.start) < 1.0) hasAdjShortPrev = true;
                            }
                        }
                        boolean inWin = !hasAdjShortPrev && half > 0.01 && outT >= activeBr.start - half && outT <= activeBr.start + half;
                        boolean outWin = !hasAdjNext && half > 0.01 && outT >= activeBr.end - half && outT <= activeBr.end + half;
                        brVidInWin = inWin;
                        brVidOutWin = outWin;
                        double uIn = inWin ? Math.max(0.0, Math.min(1.0, (outT - (activeBr.start - half)) / (2.0 * half))) : (outT < activeBr.start - half ? 0.0 : 1.0);
                        double easeIn = uIn * uIn * uIn * (uIn * (uIn * 6.0 - 15.0) + 10.0);
                        double uOut = outWin ? Math.max(0.0, Math.min(1.0, (outT - (activeBr.end - half)) / (2.0 * half))) : (outT > activeBr.end + half ? 1.0 : 0.0);
                        double outS = uOut * uOut * uOut * (uOut * (uOut * 6.0 - 15.0) + 10.0);
                        double easeOut = hasAdjNext ? 1.0 : (1.0 - outS);
                        if (inWin) { pipAlpha = hasAdjPrev ? 1f : (float) easeIn; brVidEase = (float) easeIn; brVidRawU = (float) uIn; }
                        else if (outWin) { pipAlpha = (float) easeOut; brVidEase = (float) outS; brVidRawU = (float) uOut; }
                        brAlpha = (float) (activeBr.opacity * easeOut * ("fade".equals(bTr) || "dissolve".equals(bTr) ? easeIn : Math.min(1.0, easeIn * 1.45)));
                        boolean isSp = "split-top".equals(lay) || "split-bottom".equals(lay) || "split-left".equals(lay) || "split-right".equals(lay);
                        double mult = "whip-pan".equals(bTr) ? 2.3 : 2.0;
                        if (inWin) {
                            if ("zoom".equals(bTr) || "zoom-in".equals(bTr)) {
                                brZoom = (float) (0.88 + 0.12 * easeIn);
                                arTransZoom = isSp ? brZoom : (float) (1.0 + 0.16 * easeIn);
                            } else if ("slide".equals(bTr) || "whip-pan".equals(bTr)) {
                                brDx = (float) ((1.0 - easeIn) * mult);
                                arTransDx = isSp ? brDx : (float) (-easeIn * mult);
                            } else if ("slide-left".equals(bTr)) {
                                brDx = (float) (-(1.0 - easeIn) * 2.0);
                                arTransDx = isSp ? brDx : (float) (easeIn * 2.0);
                            } else if ("slide-up".equals(bTr)) {
                                brDy = (float) (-(1.0 - easeIn) * 2.0);
                                arTransDy = isSp ? brDy : (float) (easeIn * 2.0);
                            } else if ("slide-down".equals(bTr)) {
                                brDy = (float) ((1.0 - easeIn) * 2.0);
                                arTransDy = isSp ? brDy : (float) (-easeIn * 2.0);
                            }
                        } else if (outWin) {
                            if ("zoom".equals(bTr) || "zoom-in".equals(bTr)) {
                                brZoom = (float) (1.0 + 0.16 * outS);
                                arTransZoom = isSp ? brZoom : (float) (0.88 + 0.12 * outS);
                            } else if ("slide".equals(bTr) || "whip-pan".equals(bTr)) {
                                brDx = (float) (-outS * mult);
                                arTransDx = isSp ? brDx : (float) ((1.0 - outS) * mult);
                            } else if ("slide-left".equals(bTr)) {
                                brDx = (float) (outS * 2.0);
                                arTransDx = isSp ? brDx : (float) (-(1.0 - outS) * 2.0);
                            } else if ("slide-up".equals(bTr)) {
                                brDy = (float) (outS * 2.0);
                                arTransDy = isSp ? brDy : (float) (-(1.0 - outS) * 2.0);
                            } else if ("slide-down".equals(bTr)) {
                                brDy = (float) (-outS * 2.0);
                                arTransDy = isSp ? brDy : (float) ((1.0 - outS) * 2.0);
                            }
                        }
                    }
                    double arRefS = activeBr != null ? activeBr.start : (activeBrImg != null ? activeBrImg.start : -1);
                    double arRefE = activeBr != null ? activeBr.end : (activeBrImg != null ? activeBrImg.end : -1);
                    ClipSeg arDrawClip = activeClip;
                    if (arRefS >= 0 && arRefE >= arRefS) {
                        if (outT < arRefS) arDrawClip = findClipAt(clips, Math.min(arRefE, arRefS + 0.01));
                        else if (outT > arRefE) arDrawClip = findClipAt(clips, Math.max(arRefS, arRefE - 0.01));
                        if (arDrawClip == null || arDrawClip.splitInnerX < 0) {
                            ClipSeg midAr = findClipAt(clips, (arRefS + arRefE) * 0.5);
                            if (midAr != null && midAr.splitInnerX >= 0) arDrawClip = midAr;
                        }
                    }
                    if (arDrawClip == null) arDrawClip = activeClip;
                    ClipSeg brSplitClip = (activeBr != null && activeBr.clip != null) ? activeBr.clip : (activeBrImg != null ? activeBrImg.clip : null);
                    double effSplitX = (arDrawClip != null && arDrawClip.splitInnerX >= 0) ? arDrawClip.splitInnerX : (brSplitClip != null && brSplitClip.splitInnerX >= 0 ? brSplitClip.splitInnerX : (arDrawClip != null ? arDrawClip.xPct : 0.5));
                    boolean isLandAr = arDec != null && arDec.vidW > arDec.vidH;
                    float defSplitY = isLandAr ? 0.45f : 0.14f;
                    double effSplitY = (arDrawClip != null && arDrawClip.splitInnerY >= 0) ? arDrawClip.splitInnerY : (brSplitClip != null && brSplitClip.splitInnerY >= 0 ? brSplitClip.splitInnerY : (arDrawClip != null && arDrawClip.manualPos ? arDrawClip.yPct : defSplitY));
                    double effSplitZoom = (arDrawClip != null && arDrawClip.splitInnerZoom > 1.001) ? arDrawClip.splitInnerZoom : (brSplitClip != null && brSplitClip.splitInnerZoom > 1.001 ? brSplitClip.splitInnerZoom : 1.0);
                    float splitXBias = (float) Math.max(0.0, Math.min(1.0, 1.0 - effSplitX));
                    float splitYBias = (float) Math.max(0.0, Math.min(1.0, effSplitY));
                    float splitCamSc = camSc * (float) Math.max(1.0, effSplitZoom);
                    boolean isUnifiedLayout = "fullscreen".equals(lay) || "pip".equals(lay) || "pip-circle".equals(lay)
                        || "split-top".equals(lay) || "split-bottom".equals(lay) || "split-left".equals(lay) || "split-right".equals(lay);
                    boolean useUnifiedFbo = isUnifiedLayout && ((activeBr != null && brDec != null && (brVidInWin || brVidOutWin))
                        || (activeBr == null && activeBrImg != null && !loadedBrImgPath.isEmpty() && (brImgInWin || brImgOutWin)));

                    if (useUnifiedFbo) {
                        boolean isEntering = (activeBr != null) ? brVidInWin : brImgInWin;
                        float uEase = (activeBr != null) ? brVidEase : brImgEase;
                        float uRaw = (activeBr != null) ? brVidRawU : brImgRawU;
                        String uTr = (activeBr != null) ? brVidTransName : brImgTransName;
                        float steadyBrAlpha = (activeBr != null) ? (float) activeBr.opacity : (float) activeBrImg.opacity;
                        boolean isBlendTr = "fade".equals(uTr) || "dissolve".equals(uTr) || "zoom".equals(uTr) || "zoom-in".equals(uTr) || "spin-zoom".equals(uTr) || "flash".equals(uTr) || "light-leak".equals(uTr) || "blur-in".equals(uTr) || "glitch".equals(uTr) || "bw-fade".equals(uTr);
                        boolean isPipLay = "fullscreen".equals(lay) || "pip".equals(lay) || "pip-circle".equals(lay);
                        boolean seqPipHandoff = isBlendTr && isPipLay;

                        // Check if an adjacent previous B-Roll image exists when entering so FBO 0 holds Scene A (B-Roll 1 -> B-Roll 2)
                        BrollImgSeg adjPrevBrImg = null;
                        if (isEntering && (activeBrImg != null || activeBr != null)) {
                            double curStart = (activeBr != null) ? activeBr.start : activeBrImg.start;
                            for (BrollImgSeg ob : brollImgs) {
                                if (ob != activeBrImg && Math.abs(ob.end - curStart) < 0.14 && (ob.end - ob.start) >= 1.0 && ob.path != null && !ob.path.isEmpty()) {
                                    adjPrevBrImg = ob;
                                    break;
                                }
                            }
                        }
                        if (adjPrevBrImg != null && !adjPrevBrImg.path.equals(loadedPrevBrImgPath)) {
                            Bitmap pbmp = BitmapFactory.decodeFile(adjPrevBrImg.path);
                            if (pbmp != null) {
                                prevBrImgW = Math.max(1, pbmp.getWidth());
                                prevBrImgH = Math.max(1, pbmp.getHeight());
                                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, prevBrImgTexId);
                                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, pbmp, 0);
                                pbmp.recycle();
                                loadedPrevBrImgPath = adjPrevBrImg.path;
                            }
                        }
                        if (adjPrevBrImg != null) seqPipHandoff = false;

                        // FBO 0: Scene A (adjacent previous B-Roll if any, else fullscreen A-Roll)
                        GLES20.glBlendFuncSeparate(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA, GLES20.GL_ZERO, GLES20.GL_ONE);
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[0]);
                        GLES20.glViewport(0, 0, w, h);
                        GLES20.glClearColor(0f, 0f, 0f, 1f);
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                        if (adjPrevBrImg != null && !loadedPrevBrImgPath.isEmpty()) {
                            String pLay = adjPrevBrImg.layout != null ? adjPrevBrImg.layout : "fullscreen";
                            float pOp = (float) adjPrevBrImg.opacity;
                            if ("split-top".equals(pLay) || "split-bottom".equals(pLay)) {
                                boolean pArBot = "split-top".equals(pLay);
                                float[] pArRect = pArBot ? new float[]{-1f, -1f, 1f, 0f} : new float[]{-1f, 0f, 1f, 1f};
                                float[] pBrRect = pArBot ? new float[]{-1f, 0f, 1f, 1f} : new float[]{-1f, -1f, 1f, 0f};
                                drawOesQuadEx(progOes, fb, arDec, pArRect, arDrawClip, w, h / 2, splitXBias, splitYBias, 0f, 0f, splitCamSc, false, 1f);
                                drawImgQuad(progImg, fb, prevBrImgTexId, prevBrImgW, prevBrImgH, pBrRect, adjPrevBrImg.clip, w, h / 2, 0.5f, 0.5f, 0f, 0f, 1.05f, pOp);
                            } else if ("split-left".equals(pLay) || "split-right".equals(pLay)) {
                                boolean pArRight = "split-left".equals(pLay);
                                float[] pArRect = pArRight ? new float[]{0f, -1f, 1f, 1f} : new float[]{-1f, -1f, 0f, 1f};
                                float[] pBrRect = pArRight ? new float[]{-1f, -1f, 0f, 1f} : new float[]{0f, -1f, 1f, 1f};
                                drawOesQuadEx(progOes, fb, arDec, pArRect, arDrawClip, w / 2, h, splitXBias, splitYBias, 0f, 0f, splitCamSc, false, 1f);
                                drawImgQuad(progImg, fb, prevBrImgTexId, prevBrImgW, prevBrImgH, pBrRect, adjPrevBrImg.clip, w / 2, h, 0.5f, 0.5f, 0f, 0f, 1.05f, pOp);
                            } else {
                                drawImgQuad(progImg, fb, prevBrImgTexId, prevBrImgW, prevBrImgH, new float[]{-1f, -1f, 1f, 1f}, adjPrevBrImg.clip, w, h, 0.5f, 0.5f, 0f, 0f, 1.05f, pOp);
                            }
                        } else {
                            drawOesQuad(progOes, fb, arDec, applyArPos(new float[]{-1f, -1f, 1f, 1f}, arDrawClip), arDrawClip, w, h, 0.5f, getClipCornerPx(arDrawClip, w, h), 0f, camSc, false, 1f);
                        }

                        // FBO 1: B-Roll scene (steady opacity & position, zero double-speaker ghosting)
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[1]);
                        GLES20.glViewport(0, 0, w, h);
                        GLES20.glClearColor(0f, 0f, 0f, 1f);
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                        boolean drawPipInFbo1 = false;
                        if ("split-top".equals(lay) || "split-bottom".equals(lay)) {
                            boolean arOnBottom = brollDrivesSplit ? "split-top".equals(lay) : "split-bottom".equals(lay);
                            float[] arRect = arOnBottom ? new float[]{-1f, -1f, 1f, 0f} : new float[]{-1f, 0f, 1f, 1f};
                            drawOesQuadEx(progOes, fb, arDec, arRect, arDrawClip, w, h / 2, splitXBias, splitYBias, 0f, 0f, splitCamSc, false, 1f);
                            if (activeBr != null && brDec != null) {
                                float[] brRect = arOnBottom ? new float[]{-1f, 0f, 1f, 1f} : new float[]{-1f, -1f, 1f, 0f};
                                drawOesQuad(progOes, fb, brDec, brRect, activeBr.clip, w, h / 2, 0.5f, 0f, 0f, 1f, false, steadyBrAlpha);
                            } else if (activeBrImg != null && !loadedBrImgPath.isEmpty()) {
                                float[] brRect = arOnBottom ? new float[]{-1f, 0f, 1f, 1f} : new float[]{-1f, -1f, 1f, 0f};
                                drawImgQuad(progImg, fb, brImgTexId, brImgW, brImgH, brRect, activeBrImg.clip, w, h / 2, 0.5f + brImgPanX, 0.5f, 0f, 0f, brImgZoom, steadyBrAlpha);
                            }
                        } else if ("split-left".equals(lay) || "split-right".equals(lay)) {
                            boolean arOnRight = brollDrivesSplit ? "split-left".equals(lay) : "split-right".equals(lay);
                            float[] arRect = arOnRight ? new float[]{0f, -1f, 1f, 1f} : new float[]{-1f, -1f, 0f, 1f};
                            drawOesQuadEx(progOes, fb, arDec, arRect, arDrawClip, w / 2, h, splitXBias, splitYBias, 0f, 0f, splitCamSc, false, 1f);
                            if (activeBr != null && brDec != null) {
                                float[] brRect = arOnRight ? new float[]{-1f, -1f, 0f, 1f} : new float[]{0f, -1f, 1f, 1f};
                                drawOesQuad(progOes, fb, brDec, brRect, activeBr.clip, w / 2, h, 0.5f, 0f, 0f, 1f, false, steadyBrAlpha);
                            } else if (activeBrImg != null && !loadedBrImgPath.isEmpty()) {
                                float[] brRect = arOnRight ? new float[]{-1f, -1f, 0f, 1f} : new float[]{0f, -1f, 1f, 1f};
                                drawImgQuad(progImg, fb, brImgTexId, brImgW, brImgH, brRect, activeBrImg.clip, w / 2, h, 0.5f + brImgPanX, 0.5f, 0f, 0f, brImgZoom, steadyBrAlpha);
                            }
                        } else {
                            if (activeBr != null && brDec != null) {
                                drawOesQuad(progOes, fb, brDec, new float[]{-1f, -1f, 1f, 1f}, activeBr.clip, w, h, 0.5f, 0f, 0f, 1f, false, steadyBrAlpha);
                            } else if (activeBrImg != null && !loadedBrImgPath.isEmpty()) {
                                drawImgQuad(progImg, fb, brImgTexId, brImgW, brImgH, new float[]{-1f, -1f, 1f, 1f}, activeBrImg.clip, w, h, 0.5f + brImgPanX, 0.5f, 0f, 0f, brImgZoom, steadyBrAlpha);
                            }
                            drawPipInFbo1 = !seqPipHandoff;
                        }
                        if (drawPipInFbo1) {
                            double pipRefS = activeBr != null ? activeBr.start : (activeBrImg != null ? activeBrImg.start : -1);
                            double pipRefE = activeBr != null ? activeBr.end : (activeBrImg != null ? activeBrImg.end : -1);
                            ClipSeg pipAr = activeClip;
                            if (pipRefS >= 0 && pipRefE >= pipRefS) {
                                if (outT < pipRefS) pipAr = findClipAt(clips, Math.min(pipRefE, pipRefS + 0.01));
                                else if (outT > pipRefE) pipAr = findClipAt(clips, Math.max(pipRefS, pipRefE - 0.01));
                            }
                            if (pipAr == null) pipAr = activeClip;
                            ClipSeg brC = (activeBr != null) ? activeBr.clip : (activeBrImg != null ? activeBrImg.clip : (activeOv != null ? activeOv.pipClip : null));
                            boolean brWins = brC != null && brC.manualPip && (!(pipAr != null && pipAr.manualPip) || brC.manualPipAt >= pipAr.manualPipAt);
                            boolean isCir = brWins
                                ? (brC.isCircle || "pip-circle".equals(ovArLay))
                                : ((pipAr != null && ("pip-circle".equals(pipAr.layout) || pipAr.isCircle)) || (brC != null && brC.isCircle) || "pip-circle".equals(ovArLay));
                            double rawBoxSc = brWins ? (brC.pipBoxScale > 0 ? brC.pipBoxScale : 1.0)
                                : ((pipAr != null && Math.abs(pipAr.pipBoxScale - 1.0) > 0.01) ? pipAr.pipBoxScale
                                : (brC != null && Math.abs(brC.pipBoxScale - 1.0) > 0.01 ? brC.pipBoxScale : (pipAr != null ? pipAr.scale : 1.0)));
                            float boxSc = (float) Math.max(0.55, Math.min(1.75, rawBoxSc));
                            boolean isLand = w > h;
                            float pipW = w * (isLand ? 0.19f : 0.27f) * boxSc;
                            float maxPipH = h * (isLand ? 0.38f : 0.32f) * boxSc;
                            float pipH = isCir ? pipW : Math.min(maxPipH, isLand ? (pipW * 0.90f) : (pipW * 1.18f));
                            if (isCir) { float d = Math.min(pipW, maxPipH); pipW = d; pipH = d; }
                            float defPx = isLand ? (w - pipW - w * 0.035f) : (w - pipW - w * 0.08f);
                            float defPy = isLand ? (h - pipH - h * 0.06f) : (h * 0.095f);
                            double effPipX = brWins ? (brC.pipX >= 0 ? brC.pipX : (brC.manualPos ? brC.xPct : (pipAr != null && pipAr.pipX >= 0 ? pipAr.pipX : -1.0)))
                                : ((pipAr != null && pipAr.pipX >= 0) ? pipAr.pipX : (brC != null && brC.pipX >= 0 ? brC.pipX : (brC != null && brC.manualPos ? brC.xPct : -1.0)));
                            double effPipY = brWins ? (brC.pipY >= 0 ? brC.pipY : (brC.manualPos ? brC.yPct : (pipAr != null && pipAr.pipY >= 0 ? pipAr.pipY : -1.0)))
                                : ((pipAr != null && pipAr.pipY >= 0) ? pipAr.pipY : (brC != null && brC.pipY >= 0 ? brC.pipY : (brC != null && brC.manualPos ? brC.yPct : -1.0)));
                            float px = effPipX >= 0 ? (float)(effPipX * w - pipW * 0.5f) : defPx;
                            float pyTop = effPipY >= 0 ? (float)(effPipY * h - pipH * 0.5f) : defPy;
                            float glL = (px / w) * 2f - 1f;
                            float glR = ((px + pipW) / w) * 2f - 1f;
                            float glT = 1f - (pyTop / h) * 2f;
                            float glB = 1f - ((pyTop + pipH) / h) * 2f;
                            float cornerPx = isCir ? (pipW * 0.5f) : Math.max(12f, w * 0.028f);
                            float bwRaw = brWins ? ((brC != null && brC.pipBorderWidth >= 0) ? (float) brC.pipBorderWidth : (pipAr != null ? (float) pipAr.pipBorderWidth : 2.5f)) : ((pipAr != null && pipAr.manualPip && pipAr.pipBorderWidth >= 0) ? (float) pipAr.pipBorderWidth : ((brC != null && brC.pipBorderWidth >= 0) ? (float) brC.pipBorderWidth : (pipAr != null ? (float) pipAr.pipBorderWidth : 2.5f)));
                            float borderPx = bwRaw <= 0f ? 0f : Math.max(1.5f, bwRaw * (w / 360f));
                            ClipSeg pipClip = new ClipSeg();
                            if (pipAr != null) {
                                pipClip.opacity = pipAr.opacity > 0 ? pipAr.opacity : 1.0;
                                pipClip.pipInnerX = pipAr.pipInnerX; pipClip.pipInnerY = pipAr.pipInnerY;
                                pipClip.pipInnerZoom = pipAr.pipInnerZoom; pipClip.pipBorderColor = pipAr.pipBorderColor;
                                pipClip.bright = pipAr.bright; pipClip.contrast = pipAr.contrast;
                                pipClip.sat = pipAr.sat; pipClip.warm = pipAr.warm; pipClip.gray = pipAr.gray;
                                pipClip.flipH = pipAr.flipH; pipClip.rotate = pipAr.rotate;
                            } else {
                                pipClip.opacity = 1.0;
                                pipClip.bright = 1; pipClip.contrast = 1; pipClip.sat = 1;
                                pipClip.pipInnerX = 0.5; pipClip.pipInnerY = -1; pipClip.pipInnerZoom = 1; pipClip.pipBorderColor = "#ffffff";
                            }
                            if (brC != null) {
                                if (brWins) {
                                    pipClip.pipInnerZoom = brC.pipInnerZoom;
                                    pipClip.pipInnerX = brC.pipInnerX;
                                    if (brC.pipInnerY >= 0) pipClip.pipInnerY = brC.pipInnerY;
                                    if (brC.pipBorderColor != null && !brC.pipBorderColor.isEmpty()) pipClip.pipBorderColor = brC.pipBorderColor;
                                } else {
                                    if (!(pipAr != null && pipAr.manualPip)) {
                                        if (Math.abs(brC.pipInnerZoom - 1.0) > 0.01 && Math.abs(pipClip.pipInnerZoom - 1.0) <= 0.01) pipClip.pipInnerZoom = brC.pipInnerZoom;
                                        if (Math.abs(brC.pipInnerX - 0.5) > 0.02 && Math.abs(pipClip.pipInnerX - 0.5) <= 0.02) pipClip.pipInnerX = brC.pipInnerX;
                                        if (brC.pipInnerY >= 0 && pipClip.pipInnerY < 0) pipClip.pipInnerY = brC.pipInnerY;
                                        if (brC.pipBorderColor != null && !brC.pipBorderColor.isEmpty()) pipClip.pipBorderColor = brC.pipBorderColor;
                                    }
                                }
                            }
                            drawOesQuad(progOes, fb, arDec, new float[]{glL, glB, glR, glT}, pipClip, (int) pipW, (int) pipH, 0.12f, cornerPx, borderPx, 1.0f, true, 1f);
                        }

                        // Composite Scene A -> Scene B onto encoder framebuffer 0
                        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                        GLES20.glViewport(0, 0, w, h);
                        GLES20.glClearColor(0f, 0f, 0f, 1f);
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                        int texA = isEntering ? fboTexIds[0] : fboTexIds[1];
                        int texB = isEntering ? fboTexIds[1] : fboTexIds[0];
                        float multU = "whip-pan".equals(uTr) ? 2.3f : 2.0f;
                        int glMode = mapGlTransMode(uTr);
                        float uDir = isEntering ? 1f : -1f;
                        if (seqPipHandoff) {
                            float bgU = Math.max(0f, Math.min(1f, isEntering ? (uRaw / 0.65f) : ((uRaw - 0.35f) / 0.65f)));
                            float pipU = Math.max(0f, Math.min(1f, isEntering ? ((uRaw - 0.65f) / 0.35f) : (1f - uRaw / 0.35f)));
                            float bgEase = bgU * bgU * bgU * (bgU * (bgU * 6f - 15f) + 10f);
                            float pipEase = pipU * pipU * pipU * (pipU * (pipU * 6f - 15f) + 10f);
                            drawGlTransQuad(progGlTrans, fb, texA, texB, bgEase, uDir, glMode);
                            if (pipEase >= 0.02f) {
                                double pipRefS = activeBr != null ? activeBr.start : (activeBrImg != null ? activeBrImg.start : -1);
                                double pipRefE = activeBr != null ? activeBr.end : (activeBrImg != null ? activeBrImg.end : -1);
                                ClipSeg pipAr = activeClip;
                                if (pipRefS >= 0 && pipRefE >= pipRefS) {
                                    if (outT < pipRefS) pipAr = findClipAt(clips, Math.min(pipRefE, pipRefS + 0.01));
                                    else if (outT > pipRefE) pipAr = findClipAt(clips, Math.max(pipRefS, pipRefE - 0.01));
                                }
                                if (pipAr == null) pipAr = activeClip;
                                ClipSeg brC = (activeBr != null) ? activeBr.clip : (activeBrImg != null ? activeBrImg.clip : (activeOv != null ? activeOv.pipClip : null));
                                boolean brWins = brC != null && brC.manualPip && (!(pipAr != null && pipAr.manualPip) || brC.manualPipAt >= pipAr.manualPipAt);
                                boolean isCir = brWins ? (brC.isCircle || "pip-circle".equals(ovArLay)) : ((pipAr != null && ("pip-circle".equals(pipAr.layout) || pipAr.isCircle)) || (brC != null && brC.isCircle) || "pip-circle".equals(ovArLay));
                                double rawBoxSc = brWins ? (brC.pipBoxScale > 0 ? brC.pipBoxScale : 1.0)
                                    : ((pipAr != null && Math.abs(pipAr.pipBoxScale - 1.0) > 0.01) ? pipAr.pipBoxScale
                                    : (brC != null && Math.abs(brC.pipBoxScale - 1.0) > 0.01 ? brC.pipBoxScale : (pipAr != null ? pipAr.scale : 1.0)));
                                float pipAnimSc = (float) (0.86 + 0.14 * pipEase);
                                float boxSc = (float) Math.max(0.55, Math.min(1.75, rawBoxSc)) * pipAnimSc;
                                boolean isLand = w > h;
                                float pipW = w * (isLand ? 0.19f : 0.27f) * boxSc;
                                float maxPipH = h * (isLand ? 0.38f : 0.32f) * boxSc;
                                float pipH = isCir ? pipW : Math.min(maxPipH, isLand ? (pipW * 0.90f) : (pipW * 1.18f));
                                if (isCir) { float d = Math.min(pipW, maxPipH); pipW = d; pipH = d; }
                                float defPx = isLand ? (w - pipW - w * 0.035f) : (w - pipW - w * 0.08f);
                                float defPy = isLand ? (h - pipH - h * 0.06f) : (h * 0.095f);
                                double effPipX = brWins ? (brC.pipX >= 0 ? brC.pipX : (brC.manualPos ? brC.xPct : (pipAr != null && pipAr.pipX >= 0 ? pipAr.pipX : -1.0)))
                                    : ((pipAr != null && pipAr.pipX >= 0) ? pipAr.pipX : (brC != null && brC.pipX >= 0 ? brC.pipX : (brC != null && brC.manualPos ? brC.xPct : -1.0)));
                                double effPipY = brWins ? (brC.pipY >= 0 ? brC.pipY : (brC.manualPos ? brC.yPct : (pipAr != null && pipAr.pipY >= 0 ? pipAr.pipY : -1.0)))
                                    : ((pipAr != null && pipAr.pipY >= 0) ? pipAr.pipY : (brC != null && brC.pipY >= 0 ? brC.pipY : (brC != null && brC.manualPos ? brC.yPct : -1.0)));
                                float px = effPipX >= 0 ? (float)(effPipX * w - pipW * 0.5f) : defPx;
                                float pyTop = effPipY >= 0 ? (float)(effPipY * h - pipH * 0.5f) : defPy;
                                float glL = (px / w) * 2f - 1f, glR = ((px + pipW) / w) * 2f - 1f;
                                float glT = 1f - (pyTop / h) * 2f, glB = 1f - ((pyTop + pipH) / h) * 2f;
                                float cornerPx = isCir ? (pipW * 0.5f) : Math.max(12f, w * 0.028f);
                                float bwRaw = brWins ? ((brC != null && brC.pipBorderWidth >= 0) ? (float) brC.pipBorderWidth : (pipAr != null ? (float) pipAr.pipBorderWidth : 2.5f)) : ((pipAr != null && pipAr.manualPip && pipAr.pipBorderWidth >= 0) ? (float) pipAr.pipBorderWidth : ((brC != null && brC.pipBorderWidth >= 0) ? (float) brC.pipBorderWidth : (pipAr != null ? (float) pipAr.pipBorderWidth : 2.5f)));
                                float borderPx = bwRaw <= 0f ? 0f : Math.max(1.5f, bwRaw * (w / 360f));
                                ClipSeg pipClip = new ClipSeg();
                                if (pipAr != null) {
                                    pipClip.opacity = pipAr.opacity > 0 ? pipAr.opacity : 1.0;
                                    pipClip.pipInnerX = pipAr.pipInnerX; pipClip.pipInnerY = pipAr.pipInnerY;
                                    pipClip.pipInnerZoom = pipAr.pipInnerZoom; pipClip.pipBorderColor = pipAr.pipBorderColor;
                                    pipClip.bright = pipAr.bright; pipClip.contrast = pipAr.contrast;
                                    pipClip.sat = pipAr.sat; pipClip.warm = pipAr.warm; pipClip.gray = pipAr.gray;
                                    pipClip.flipH = pipAr.flipH; pipClip.rotate = pipAr.rotate;
                                } else {
                                    pipClip.opacity = 1.0; pipClip.bright = 1; pipClip.contrast = 1; pipClip.sat = 1;
                                    pipClip.pipInnerX = 0.5; pipClip.pipInnerY = -1; pipClip.pipInnerZoom = 1; pipClip.pipBorderColor = "#ffffff";
                                }
                                if (brC != null) {
                                    if (brWins) {
                                        pipClip.pipInnerZoom = brC.pipInnerZoom; pipClip.pipInnerX = brC.pipInnerX;
                                        if (brC.pipInnerY >= 0) pipClip.pipInnerY = brC.pipInnerY;
                                        if (brC.pipBorderColor != null && !brC.pipBorderColor.isEmpty()) pipClip.pipBorderColor = brC.pipBorderColor;
                                    } else {
                                        if (!(pipAr != null && pipAr.manualPip)) {
                                            if (Math.abs(brC.pipInnerZoom - 1.0) > 0.01 && Math.abs(pipClip.pipInnerZoom - 1.0) <= 0.01) pipClip.pipInnerZoom = brC.pipInnerZoom;
                                            if (Math.abs(brC.pipInnerX - 0.5) > 0.02 && Math.abs(pipClip.pipInnerX - 0.5) <= 0.02) pipClip.pipInnerX = brC.pipInnerX;
                                            if (brC.pipInnerY >= 0 && pipClip.pipInnerY < 0) pipClip.pipInnerY = brC.pipInnerY;
                                            if (brC.pipBorderColor != null && !brC.pipBorderColor.isEmpty()) pipClip.pipBorderColor = brC.pipBorderColor;
                                        }
                                    }
                                }
                                drawOesQuad(progOes, fb, arDec, new float[]{glL, glB, glR, glT}, pipClip, (int) pipW, (int) pipH, 0.12f, cornerPx, borderPx, 1.0f, true, pipEase);
                            }
                        } else {
                            drawGlTransQuad(progGlTrans, fb, texA, texB, uEase, uDir, glMode);
                        }
                        if (activeOv != null && !loadedOvPath.isEmpty()) {
                            draw2dOverlay(prog2d, fb, ovTexId);
                        }
                    } else {
                    boolean splitMoving = (activeBr != null && (brAlpha < 0.995f || Math.abs(brDx) > 0.005f || Math.abs(brDy) > 0.005f))
                        || (activeBrImg != null && (brImgAlpha < 0.995f || Math.abs(brImgDx) > 0.005f || Math.abs(brImgDy) > 0.005f))
                        || Math.abs(arTransDx) > 0.005f || Math.abs(arTransDy) > 0.005f || (activeOv != null && activeOv.arTrans);
                    if ("split-top".equals(lay) || "split-bottom".equals(lay)) {
                        if (splitMoving && !inGapSeg) {
                            drawOesQuad(progOes, fb, arDec, new float[]{-1f, -1f, 1f, 1f}, arDrawClip, w, h, splitYBias, 0f, 0f, camSc, false, 1f);
                        }
                        boolean arOnBottom = brollDrivesSplit ? "split-top".equals(lay) : "split-bottom".equals(lay);
                        float[] arRect = arOnBottom ? new float[]{-1f + arTransDx, -1f + arTransDy, 1f + arTransDx, 0f + arTransDy} : new float[]{-1f + arTransDx, 0f + arTransDy, 1f + arTransDx, 1f + arTransDy};
                        if (!inGapSeg) {
                            drawOesQuadEx(progOes, fb, arDec, arRect, arDrawClip, w, h / 2, splitXBias, splitYBias, 0f, 0f, splitCamSc * arTransZoom, false, 1f);
                        } else if (activeClip != null && activeClip.holdFrame && hasFreezeFrame) {
                            draw2dOverlay(prog2d, fb, freezeTexArr[0]);
                        }
                        if (activeBr != null && brDec != null) {
                            float[] brRect = arOnBottom ? new float[]{-1f + brDx, 0f + brDy, 1f + brDx, 1f + brDy} : new float[]{-1f + brDx, -1f + brDy, 1f + brDx, 0f + brDy};
                            drawOesQuad(progOes, fb, brDec, brRect, activeBr.clip, w, h / 2, 0.5f, 0f, 0f, brZoom, false, brAlpha);
                        } else if (activeBrImg != null && !loadedBrImgPath.isEmpty()) {
                            float[] brRect = arOnBottom ? new float[]{-1f + brImgDx, 0f + brImgDy, 1f + brImgDx, 1f + brImgDy} : new float[]{-1f + brImgDx, -1f + brImgDy, 1f + brImgDx, 0f + brImgDy};
                            drawImgQuad(progImg, fb, brImgTexId, brImgW, brImgH, brRect, activeBrImg.clip, w, h / 2, 0.5f + brImgPanX, 0.5f, 0f, 0f, brImgZoom, brImgAlpha);
                        }
                    } else if ("split-left".equals(lay) || "split-right".equals(lay)) {
                        if (splitMoving && !inGapSeg) {
                            drawOesQuad(progOes, fb, arDec, new float[]{-1f, -1f, 1f, 1f}, arDrawClip, w, h, 0.5f, 0f, 0f, camSc, false, 1f);
                        }
                        boolean arOnRight = brollDrivesSplit ? "split-left".equals(lay) : "split-right".equals(lay);
                        float[] arRect = arOnRight ? new float[]{0f + arTransDx, -1f + arTransDy, 1f + arTransDx, 1f + arTransDy} : new float[]{-1f + arTransDx, -1f + arTransDy, 0f + arTransDx, 1f + arTransDy};
                        if (!inGapSeg) {
                            drawOesQuadEx(progOes, fb, arDec, arRect, arDrawClip, w / 2, h, splitXBias, splitYBias, 0f, 0f, splitCamSc * arTransZoom, false, 1f);
                        } else if (activeClip != null && activeClip.holdFrame && hasFreezeFrame) {
                            draw2dOverlay(prog2d, fb, freezeTexArr[0]);
                        }
                        if (activeBr != null && brDec != null) {
                            float[] brRect = arOnRight ? new float[]{-1f + brDx, -1f + brDy, 0f + brDx, 1f + brDy} : new float[]{0f + brDx, -1f + brDy, 1f + brDx, 1f + brDy};
                            drawOesQuad(progOes, fb, brDec, brRect, activeBr.clip, w / 2, h, 0.5f, 0f, 0f, brZoom, false, brAlpha);
                        } else if (activeBrImg != null && !loadedBrImgPath.isEmpty()) {
                            float[] brRect = arOnRight ? new float[]{-1f + brImgDx, -1f + brImgDy, 0f + brImgDx, 1f + brImgDy} : new float[]{0f + brImgDx, -1f + brImgDy, 1f + brImgDx, 1f + brImgDy};
                            drawImgQuad(progImg, fb, brImgTexId, brImgW, brImgH, brRect, activeBrImg.clip, w / 2, h, 0.5f + brImgPanX, 0.5f, 0f, 0f, brImgZoom, brImgAlpha);
                        }
                    } else if (activeBr == null && activeBrImg != null && !loadedBrImgPath.isEmpty() && ("fullscreen".equals(lay) || "pip".equals(lay) || "pip-circle".equals(lay))) {
                        drawImgQuad(progImg, fb, brImgTexId, brImgW, brImgH, new float[]{-1f + brImgDx, -1f + brImgDy, 1f + brImgDx, 1f + brImgDy}, activeBrImg.clip, w, h, 0.5f + brImgPanX, 0.5f, 0f, 0f, brImgZoom, brImgAlpha);
                        drawArPipAfterOv = !inGapSeg;
                    } else if (activeBr != null && brDec != null && ("fullscreen".equals(lay) || "pip".equals(lay) || "pip-circle".equals(lay))) {
                        drawOesQuad(progOes, fb, brDec, new float[]{-1f + brDx, -1f + brDy, 1f + brDx, 1f + brDy}, activeBr.clip, w, h, 0.5f, 0f, 0f, brZoom, false, brAlpha);
                        drawArPipAfterOv = !inGapSeg;
                    } else if (activeBr != null && brDec != null && "card-square".equals(lay)) {
                        if (!inGapSeg) {
                            drawOesQuad(progOes, fb, arDec, applyArPos(new float[]{-1f, -1f, 1f, 1f}, activeClip), activeClip, w, h, 0.5f, getClipCornerPx(activeClip, w, h), 0f, camSc, false, 1f);
                        } else if (activeClip != null && activeClip.holdFrame && hasFreezeFrame) {
                            draw2dOverlay(prog2d, fb, freezeTexArr[0]);
                        }
                        boolean isVertCard = h > w;
                        float cardSc = Math.max(0.4f, Math.min(1.8f, (float) (activeBr.clip != null && activeBr.clip.scale > 0 ? activeBr.clip.scale : 1.0)));
                        float sidePx = (isVertCard ? (w * 0.58f) : (h * 0.44f)) * cardSc;
                        float ndcW = (sidePx / Math.max(1f, (float) w)) * 2f;
                        float ndcH = (sidePx / Math.max(1f, (float) h)) * 2f;
                        float cxPct = activeBr.clip != null && activeBr.clip.xPct >= 0.01 && activeBr.clip.xPct <= 0.99 ? (float) activeBr.clip.xPct : (isVertCard ? 0.50f : 0.76f);
                        float cyPct = activeBr.clip != null && activeBr.clip.yPct >= 0.01 && activeBr.clip.yPct <= 0.99 ? (float) activeBr.clip.yPct : (isVertCard ? 0.68f : 0.50f);
                        float ndcCx = cxPct * 2f - 1f;
                        float ndcCy = 1f - cyPct * 2f;
                        float[] cRect = new float[]{ ndcCx - ndcW * 0.5f, ndcCy - ndcH * 0.5f, ndcCx + ndcW * 0.5f, ndcCy + ndcH * 0.5f };
                        drawOesQuad(progOes, fb, brDec, cRect, activeBr.clip, (int) Math.max(16, sidePx), (int) Math.max(16, sidePx), 0.5f, 12f, 0f, brZoom, false, brAlpha);
                    } else if ("pip-aroll".equals(ovArLay) || (activeClip != null && ("pip".equals(activeClip.layout) || "pip-circle".equals(activeClip.layout)))) {
                        if (!inGapSeg) {
                            drawOesQuad(progOes, fb, arDec, applyArPos(new float[]{-1f, -1f, 1f, 1f}, activeClip), activeClip, w, h, 0.5f, getClipCornerPx(activeClip, w, h), 0f, camSc, false, 1f);
                            drawArPipAfterOv = true;
                        } else if (activeClip != null && activeClip.holdFrame && hasFreezeFrame) {
                            draw2dOverlay(prog2d, fb, freezeTexArr[0]);
                        }
                    } else {
                        float arInDx = 0f, arInDy = 0f, arInSc = 1f, arInAl = 1f;
                        double activeClipOutStart = 0.0;
                        for (ClipSeg cOut : clips) {
                            if (cOut == activeClip) break;
                            activeClipOutStart += cOut.isGap ? Math.max(0.05, cOut.gapDur) : Math.max(0.0, cOut.end - cOut.start) / Math.max(0.25, cOut.speed);
                        }
                        boolean arNearBrollJoin = false;
                        for (BrollImgSeg bi : brollImgs) { if (Math.abs(bi.end - activeClipOutStart) < 0.45 || Math.abs(bi.start - activeClipOutStart) < 0.45) { arNearBrollJoin = true; break; } }
                        if (!arNearBrollJoin) for (BrollVidSeg bv : brollVids) { if (Math.abs(bv.end - activeClipOutStart) < 0.45 || Math.abs(bv.start - activeClipOutStart) < 0.45) { arNearBrollJoin = true; break; } }
                        double arInDur = 0.34;
                        ClipSeg prevArCut = (activeClip != null && !activeClip.isGap && !arNearBrollJoin && activeClip.transition != null && !"cut".equals(activeClip.transition) && (activeClip.end - activeClip.start) >= 1.0 && activeClipOutStart > 0.05)
                            ? findClipAt(clips, Math.max(0.0, activeClipOutStart - 0.04)) : null;
                        if (prevArCut != null && prevArCut.isGap) prevArCut = null;
                        if (prevArCut != null && prevArCut != activeClip && outT >= activeClipOutStart && outT <= activeClipOutStart + arInDur) {
                            double u = Math.max(0.0, Math.min(1.0, (outT - activeClipOutStart) / arInDur));
                            float e = (float)(u * u * u * (u * (u * 6.0 - 15.0) + 10.0));
                            GLES20.glBlendFuncSeparate(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA, GLES20.GL_ZERO, GLES20.GL_ONE);
                            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[0]);
                            GLES20.glViewport(0, 0, w, h);
                            GLES20.glClearColor(0f, 0f, 0f, 1f);
                            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                            drawOesQuad(progOes, fb, arDec, applyArPos(new float[]{-1f, -1f, 1f, 1f}, prevArCut), prevArCut, w, h, 0.5f, getClipCornerPx(prevArCut, w, h), 0f, camSc, false, 1f);
                            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[1]);
                            GLES20.glViewport(0, 0, w, h);
                            GLES20.glClearColor(0f, 0f, 0f, 1f);
                            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                            drawOesQuad(progOes, fb, arDec, applyArPos(new float[]{-1f, -1f, 1f, 1f}, activeClip), activeClip, w, h, 0.5f, getClipCornerPx(activeClip, w, h), 0f, camSc, false, 1f);
                            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                            GLES20.glViewport(0, 0, w, h);
                            GLES20.glClearColor(0f, 0f, 0f, 1f);
                            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                            drawGlTransQuad(progGlTrans, fb, fboTexIds[0], fboTexIds[1], e, 1f, mapGlTransMode(activeClip.transition));
                        } else {
                            if (activeClip != null && !activeClip.isGap && !arNearBrollJoin && activeClip.transition != null && !"cut".equals(activeClip.transition) && (activeClip.end - activeClip.start) >= 1.0) {
                                if (outT >= activeClipOutStart && outT <= activeClipOutStart + arInDur) {
                                    double u = Math.max(0.0, Math.min(1.0, (outT - activeClipOutStart) / arInDur));
                                    float e = (float)(u * u * u * (u * (u * 6.0 - 15.0) + 10.0));
                                    String atr = activeClip.transition;
                                    if ("fade".equals(atr) || "dissolve".equals(atr) || "flash".equals(atr)) arInAl = e;
                                    else if ("slide".equals(atr) || "whip-pan".equals(atr)) arInDx = (1f - e) * 2f;
                                    else if ("slide-left".equals(atr)) arInDx = -(1f - e) * 2f;
                                    else if ("slide-up".equals(atr)) arInDy = -(1f - e) * 2f;
                                    else if ("slide-down".equals(atr)) arInDy = (1f - e) * 2f;
                                    else if ("zoom".equals(atr)) { arInAl = e; arInSc = 0.85f + 0.15f * e; }
                                }
                            }
                            if (inGapSeg) {
                                if (activeClip != null && activeClip.holdFrame && hasFreezeFrame) {
                                    draw2dOverlay(prog2d, fb, freezeTexArr[0]);
                                }
                            } else if (activeClip != null) {
                                float[] baseAr = applyArPos(new float[]{-1f, -1f, 1f, 1f}, activeClip);
                                float[] trAr = new float[]{baseAr[0] + arInDx, baseAr[1] + arInDy, baseAr[2] + arInDx, baseAr[3] + arInDy};
                                drawOesQuad(progOes, fb, arDec, trAr, activeClip, w, h, 0.5f, getClipCornerPx(activeClip, w, h), 0f, camSc * arInSc, false, arInAl);
                            }
                        }
                    }

                    if (activeOv != null && !loadedOvPath.isEmpty()) {
                        draw2dOverlay(prog2d, fb, ovTexId);
                    }
                    if (drawArPipAfterOv && pipAlpha >= 0.02f) {
                        double pipRefS = activeBr != null ? activeBr.start : (activeBrImg != null ? activeBrImg.start : -1);
                        double pipRefE = activeBr != null ? activeBr.end : (activeBrImg != null ? activeBrImg.end : -1);
                        ClipSeg pipAr = activeClip;
                        if (pipRefS >= 0 && pipRefE >= pipRefS) {
                            if (outT < pipRefS) pipAr = findClipAt(clips, Math.min(pipRefE, pipRefS + 0.01));
                            else if (outT > pipRefE) pipAr = findClipAt(clips, Math.max(pipRefS, pipRefE - 0.01));
                        }
                        if (pipAr == null) pipAr = activeClip;
                        ClipSeg brC = (activeBr != null) ? activeBr.clip : (activeBrImg != null ? activeBrImg.clip : (activeOv != null ? activeOv.pipClip : null));
                        boolean brWins = brC != null && brC.manualPip && (!(pipAr != null && pipAr.manualPip) || brC.manualPipAt >= pipAr.manualPipAt);
                        boolean isCir = brWins
                            ? (brC.isCircle || "pip-circle".equals(ovArLay))
                            : ((pipAr != null && ("pip-circle".equals(pipAr.layout) || pipAr.isCircle)) || (brC != null && brC.isCircle) || "pip-circle".equals(ovArLay));
                        double rawBoxSc = brWins ? (brC.pipBoxScale > 0 ? brC.pipBoxScale : 1.0)
                            : ((pipAr != null && Math.abs(pipAr.pipBoxScale - 1.0) > 0.01) ? pipAr.pipBoxScale
                            : (brC != null && Math.abs(brC.pipBoxScale - 1.0) > 0.01 ? brC.pipBoxScale : (pipAr != null ? pipAr.scale : 1.0)));
                        float pipAnimSc = (float) (0.86 + 0.14 * pipAlpha);
                        float boxSc = (float) Math.max(0.55, Math.min(1.75, rawBoxSc)) * pipAnimSc;
                        boolean isLand = w > h;
                        float pipW = w * (isLand ? 0.19f : 0.27f) * boxSc;
                        float maxPipH = h * (isLand ? 0.38f : 0.32f) * boxSc;
                        float pipH = isCir ? pipW : Math.min(maxPipH, isLand ? (pipW * 0.90f) : (pipW * 1.18f));
                        if (isCir) { float d = Math.min(pipW, maxPipH); pipW = d; pipH = d; }
                        float defPx = isLand ? (w - pipW - w * 0.035f) : (w - pipW - w * 0.08f);
                        float defPy = isLand ? (h - pipH - h * 0.06f) : (h * 0.095f);
                        double effPipX = brWins ? (brC.pipX >= 0 ? brC.pipX : (brC.manualPos ? brC.xPct : (pipAr != null && pipAr.pipX >= 0 ? pipAr.pipX : -1.0)))
                            : ((pipAr != null && pipAr.pipX >= 0) ? pipAr.pipX : (brC != null && brC.pipX >= 0 ? brC.pipX : (brC != null && brC.manualPos ? brC.xPct : -1.0)));
                        double effPipY = brWins ? (brC.pipY >= 0 ? brC.pipY : (brC.manualPos ? brC.yPct : (pipAr != null && pipAr.pipY >= 0 ? pipAr.pipY : -1.0)))
                            : ((pipAr != null && pipAr.pipY >= 0) ? pipAr.pipY : (brC != null && brC.pipY >= 0 ? brC.pipY : (brC != null && brC.manualPos ? brC.yPct : -1.0)));
                        float px = effPipX >= 0 ? (float)(effPipX * w - pipW * 0.5f) : defPx;
                        float pyTop = effPipY >= 0 ? (float)(effPipY * h - pipH * 0.5f) : defPy;
                        float pipSlideDx = (activeBr != null) ? brDx : ((activeBrImg != null) ? brImgDx : 0f);
                        float pipSlideDy = (activeBr != null) ? brDy : ((activeBrImg != null) ? brImgDy : 0f);
                        float glL = (px / w) * 2f - 1f + pipSlideDx;
                        float glR = ((px + pipW) / w) * 2f - 1f + pipSlideDx;
                        float glT = 1f - (pyTop / h) * 2f + pipSlideDy;
                        float glB = 1f - ((pyTop + pipH) / h) * 2f + pipSlideDy;
                        float cornerPx = isCir ? (pipW * 0.5f) : Math.max(12f, w * 0.028f);
                        float bwRaw = brWins ? ((brC != null && brC.pipBorderWidth >= 0) ? (float) brC.pipBorderWidth : (pipAr != null ? (float) pipAr.pipBorderWidth : 2.5f)) : ((pipAr != null && pipAr.manualPip && pipAr.pipBorderWidth >= 0) ? (float) pipAr.pipBorderWidth : ((brC != null && brC.pipBorderWidth >= 0) ? (float) brC.pipBorderWidth : (pipAr != null ? (float) pipAr.pipBorderWidth : 2.5f)));
                        float borderPx = bwRaw <= 0f ? 0f : Math.max(1.5f, bwRaw * (w / 360f));
                        ClipSeg pipClip = new ClipSeg();
                        if (pipAr != null) {
                            pipClip.opacity = pipAr.opacity > 0 ? pipAr.opacity : 1.0;
                            pipClip.pipInnerX = pipAr.pipInnerX; pipClip.pipInnerY = pipAr.pipInnerY;
                            pipClip.pipInnerZoom = pipAr.pipInnerZoom; pipClip.pipBorderColor = pipAr.pipBorderColor;
                            pipClip.bright = pipAr.bright; pipClip.contrast = pipAr.contrast;
                            pipClip.sat = pipAr.sat; pipClip.warm = pipAr.warm; pipClip.gray = pipAr.gray;
                            pipClip.flipH = pipAr.flipH; pipClip.rotate = pipAr.rotate;
                        } else {
                            pipClip.opacity = 1.0;
                            pipClip.bright = 1; pipClip.contrast = 1; pipClip.sat = 1;
                            pipClip.pipInnerX = 0.5; pipClip.pipInnerY = -1; pipClip.pipInnerZoom = 1; pipClip.pipBorderColor = "#ffffff";
                        }
                        if (brC != null) {
                            if (brWins) {
                                pipClip.pipInnerZoom = brC.pipInnerZoom;
                                pipClip.pipInnerX = brC.pipInnerX;
                                if (brC.pipInnerY >= 0) pipClip.pipInnerY = brC.pipInnerY;
                                if (brC.pipBorderColor != null && !brC.pipBorderColor.isEmpty()) pipClip.pipBorderColor = brC.pipBorderColor;
                            } else {
                                if (!(pipAr != null && pipAr.manualPip)) {
                                    if (Math.abs(brC.pipInnerZoom - 1.0) > 0.01 && Math.abs(pipClip.pipInnerZoom - 1.0) <= 0.01) pipClip.pipInnerZoom = brC.pipInnerZoom;
                                    if (Math.abs(brC.pipInnerX - 0.5) > 0.02 && Math.abs(pipClip.pipInnerX - 0.5) <= 0.02) pipClip.pipInnerX = brC.pipInnerX;
                                    if (brC.pipInnerY >= 0 && pipClip.pipInnerY < 0) pipClip.pipInnerY = brC.pipInnerY;
                                    if (brC.pipBorderColor != null && !brC.pipBorderColor.isEmpty()) pipClip.pipBorderColor = brC.pipBorderColor;
                                }
                            }
                        }
                        drawOesQuad(progOes, fb, arDec, new float[]{glL, glB, glR, glT}, pipClip, (int) pipW, (int) pipH, 0.12f, cornerPx, borderPx, 1.0f, true, pipAlpha);
                    }
                    }

                    if (topProgBar && totalFrames > 1) {
                        int barH = Math.max(4, h / 220);
                        int barW = Math.max(2, (int) Math.round(w * ((fIdx + 1) / (double) totalFrames)));
                        GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
                        GLES20.glScissor(0, h - barH, w, barH);
                        GLES20.glClearColor(1f, 1f, 1f, 0.18f);
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                        GLES20.glScissor(0, h - barH, barW, barH);
                        GLES20.glClearColor(0.13f, 0.95f, 1f, 1f);
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                        GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
                    }

                    EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, Math.round((fIdx * 1_000_000_000.0) / fps));
                    EGL14.eglSwapBuffers(eglDisplay, eglSurface);

                    // Drain video encoder (with light periodic wait to prevent backpressure drops on long exports)
                    int drainIter = 0;
                    while (true) {
                        long dTimeout = (drainIter == 0 && (fIdx % 16 == 0)) ? 1500L : 0L;
                        drainIter++;
                        int outIdx = vEnc.dequeueOutputBuffer(vInfo, dTimeout);
                        if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            vOutFmt = vEnc.getOutputFormat();
                            vTrack = muxer.addTrack(vOutFmt);
                            if (hasAudio && aOutFmt != null) aTrack = muxer.addTrack(aOutFmt);
                            muxer.start();
                            muxerStarted = true;
                        } else if (outIdx >= 0) {
                            if ((vInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && vInfo.size > 0 && muxerStarted) {
                                ByteBuffer ob = vEnc.getOutputBuffer(outIdx);
                                ob.position(vInfo.offset);
                                ob.limit(vInfo.offset + vInfo.size);
                                while (aTrack >= 0 && hasNextAac && nextAacInfo.presentationTimeUs <= vInfo.presentationTimeUs) {
                                    muxer.writeSampleData(aTrack, ByteBuffer.wrap(nextAacBuf, 0, nextAacInfo.size), nextAacInfo);
                                    if (aacReadIdx < aacTotalPkts && aacDis != null) {
                                        int nSz = aacDis.readInt();
                                        long nPts = aacDis.readLong();
                                        int nFlags = aacDis.readInt();
                                        if (nSz > nextAacBuf.length) nextAacBuf = new byte[nSz];
                                        aacDis.readFully(nextAacBuf, 0, nSz);
                                        nextAacInfo.set(0, nSz, nPts, nFlags);
                                        aacReadIdx++;
                                    } else {
                                        hasNextAac = false;
                                    }
                                }
                                muxer.writeSampleData(vTrack, ob, vInfo);
                            }
                            vEnc.releaseOutputBuffer(outIdx, false);
                        } else {
                            break;
                        }
                    }

                    if (fIdx % 8 == 0 || fIdx == totalFrames - 1) {
                        JSObject prog = new JSObject();
                        prog.put("frame", fIdx + 1);
                        prog.put("total", totalFrames);
                        prog.put("pct", Math.min(99, (int) Math.round(((fIdx + 1) * 100.0) / totalFrames)));
                        notifyListeners("exportProgress", prog);
                    }
                }

                // Signal EOS to video encoder (skip drain if cancelled)
                final boolean runAborted = cancelled || activeRunId.get() != myRunId;
                if (!runAborted) {
                stage[0] = "muxer-finalize";
                vEnc.signalEndOfInputStream();
                boolean vDone = false;
                int eosTryAgain = 0;
                while (!vDone && !cancelled && eosTryAgain < 80) {
                    int outIdx = vEnc.dequeueOutputBuffer(vInfo, 10000);
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        eosTryAgain = 0;
                        if (!muxerStarted) {
                            vOutFmt = vEnc.getOutputFormat();
                            vTrack = muxer.addTrack(vOutFmt);
                            if (hasAudio && aOutFmt != null) aTrack = muxer.addTrack(aOutFmt);
                            muxer.start();
                            muxerStarted = true;
                        }
                    } else if (outIdx >= 0) {
                        eosTryAgain = 0;
                        if ((vInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) vDone = true;
                        if ((vInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && vInfo.size > 0 && muxerStarted) {
                            ByteBuffer ob = vEnc.getOutputBuffer(outIdx);
                            ob.position(vInfo.offset);
                            ob.limit(vInfo.offset + vInfo.size);
                            muxer.writeSampleData(vTrack, ob, vInfo);
                        }
                        vEnc.releaseOutputBuffer(outIdx, false);
                    } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        eosTryAgain++;
                    }
                }

                if (muxerStarted && !cancelled) {
                    while (aTrack >= 0 && hasNextAac && !cancelled) {
                        muxer.writeSampleData(aTrack, ByteBuffer.wrap(nextAacBuf, 0, nextAacInfo.size), nextAacInfo);
                        if (aacReadIdx < aacTotalPkts && aacDis != null) {
                            int nSz = aacDis.readInt();
                            long nPts = aacDis.readLong();
                            int nFlags = aacDis.readInt();
                            if (nSz > nextAacBuf.length) nextAacBuf = new byte[nSz];
                            aacDis.readFully(nextAacBuf, 0, nSz);
                            nextAacInfo.set(0, nSz, nPts, nFlags);
                            aacReadIdx++;
                        } else {
                            hasNextAac = false;
                        }
                    }
                }
                }

                if (cancelled || activeRunId.get() != myRunId) {
                    try { if (outFile.exists()) outFile.delete(); } catch (Exception ignored) {}
                    call.reject("Export cancelled");
                } else {
                    JSObject ret = new JSObject();
                    ret.put("outPath", outPath);
                    ret.put("size", outFile.length());
                    call.resolve(ret);
                }
            } catch (Exception e) {
                call.reject("GpuExport [" + stage[0] + "] failed: " + e.getClass().getSimpleName() + ": " + e.getMessage(), e);
            } finally {
                if (aacDos != null) { try { aacDos.close(); } catch (Exception ignored) {} }
                if (aacDis != null) { try { aacDis.close(); } catch (Exception ignored) {} }
                if (aacTmpFile != null && aacTmpFile.exists()) { try { aacTmpFile.delete(); } catch (Exception ignored) {} }
                if (arPcmTmp != null && arPcmTmp.exists()) { try { arPcmTmp.delete(); } catch (Exception ignored) {} }
                arDec.release();
                if (brDec != null) brDec.release();
                if (ovTexId != 0) { try { GLES20.glDeleteTextures(1, new int[]{ovTexId}, 0); } catch (Exception ignored) {} }
                if (brImgTexId != 0) { try { GLES20.glDeleteTextures(1, new int[]{brImgTexId}, 0); } catch (Exception ignored) {} }
                if (fboTexIds[0] != 0 || fboTexIds[1] != 0) { try { GLES20.glDeleteTextures(2, fboTexIds, 0); } catch (Exception ignored) {} }
                if (fboIds[0] != 0 || fboIds[1] != 0) { try { GLES20.glDeleteFramebuffers(2, fboIds, 0); } catch (Exception ignored) {} }
                if (freezeFboArr[0] != 0) { try { GLES20.glDeleteFramebuffers(1, freezeFboArr, 0); } catch (Exception ignored) {} }
                if (freezeTexArr[0] != 0) { try { GLES20.glDeleteTextures(1, freezeTexArr, 0); } catch (Exception ignored) {} }
                if (vEnc != null) { try { vEnc.stop(); vEnc.release(); } catch (Exception ignored) {} }
                if (aEnc != null) { try { aEnc.stop(); aEnc.release(); } catch (Exception ignored) {} }
                if (muxer != null) { try { muxer.stop(); muxer.release(); } catch (Exception ignored) {} }
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                    if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface);
                    if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext);
                    EGL14.eglTerminate(eglDisplay);
                }
            }
        });
    }

    private float[] applyArPos(float[] rect, ClipSeg clip) {
        if (clip == null || clip.splitInnerX >= 0 || clip.splitInnerY >= 0 || (clip.layout != null && clip.layout.startsWith("split-"))) return rect;
        if (!clip.manualPos && Math.abs(clip.xPct - 0.5) <= 0.06 && Math.abs(clip.yPct - 0.5) <= 0.06) return rect;
        float dx = (float) ((clip.xPct - 0.5) * 2.0);
        float dy = (float) (-(clip.yPct - 0.5) * 2.0);
        return new float[]{rect[0] + dx, rect[1] + dy, rect[2] + dx, rect[3] + dy};
    }

    private float getClipCornerPx(ClipSeg clip, int w, int h) {
        if (clip == null || clip.mask == null) return 0f;
        if ("circle".equals(clip.mask)) return Math.min(w, h) * 0.5f;
        if ("rounded".equals(clip.mask)) return Math.min(w, h) * 0.14f;
        if ("pill".equals(clip.mask)) return Math.min(w, h) * 0.5f;
        return 0f;
    }

    private float[] parseHexRgb(String hex) {
        try {
            String h = (hex == null ? "#ffffff" : hex).replace("#", "");
            int v = (int) Long.parseLong(h, 16);
            return new float[]{((v >> 16) & 255) / 255f, ((v >> 8) & 255) / 255f, (v & 255) / 255f};
        } catch (Exception e) {
            return new float[]{1f, 1f, 1f};
        }
    }

    private void drawOesQuad(int prog, FloatBuffer fb, VideoDecoderHelper dec, float[] rect, ClipSeg clip, int boxW, int boxH, float yBias, float cornerPx, float borderPx, float camSc, boolean isPip, float extraOpacity) {
        drawOesQuadEx(prog, fb, dec, rect, clip, boxW, boxH, 0.5f, yBias, cornerPx, borderPx, camSc, isPip, extraOpacity);
    }

    private void drawOesQuadEx(int prog, FloatBuffer fb, VideoDecoderHelper dec, float[] rect, ClipSeg clip, int boxW, int boxH, float xBiasIn, float yBias, float cornerPx, float borderPx, float camSc, boolean isPip, float extraOpacity) {
        GLES20.glUseProgram(prog);
        fb.position(0);
        int aPos = GLES20.glGetAttribLocation(prog, "aPos");
        int aTex = GLES20.glGetAttribLocation(prog, "aTex");
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, fb);
        fb.position(2);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, fb);

        float vRatio = (float) dec.vidW / Math.max(1, dec.vidH);
        float dRatio = (float) boxW / Math.max(1, boxH);
        float cw = 1f, ch = 1f, cx = 0f, cy = 0f;
        boolean isLandSrcPip = isPip && boxW >= boxH * 0.95f && dec.vidW > dec.vidH;
        float defPipInY = isLandSrcPip ? 0.48f : 0.22f;
        float defPipZoom = isLandSrcPip ? 1.55f : 1.0f;
        float effPipInY = (clip != null && clip.pipInnerY >= 0) ? (float) clip.pipInnerY : defPipInY;
        float xBias = isPip && clip != null ? (float) Math.max(0.0, Math.min(1.0, clip.pipInnerX)) : xBiasIn;
        float effYBias = isPip ? (float) Math.max(0.0, Math.min(1.0, 1.0 - effPipInY)) : (1.0f - yBias);
        if (vRatio > dRatio) { cw = dRatio / vRatio; cx = (1f - cw) * xBias; }
        else if (vRatio < dRatio) { ch = vRatio / dRatio; cy = (1f - ch) * effYBias; }
        float sc = isPip
            ? (clip != null && clip.pipInnerZoom >= 1.0 ? (float) clip.pipInnerZoom : defPipZoom)
            : ((clip != null ? (float) Math.max(1.0, clip.scale) : 1f) * camSc);
        if (sc > 1.001f) {
            float ncw = cw / sc, nch = ch / sc;
            cx += (cw - ncw) * xBias;
            cy += (ch - nch) * effYBias;
            cw = ncw; ch = nch;
        }
        if (clip != null && (clip.cropL > 0 || clip.cropR > 0 || clip.cropT > 0 || clip.cropB > 0)) {
            float cl = (float)(clip.cropL / 100.0), cr = (float)(clip.cropR / 100.0);
            float ct = (float)(clip.cropT / 100.0), cb = (float)(clip.cropB / 100.0);
            cx += cw * cl; cy += ch * cb;
            cw = Math.max(0.02f, cw * (1f - cl - cr));
            ch = Math.max(0.02f, ch * (1f - ct - cb));
        }

        float[] bRgb = parseHexRgb(clip != null ? clip.pipBorderColor : "#ffffff");
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "uSTMatrix"), 1, false, dec.stMatrix, 0);
        GLES20.glUniform4f(GLES20.glGetUniformLocation(prog, "uRect"), rect[0], rect[1], rect[2], rect[3]);
        GLES20.glUniform4f(GLES20.glGetUniformLocation(prog, "uCrop"), cx, cy, cw, ch);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uFlipH"), (clip != null && clip.flipH) ? 1f : 0f);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uRotRad"), clip != null ? (float) Math.toRadians(clip.rotate) : 0f);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uBright"), clip != null ? (float) clip.bright : 1f);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uContrast"), clip != null ? (float) clip.contrast : 1f);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uSat"), clip != null ? (float) clip.sat : 1f);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uGray"), clip != null ? (float) clip.gray : 0f);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uWarm"), clip != null ? (float) clip.warm : 0f);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uOpacity"), (clip != null ? (float) clip.opacity : 1f) * extraOpacity);
        GLES20.glUniform2f(GLES20.glGetUniformLocation(prog, "uBoxPx"), (float) Math.max(2, boxW), (float) Math.max(2, boxH));
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uCornerPx"), cornerPx);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uBorderPx"), borderPx);
        GLES20.glUniform3f(GLES20.glGetUniformLocation(prog, "uBorderClr"), bRgb[0], bRgb[1], bRgb[2]);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, dec.texId);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTex"), 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    private void drawImgQuad(int prog, FloatBuffer fb, int texId, int imgW, int imgH, float[] rect, ClipSeg clip, int boxW, int boxH, float xBias, float yBias, float cornerPx, float borderPx, float camSc, float extraOpacity) {
        GLES20.glUseProgram(prog);
        fb.position(0);
        int aPos = GLES20.glGetAttribLocation(prog, "aPos");
        int aTex = GLES20.glGetAttribLocation(prog, "aTex");
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, fb);
        fb.position(2);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, fb);

        float vRatio = (float) Math.max(1, imgW) / Math.max(1, imgH);
        float dRatio = (float) Math.max(1, boxW) / Math.max(1, boxH);
        float cw = 1f, ch = 1f, cx = 0f, cy = 0f;
        float xb = Math.max(0f, Math.min(1f, xBias));
        float yb = Math.max(0f, Math.min(1f, yBias));
        if (vRatio > dRatio) { cw = dRatio / vRatio; cx = (1f - cw) * xb; }
        else if (vRatio < dRatio) { ch = vRatio / dRatio; cy = (1f - ch) * yb; }
        float sc = (clip != null ? (float) Math.max(1.0, clip.scale) : 1f) * camSc;
        if (sc > 1.001f) {
            float ncw = cw / sc, nch = ch / sc;
            cx += (cw - ncw) * xb;
            cy += (ch - nch) * yb;
            cw = ncw; ch = nch;
        }
        if (clip != null && (clip.cropL > 0 || clip.cropR > 0 || clip.cropT > 0 || clip.cropB > 0)) {
            float cl = (float)(clip.cropL / 100.0), cr = (float)(clip.cropR / 100.0);
            float ct = (float)(clip.cropT / 100.0), cb = (float)(clip.cropB / 100.0);
            cx += cw * cl; cy += ch * cb;
            cw = Math.max(0.02f, cw * (1f - cl - cr));
            ch = Math.max(0.02f, ch * (1f - ct - cb));
        }

        float[] bRgb = parseHexRgb(clip != null ? clip.pipBorderColor : "#ffffff");
        GLES20.glUniform4f(GLES20.glGetUniformLocation(prog, "uRect"), rect[0], rect[1], rect[2], rect[3]);
        GLES20.glUniform4f(GLES20.glGetUniformLocation(prog, "uCrop"), cx, cy, cw, ch);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uFlipH"), (clip != null && clip.flipH) ? 1f : 0f);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uRotRad"), clip != null ? (float) Math.toRadians(clip.rotate) : 0f);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uBright"), clip != null ? (float) clip.bright : 1f);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uContrast"), clip != null ? (float) clip.contrast : 1f);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uSat"), clip != null ? (float) clip.sat : 1f);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uGray"), clip != null ? (float) clip.gray : 0f);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uWarm"), clip != null ? (float) clip.warm : 0f);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uOpacity"), (clip != null ? (float) clip.opacity : 1f) * extraOpacity);
        GLES20.glUniform2f(GLES20.glGetUniformLocation(prog, "uBoxPx"), (float) Math.max(2, boxW), (float) Math.max(2, boxH));
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uCornerPx"), cornerPx);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uBorderPx"), borderPx);
        GLES20.glUniform3f(GLES20.glGetUniformLocation(prog, "uBorderClr"), bRgb[0], bRgb[1], bRgb[2]);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTex"), 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    private void draw2dOverlay(int prog, FloatBuffer fb, int texId) {
        GLES20.glUseProgram(prog);
        fb.position(0);
        int aPos = GLES20.glGetAttribLocation(prog, "aPos");
        int aTex = GLES20.glGetAttribLocation(prog, "aTex");
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, fb);
        fb.position(2);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, fb);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTex"), 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    private void drawTransQuad(int prog, FloatBuffer fb, int texId, float[] rect, float alpha) {
        GLES20.glUseProgram(prog);
        fb.position(0);
        int aPos = GLES20.glGetAttribLocation(prog, "aPos");
        int aTex = GLES20.glGetAttribLocation(prog, "aTex");
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, fb);
        fb.position(2);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, fb);
        GLES20.glUniform4f(GLES20.glGetUniformLocation(prog, "uRect"), rect[0], rect[1], rect[2], rect[3]);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uAlpha"), alpha);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTex"), 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    private int mapGlTransMode(String tr) {
        if (tr == null) return 0;
        switch (tr) {
            case "slide":
            case "slide-right": return 1;
            case "whip-pan": return 2;
            case "slide-left": return 3;
            case "slide-up": return 4;
            case "slide-down": return 5;
            case "zoom":
            case "zoom-in": return 6;
            case "spin-zoom": return 7;
            case "iris-circle": return 8;
            case "curtain": return 9;
            case "paper-roll": return 10;
            case "film-roll": return 11;
            case "paper-cut": return 12;
            case "glitch": return 13;
            case "blur-in": return 14;
            case "flash":
            case "light-leak": return 15;
            case "bw-fade": return 16;
            default: return 0;
        }
    }

    private void drawGlTransQuad(int prog, FloatBuffer fb, int texA, int texB, float progress, float dir, int mode) {
        GLES20.glUseProgram(prog);
        fb.position(0);
        int aPos = GLES20.glGetAttribLocation(prog, "aPos");
        int aTex = GLES20.glGetAttribLocation(prog, "aTex");
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, fb);
        fb.position(2);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, fb);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texA);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTexA"), 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texB);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTexB"), 1);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uProg"), progress);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uDir"), dir);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uMode"), mode);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
    }

    private int buildProgram(String vsSrc, String fsSrc) {
        int vs = GLES20.glCreateShader(GLES20.GL_VERTEX_SHADER);
        GLES20.glShaderSource(vs, vsSrc); GLES20.glCompileShader(vs);
        int fs = GLES20.glCreateShader(GLES20.GL_FRAGMENT_SHADER);
        GLES20.glShaderSource(fs, fsSrc); GLES20.glCompileShader(fs);
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, vs); GLES20.glAttachShader(p, fs); GLES20.glLinkProgram(p);
        return p;
    }

    private List<ClipSeg> parseClips(String js) throws Exception {
        JSONArray arr = new JSONArray(js);
        List<ClipSeg> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            ClipSeg c = new ClipSeg();
            c.start = o.optDouble("start", 0); c.end = o.optDouble("end", 1);
            c.speed = o.optDouble("speed", 1); c.volume = o.optDouble("volume", 1.0); c.scale = o.optDouble("scale", 1);
            c.opacity = o.optDouble("opacity", 1); c.bright = o.optDouble("bright", 1);
            c.contrast = o.optDouble("contrast", 1); c.sat = o.optDouble("sat", 1);
            c.warm = o.optDouble("warm", 0); c.gray = o.optDouble("gray", 0);
            c.layout = o.optString("layout", "auto");
            c.mask = o.optString("mask", "none");
            c.transition = o.optString("transition", "cut");
            c.xPct = o.optDouble("xPct", 0.5); c.yPct = o.optDouble("yPct", 0.5);
            c.splitInnerX = o.optDouble("splitInnerX", -1.0); c.splitInnerY = o.optDouble("splitInnerY", -1.0);
            c.splitInnerZoom = o.optDouble("splitInnerZoom", 1.0);
            c.manualPos = o.optBoolean("manualPos", false);
            c.manualPip = o.optBoolean("manualPip", false);
            c.manualPipAt = o.optLong("manualPipAt", 0L);
            c.isGap = o.optBoolean("isGap", false);
            c.gapDur = Math.max(0.0, o.optDouble("gapDur", 0.0));
            c.holdFrame = o.optBoolean("holdFrame", false);
            c.pipX = o.optDouble("pipX", -1.0); c.pipY = o.optDouble("pipY", -1.0);
            c.pipBoxScale = o.optDouble("pipBoxScale", 1.0);
            c.pipInnerZoom = o.optDouble("pipInnerZoom", 1.0);
            c.pipInnerX = o.optDouble("pipInnerX", 0.5); c.pipInnerY = o.optDouble("pipInnerY", -1.0);
            c.pipBorderColor = o.optString("pipBorderColor", "#ffffff");
            c.pipBorderWidth = o.optDouble("pipBorderWidth", 2.5);
            c.cropT = o.optDouble("cropT", 0); c.cropB = o.optDouble("cropB", 0);
            c.cropL = o.optDouble("cropL", 0); c.cropR = o.optDouble("cropR", 0);
            c.flipH = o.optBoolean("flipH", false); c.rotate = o.optDouble("rotate", 0);
            c.isCircle = o.optBoolean("isCircle", false);
            out.add(c);
        }
        return out;
    }

    private List<CamSeg> parseCams(String js) throws Exception {
        JSONArray arr = new JSONArray(js);
        List<CamSeg> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            CamSeg cm = new CamSeg();
            cm.start = o.optDouble("start", 0); cm.end = o.optDouble("end", 0);
            cm.intensity = o.optDouble("intensity", 1.12);
            cm.effect = o.optString("effect", "push-in");
            out.add(cm);
        }
        return out;
    }

    private float getCameraScaleAt(List<CamSeg> cams, double t) {
        for (CamSeg c : cams) {
            if (t >= c.start && t <= c.end) {
                double dur = Math.max(0.05, c.end - c.start);
                double p = Math.max(0.0, Math.min(1.0, (t - c.start) / dur));
                double smoothP = p * p * (3.0 - 2.0 * p);
                double maxSc = Math.max(1.0, Math.min(1.35, c.intensity));
                if ("static".equals(c.effect)) return 1.0f;
                if ("punch-in".equals(c.effect)) {
                    double inT = Math.min(0.38, dur * 0.45);
                    double ease = inT > 0.0 ? Math.min(1.0, (t - c.start) / inT) : 1.0;
                    double tailT = Math.min(0.24, dur * 0.25);
                    double rem = Math.max(0.0, c.end - t);
                    double tail = (tailT > 0.0 && rem < tailT) ? (rem / tailT) * (rem / tailT) * (3.0 - 2.0 * (rem / tailT)) : 1.0;
                    return (float) (1.0 + (maxSc - 1.0) * (1.0 - Math.pow(1.0 - ease, 4)) * tail);
                }
                if ("punch-out".equals(c.effect)) {
                    double outSc = maxSc > 1.02 ? maxSc : 1.12;
                    double inT = Math.min(0.42, dur * 0.55);
                    double ease = inT > 0.0 ? Math.min(1.0, (t - c.start) / inT) : 1.0;
                    return (float) (outSc - (outSc - 1.0) * (1.0 - Math.pow(1.0 - ease, 4)));
                }
                if ("pull-out".equals(c.effect) || "zoom-out".equals(c.effect)) {
                    double outSc = maxSc > 1.02 ? maxSc : 1.12;
                    return (float) (outSc - (outSc - 1.0) * smoothP);
                }
                return (float) (1.0 + (maxSc - 1.0) * smoothP);
            }
        }
        return 1.0f;
    }

    private List<OverlaySeg> parseOverlays(String js) throws Exception {
        JSONArray arr = new JSONArray(js);
        List<OverlaySeg> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            OverlaySeg ov = new OverlaySeg();
            ov.start = o.optDouble("start", 0); ov.end = o.optDouble("end", 0);
            ov.path = o.optString("path", "");
            ov.arLayout = o.optString("arLayout", "auto");
            ov.arDx = o.optDouble("arDx", 0.0);
            ov.arDy = o.optDouble("arDy", 0.0);
            ov.arZoom = o.optDouble("arZoom", 1.0);
            ov.arTrans = o.optBoolean("arTrans", false);
            ov.pipAlpha = o.optDouble("pipAlpha", 1.0);
            JSONObject po = o.optJSONObject("pipClip");
            if (po != null) {
                ClipSeg pc = new ClipSeg();
                pc.pipBoxScale = po.optDouble("pipBoxScale", 1.0);
                pc.pipInnerZoom = po.optDouble("pipInnerZoom", 1.0);
                pc.pipInnerX = po.optDouble("pipInnerX", 0.5);
                pc.pipInnerY = po.optDouble("pipInnerY", -1.0);
                pc.pipX = po.optDouble("pipX", -1.0);
                pc.pipY = po.optDouble("pipY", -1.0);
                pc.xPct = po.optDouble("xPct", 0.5);
                pc.yPct = po.optDouble("yPct", 0.5);
                pc.manualPos = po.optBoolean("manualPos", false);
                pc.manualPip = po.optBoolean("manualPip", false);
                pc.manualPipAt = po.optLong("manualPipAt", 0L);
                pc.pipBorderColor = po.optString("pipBorderColor", "");
                pc.pipBorderWidth = po.optDouble("pipBorderWidth", -1.0);
                pc.isCircle = po.optBoolean("isCircle", false);
                ov.pipClip = pc;
            }
            out.add(ov);
        }
        return out;
    }

    private List<BrollVidSeg> parseBrollVids(String js) throws Exception {
        JSONArray arr = new JSONArray(js);
        List<BrollVidSeg> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            BrollVidSeg b = new BrollVidSeg();
            b.start = o.optDouble("start", 0); b.end = o.optDouble("end", 0);
            b.speed = o.optDouble("speed", 1); b.inPoint = o.optDouble("inPoint", 0);
            b.path = o.optString("path", ""); b.layout = o.optString("layout", "fullscreen");
            b.transition = o.optString("transition", "fade"); b.opacity = o.optDouble("opacity", 1.0);
            b.fit = o.optString("fit", "cover");
            ClipSeg c = new ClipSeg();
            c.scale = o.optDouble("scale", 1.0); c.opacity = b.opacity;
            c.bright = o.optDouble("bright", 1.0); c.contrast = o.optDouble("contrast", 1.0);
            c.sat = o.optDouble("sat", 1.0); c.warm = o.optDouble("warm", 0.0); c.gray = o.optDouble("gray", 0.0);
            c.xPct = o.optDouble("xPct", 0.5); c.yPct = o.optDouble("yPct", 0.5);
            c.manualPos = o.optBoolean("manualPos", false);
            c.manualPip = o.optBoolean("manualPip", false);
            c.manualPipAt = o.optLong("manualPipAt", 0L);
            c.splitInnerX = o.optDouble("splitInnerX", -1.0); c.splitInnerY = o.optDouble("splitInnerY", -1.0);
            c.splitInnerZoom = o.optDouble("splitInnerZoom", 1.0);
            c.pipX = o.optDouble("pipX", -1.0); c.pipY = o.optDouble("pipY", -1.0);
            c.pipBoxScale = o.optDouble("pipBoxScale", 1.0); c.pipInnerZoom = o.optDouble("pipInnerZoom", 1.0);
            c.pipInnerX = o.optDouble("pipInnerX", 0.5); c.pipInnerY = o.optDouble("pipInnerY", -1.0);
            c.pipBorderColor = o.optString("pipBorderColor", ""); c.pipBorderWidth = o.optDouble("pipBorderWidth", -1.0);
            c.cropT = o.optDouble("cropT", 0); c.cropB = o.optDouble("cropB", 0);
            c.cropL = o.optDouble("cropL", 0); c.cropR = o.optDouble("cropR", 0);
            c.flipH = o.optBoolean("flipH", false); c.rotate = o.optDouble("rotate", 0);
            c.isCircle = o.optBoolean("isCircle", false);
            b.clip = c;
            out.add(b);
        }
        return out;
    }

    private ClipSeg findClipAt(List<ClipSeg> clips, double outT) {
        double acc = 0;
        for (ClipSeg c : clips) {
            double d = c.isGap ? Math.max(0.05, c.gapDur) : (c.end - c.start) / Math.max(0.25, c.speed);
            if (outT <= acc + d) return c;
            acc += d;
        }
        return clips.isEmpty() ? null : clips.get(clips.size() - 1);
    }

    private double mapOutToSrc(List<ClipSeg> clips, double outT) {
        double acc = 0;
        double lastSrcEnd = 0.0;
        for (ClipSeg c : clips) {
            if (c.isGap) {
                double d = Math.max(0.05, c.gapDur);
                if (outT <= acc + d) return Math.max(0.0, lastSrcEnd - 0.005);
                acc += d;
                continue;
            }
            double spd = Math.max(0.25, c.speed);
            double d = (c.end - c.start) / spd;
            if (outT <= acc + d) return Math.min(c.end - 0.005, c.start + (outT - acc) * spd);
            acc += d;
            lastSrcEnd = c.end;
        }
        if (clips.isEmpty()) return outT;
        return Math.max(0.0, lastSrcEnd - 0.005);
    }

    private List<BrollImgSeg> parseBrollImgs(String js) throws Exception {
        JSONArray arr = new JSONArray(js);
        List<BrollImgSeg> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            BrollImgSeg b = new BrollImgSeg();
            b.start = o.optDouble("start", 0); b.end = o.optDouble("end", 1);
            b.opacity = o.optDouble("opacity", 1);
            b.path = o.optString("path", "");
            b.layout = o.optString("layout", "fullscreen");
            b.transition = o.optString("transition", "fade");
            b.motion = o.optString("motion", "zoom-in");
            ClipSeg c = new ClipSeg();
            c.scale = o.optDouble("scale", 1);
            c.opacity = b.opacity;
            c.bright = o.optDouble("bright", 1); c.contrast = o.optDouble("contrast", 1);
            c.sat = o.optDouble("sat", 1); c.warm = o.optDouble("warm", 0); c.gray = o.optDouble("gray", 0);
            c.cropT = o.optDouble("cropT", 0); c.cropB = o.optDouble("cropB", 0);
            c.cropL = o.optDouble("cropL", 0); c.cropR = o.optDouble("cropR", 0);
            c.flipH = o.optBoolean("flipH", false); c.rotate = o.optDouble("rotate", 0);
            c.pipBoxScale = o.optDouble("pipBoxScale", 1.0);
            c.pipInnerZoom = o.optDouble("pipInnerZoom", 1.0);
            c.pipInnerX = o.optDouble("pipInnerX", 0.5); c.pipInnerY = o.optDouble("pipInnerY", -1.0);
            c.pipBorderColor = o.optString("pipBorderColor", "#ffffff");
            c.pipBorderWidth = o.optDouble("pipBorderWidth", 2.5);
            c.xPct = o.optDouble("xPct", 0.5); c.yPct = o.optDouble("yPct", 0.5);
            c.manualPos = o.optBoolean("manualPos", false);
            c.manualPip = o.optBoolean("manualPip", false);
            c.manualPipAt = o.optLong("manualPipAt", 0L);
            c.splitInnerX = o.optDouble("splitInnerX", -1.0); c.splitInnerY = o.optDouble("splitInnerY", -1.0);
            c.splitInnerZoom = o.optDouble("splitInnerZoom", 1.0);
            c.pipX = o.optDouble("pipX", -1.0); c.pipY = o.optDouble("pipY", -1.0);
            c.isCircle = o.optBoolean("isCircle", false);
            b.clip = c;
            out.add(b);
        }
        return out;
    }

    private BrollImgSeg findBrollImgAt(List<BrollImgSeg> list, double t) {
        BrollImgSeg inside = null;
        for (BrollImgSeg b : list) {
            if (t >= b.start && t <= b.end) { inside = b; break; }
        }
        if (inside != null) {
            for (BrollImgSeg next : list) {
                if (next == inside) continue;
                double hNext = ("cut".equals(next.transition) || (next.end - next.start) < 1.0) ? 0.0 : Math.min(0.34, (next.end - next.start) * 0.28);
                if (hNext > 0.01 && Math.abs(inside.end - next.start) < 0.14 && (inside.end - inside.start) >= 1.0 && t >= next.start - hNext && t < next.start) {
                    return next;
                }
            }
            return inside;
        }
        for (BrollImgSeg b : list) {
            double h = ("cut".equals(b.transition) || (b.end - b.start) < 1.0) ? 0.0 : Math.min(0.34, (b.end - b.start) * 0.28);
            if (t >= b.start - h && t <= b.end + h) return b;
        }
        return null;
    }

    private OverlaySeg findOverlayAt(List<OverlaySeg> list, double t) {
        for (OverlaySeg o : list) if (t >= o.start - 0.002 && t <= o.end + 0.002) return o;
        return null;
    }

    private BrollVidSeg findBrollVidAt(List<BrollVidSeg> list, double t) {
        BrollVidSeg inside = null;
        for (BrollVidSeg b : list) {
            if (t >= b.start && t <= b.end) { inside = b; break; }
        }
        if (inside != null) {
            for (BrollVidSeg next : list) {
                if (next == inside) continue;
                double hNext = ("cut".equals(next.transition) || (next.end - next.start) < 1.0) ? 0.0 : Math.min(0.34, (next.end - next.start) * 0.28);
                if (hNext > 0.01 && Math.abs(inside.end - next.start) < 0.14 && (inside.end - inside.start) >= 1.0 && t >= next.start - hNext && t < next.start) {
                    return next;
                }
            }
            return inside;
        }
        for (BrollVidSeg b : list) {
            double h = ("cut".equals(b.transition) || (b.end - b.start) < 1.0) ? 0.0 : Math.min(0.34, (b.end - b.start) * 0.28);
            if (t >= b.start - h && t <= b.end + h) return b;
        }
        return null;
    }

    @PluginMethod
    public void saveToGallery(PluginCall call) {
        String rawSrc = call.getString("srcPath");
        String reqName = call.getString("fileName", "executor_" + System.currentTimeMillis() + ".mp4");
        if (rawSrc == null || rawSrc.isEmpty()) {
            call.reject("Missing srcPath");
            return;
        }
        final String safeName = reqName.replaceAll("[^a-zA-Z0-9._-]", "_");
        executor.execute(() -> {
            try {
                String cleanPath = rawSrc.startsWith("file://") ? Uri.parse(rawSrc).getPath() : rawSrc;
                File srcFile = new File(cleanPath);
                if (!srcFile.exists() || srcFile.length() == 0) {
                    call.reject("Export file missing or empty");
                    return;
                }
                android.content.Context ctx = getContext();
                String displayPath = "Movies/ExecutorPro/" + safeName;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentResolver resolver = ctx.getContentResolver();
                    long nowMs = System.currentTimeMillis();
                    long nowSec = nowMs / 1000L;
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Video.Media.DISPLAY_NAME, safeName);
                    cv.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                    cv.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ExecutorPro");
                    cv.put(MediaStore.Video.Media.DATE_ADDED, nowSec);
                    cv.put(MediaStore.Video.Media.DATE_MODIFIED, nowSec);
                    cv.put(MediaStore.Video.Media.DATE_TAKEN, nowMs);
                    cv.put(MediaStore.Video.Media.IS_PENDING, 1);
                    Uri col = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
                    Uri itemUri = resolver.insert(col, cv);
                    if (itemUri == null) throw new RuntimeException("MediaStore insert returned null");
                    try (InputStream in = new FileInputStream(srcFile);
                         OutputStream out = resolver.openOutputStream(itemUri)) {
                        if (out == null) throw new RuntimeException("Unable to open MediaStore OutputStream");
                        byte[] buf = new byte[262144];
                        int n;
                        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                        out.flush();
                    }
                    ContentValues doneCv = new ContentValues();
                    doneCv.put(MediaStore.Video.Media.IS_PENDING, 0);
                    resolver.update(itemUri, doneCv, null, null);
                    JSObject ret = new JSObject();
                    ret.put("saved", true);
                    ret.put("uri", itemUri.toString());
                    ret.put("displayPath", displayPath);
                    call.resolve(ret);
                } else {
                    File moviesDir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "ExecutorPro");
                    if (!moviesDir.exists()) moviesDir.mkdirs();
                    File dest = new File(moviesDir, safeName);
                    try (InputStream in = new FileInputStream(srcFile);
                         OutputStream out = new FileOutputStream(dest)) {
                        byte[] buf = new byte[262144];
                        int n;
                        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                        out.flush();
                    }
                    MediaScannerConnection.scanFile(ctx, new String[]{ dest.getAbsolutePath() }, new String[]{ "video/mp4" }, null);
                    JSObject ret = new JSObject();
                    ret.put("saved", true);
                    ret.put("uri", Uri.fromFile(dest).toString());
                    ret.put("displayPath", displayPath);
                    call.resolve(ret);
                }
            } catch (Exception e) {
                call.reject("saveToGallery failed: " + e.getMessage());
            }
        });
    }


    @PluginMethod
    public void extractVoicePeaks(PluginCall call) {
        final String arollPath = call.getString("arollPath");
        if (arollPath == null || arollPath.isEmpty()) {
            call.reject("Missing arollPath");
            return;
        }
        new Thread(() -> {
            MediaExtractor ex = null;
            MediaCodec dec = null;
            try {
                ex = new MediaExtractor();
                Context ctx = getContext();
                if (arollPath.startsWith("content://") || arollPath.startsWith("file://")) {
                    ex.setDataSource(ctx, Uri.parse(arollPath), null);
                } else {
                    ex.setDataSource(arollPath);
                }
                int aIdx = -1;
                MediaFormat aFmt = null;
                for (int i = 0; i < ex.getTrackCount(); i++) {
                    MediaFormat fmt = ex.getTrackFormat(i);
                    String mime = fmt.getString(MediaFormat.KEY_MIME);
                    if (mime != null && mime.startsWith("audio/")) {
                        aIdx = i;
                        aFmt = fmt;
                        break;
                    }
                }
                if (aIdx < 0 || aFmt == null) {
                    JSObject emptyRes = new JSObject();
                    emptyRes.put("winSec", 0.05);
                    emptyRes.put("rms", new JSArray());
                    emptyRes.put("onThresh", 0.015);
                    emptyRes.put("offThresh", 0.010);
                    emptyRes.put("peakMax", 0.25);
                    call.resolve(emptyRes);
                    return;
                }
                ex.selectTrack(aIdx);
                String mime = aFmt.getString(MediaFormat.KEY_MIME);
                int srcSr = aFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? aFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
                int srcCh = aFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? aFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
                dec = MediaCodec.createDecoderByType(mime);
                dec.configure(aFmt, null, null, 0);
                dec.start();

                int winSamples = Math.max(128, (int) Math.round(srcSr * 0.05));
                double winSum = 0.0;
                int winCnt = 0;
                List<Double> rmsList = new ArrayList<>();
                List<Double> activeVals = new ArrayList<>();
                double peakMax = 0.01;

                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                boolean inDone = false, outDone = false;
                while (!outDone) {
                    if (!inDone) {
                        int inIdx = dec.dequeueInputBuffer(5000);
                        if (inIdx >= 0) {
                            ByteBuffer ib = dec.getInputBuffer(inIdx);
                            int sz = ex.readSampleData(ib, 0);
                            long ptsUs = ex.getSampleTime();
                            if (sz < 0) {
                                dec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inDone = true;
                            } else {
                                dec.queueInputBuffer(inIdx, 0, sz, ptsUs, 0);
                                ex.advance();
                            }
                        }
                    }
                    int outIdx = dec.dequeueOutputBuffer(info, 5000);
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat of = dec.getOutputFormat();
                        if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            srcSr = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                            winSamples = Math.max(128, (int) Math.round(srcSr * 0.05));
                        }
                        if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            srcCh = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                        }
                    } else if (outIdx >= 0) {
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true;
                        if (info.size > 0) {
                            ByteBuffer ob = dec.getOutputBuffer(outIdx);
                            ob.order(ByteOrder.LITTLE_ENDIAN);
                            int frameBytes = Math.max(2, srcCh * 2);
                            int nFrames = info.size / frameBytes;
                            for (int fi = 0; fi < nFrames; fi += 8) {
                                short s = ob.getShort(info.offset + fi * frameBytes);
                                double v = s / 32768.0;
                                winSum += v * v;
                                winCnt += 8;
                                if (winCnt >= winSamples) {
                                    double rms = Math.sqrt(winSum / Math.max(1, winCnt / 8));
                                    rmsList.add(rms);
                                    if (rms > 0.005) activeVals.add(rms);
                                    if (rms > peakMax) peakMax = rms;
                                    winSum = 0.0;
                                    winCnt = 0;
                                }
                            }
                        }
                        dec.releaseOutputBuffer(outIdx, false);
                    }
                }
                if (winCnt > 0) {
                    double rms = Math.sqrt(winSum / Math.max(1, winCnt / 8));
                    rmsList.add(rms);
                    if (rms > 0.005) activeVals.add(rms);
                    if (rms > peakMax) peakMax = rms;
                }
                double speechRef = 0.08;
                if (!activeVals.isEmpty()) {
                    java.util.Collections.sort(activeVals);
                    speechRef = activeVals.get(Math.min(activeVals.size() - 1, (int) Math.floor(activeVals.size() * 0.70)));
                }
                double onThresh = Math.max(0.008, Math.min(0.025, speechRef * 0.24));
                double offThresh = onThresh * 0.65;
                JSArray arr = new JSArray();
                for (double r : rmsList) arr.put(Math.round(r * 10000.0) / 10000.0);
                JSObject res = new JSObject();
                res.put("winSec", 0.05);
                res.put("rms", arr);
                res.put("onThresh", onThresh);
                res.put("offThresh", offThresh);
                res.put("peakMax", peakMax);
                call.resolve(res);
            } catch (Exception e) {
                call.reject("extractVoicePeaks failed: " + e.getMessage(), e);
            } finally {
                if (dec != null) { try { dec.stop(); dec.release(); } catch (Exception ignored) {} }
                if (ex != null) { try { ex.release(); } catch (Exception ignored) {} }
            }
        }).start();
    }

    private File extractArollPcm(Context ctx, String arollPath, List<ClipSeg> clips, double voiceVol, int targetSr) {
        MediaExtractor ex = null;
        MediaCodec dec = null;
        File tmpFile = null;
        BufferedOutputStream bos = null;
        try {
            ex = new MediaExtractor();
            if (arollPath.startsWith("content://") || arollPath.startsWith("file://")) {
                ex.setDataSource(ctx, Uri.parse(arollPath), null);
            } else {
                ex.setDataSource(arollPath);
            }
            int aIdx = -1;
            MediaFormat aFmt = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat fmt = ex.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    aIdx = i;
                    aFmt = fmt;
                    break;
                }
            }
            if (aIdx < 0 || aFmt == null) return null;
            ex.selectTrack(aIdx);
            String mime = aFmt.getString(MediaFormat.KEY_MIME);
            int srcSr = aFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? aFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : targetSr;
            int srcCh = aFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? aFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
            dec = MediaCodec.createDecoderByType(mime);
            dec.configure(aFmt, null, null, 0);
            dec.start();

            tmpFile = File.createTempFile("gpu_aroll_pcm_", ".tmp", ctx.getCacheDir());
            bos = new BufferedOutputStream(new FileOutputStream(tmpFile), 65536);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            byte[] outPair = new byte[4];

            byte[] zeroBuf = new byte[4096];
            // Merge contiguous identical-speed/volume non-gap clips so audio extracts in a single continuous pass (zero seek/flush drift)
            List<ClipSeg> audioClips = new ArrayList<>();
            for (ClipSeg rawC : clips) {
                if (!rawC.isGap && !audioClips.isEmpty()) {
                    ClipSeg prevC = audioClips.get(audioClips.size() - 1);
                    if (!prevC.isGap
                            && Math.abs(rawC.start - prevC.end) <= 0.04
                            && Math.abs(rawC.speed - prevC.speed) < 0.001
                            && Math.abs(rawC.volume - prevC.volume) < 0.001) {
                        ClipSeg mergedC = new ClipSeg();
                        mergedC.start = prevC.start;
                        mergedC.end = Math.max(prevC.end, rawC.end);
                        mergedC.speed = prevC.speed;
                        mergedC.volume = prevC.volume;
                        mergedC.isGap = false;
                        audioClips.set(audioClips.size() - 1, mergedC);
                        continue;
                    }
                }
                audioClips.add(rawC);
            }
            for (ClipSeg c : audioClips) {
                if (cancelled) break;
                if (c.isGap) {
                    long silenceBytes = Math.round(Math.max(0.05, c.gapDur) * (double) targetSr) * 4L;
                    while (silenceBytes > 0 && !cancelled) {
                        int chunk = (int) Math.min(zeroBuf.length, silenceBytes);
                        bos.write(zeroBuf, 0, chunk);
                        silenceBytes -= chunk;
                    }
                    continue;
                }
                double cStart = Math.max(0, c.start);
                double cEnd = Math.max(cStart, c.end);
                if (cEnd - cStart <= 0.02) continue;
                double spd = Math.max(0.25, Math.min(3.0, c.speed > 0 ? c.speed : 1.0));
                double gain = Math.max(0.0, Math.min(3.0, c.volume * voiceVol));

                ex.seekTo((long) (cStart * 1_000_000.0), MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                dec.flush();
                boolean inDone = false, outDone = false;
                double srcPos = 0.0;
                double stride = spd * (double) srcSr / (double) targetSr;

                while (!outDone && !cancelled) {
                    if (!inDone) {
                        int inIdx = dec.dequeueInputBuffer(5000);
                        if (inIdx >= 0) {
                            ByteBuffer ib = dec.getInputBuffer(inIdx);
                            int sz = ex.readSampleData(ib, 0);
                            long ptsUs = ex.getSampleTime();
                            if (sz < 0 || ptsUs > (long) ((cEnd + 0.15) * 1_000_000.0)) {
                                dec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inDone = true;
                            } else {
                                dec.queueInputBuffer(inIdx, 0, sz, ptsUs, 0);
                                ex.advance();
                            }
                        }
                    }
                    int outIdx = dec.dequeueOutputBuffer(info, 5000);
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat of = dec.getOutputFormat();
                        if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            srcSr = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                            stride = spd * (double) srcSr / (double) targetSr;
                        }
                        if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            srcCh = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                        }
                    } else if (outIdx >= 0) {
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true;
                        if (info.size > 0) {
                            double bufStartSec = info.presentationTimeUs / 1_000_000.0;
                            int frameBytes = Math.max(2, srcCh * 2);
                            int nFrames = info.size / frameBytes;
                            double bufEndSec = bufStartSec + (nFrames / (double) Math.max(1, srcSr));
                            if (bufEndSec >= cStart && bufStartSec <= cEnd) {
                                ByteBuffer ob = dec.getOutputBuffer(outIdx);
                                ob.position(info.offset);
                                ob.order(ByteOrder.LITTLE_ENDIAN);
                                int firstF = bufStartSec < cStart ? Math.max(0, (int) Math.floor((cStart - bufStartSec) * srcSr)) : 0;
                                int lastF = bufEndSec > cEnd ? Math.min(nFrames, (int) Math.ceil((cEnd - bufStartSec) * srcSr)) : nFrames;
                                if (srcPos < firstF) srcPos = firstF;
                                int maxSafeOff = Math.min(ob.limit(), info.offset + info.size) - (srcCh >= 2 ? 4 : 2);
                                while (srcPos < lastF && !cancelled) {
                                    int fIdx = (int) srcPos;
                                    int byteOff = info.offset + fIdx * frameBytes;
                                    if (byteOff < info.offset || byteOff > maxSafeOff) break;
                                    short l = ob.getShort(byteOff);
                                    short r = (srcCh >= 2) ? ob.getShort(byteOff + 2) : l;
                                    int lv = (int) Math.round(l * gain);
                                    int rv = (int) Math.round(r * gain);
                                    if (lv > 32767) lv = 32767; else if (lv < -32768) lv = -32768;
                                    if (rv > 32767) rv = 32767; else if (rv < -32768) rv = -32768;
                                    outPair[0] = (byte) (lv & 0xFF);
                                    outPair[1] = (byte) ((lv >> 8) & 0xFF);
                                    outPair[2] = (byte) (rv & 0xFF);
                                    outPair[3] = (byte) ((rv >> 8) & 0xFF);
                                    bos.write(outPair);
                                    srcPos += stride;
                                }
                                srcPos -= nFrames;
                                if (srcPos < 0) srcPos = 0;
                            }
                            if (bufStartSec > cEnd + 0.05) outDone = true;
                        }
                        dec.releaseOutputBuffer(outIdx, false);
                    }
                }
            }
            bos.flush();
            return tmpFile;
        } catch (Exception e) {
            android.util.Log.e("GpuExport", "extractArollPcm failed: " + e.getMessage(), e);
            if (tmpFile != null && tmpFile.exists()) { try { tmpFile.delete(); } catch (Exception ignored) {} }
            return null;
        } finally {
            if (bos != null) { try { bos.close(); } catch (Exception ignored) {} }
            if (dec != null) { try { dec.stop(); dec.release(); } catch (Exception ignored) {} }
            if (ex != null) { try { ex.release(); } catch (Exception ignored) {} }
        }
    }


    /**
     * Zero-reencode stream-copy splitter for Gemini Free Tier upload parts (default <= 295s / 4:55).
     * Never modifies the original video; writes lightweight gemini_part_N.mp4 files to cache.
     */
    @PluginMethod
    public void splitVideoForUpload(PluginCall call) {
        final String videoUriStr = call.getString("videoUri", call.getString("inputPath", ""));
        final double maxPartSec = Math.max(30.0, call.getDouble("maxPartSec", 295.0));
        if (videoUriStr == null || videoUriStr.trim().isEmpty()) {
            call.reject("Missing videoUri");
            return;
        }
        new Thread(() -> {
            MediaMetadataRetriever mmr = null;
            try {
                Context ctx = getContext();
                Uri srcUri = Uri.parse(videoUriStr);
                boolean isContent = "content".equalsIgnoreCase(srcUri.getScheme());
                String cleanPath = videoUriStr.startsWith("file://") ? srcUri.getPath() : videoUriStr;

                mmr = new MediaMetadataRetriever();
                if (isContent) mmr.setDataSource(ctx, srcUri);
                else mmr.setDataSource(cleanPath);
                String durStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                String rotStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
                long totalUs = (durStr != null ? Long.parseLong(durStr) : 0L) * 1000L;
                int rotDeg = rotStr != null ? Integer.parseInt(rotStr) : 0;
                if (totalUs <= 0L) {
                    call.reject("Unable to read video duration");
                    return;
                }

                long maxPartUs = (long) (maxPartSec * 1_000_000.0);
                JSArray partsArr = new JSArray();
                java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(1024 * 1024);
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

                int partIdx = 0;
                long cursorUs = 0L;
                while (cursorUs < totalUs - 100_000L) {
                    long partEndUs = Math.min(totalUs, cursorUs + maxPartUs);
                    java.io.File outFile = new java.io.File(ctx.getCacheDir(), "gemini_part_" + (partIdx + 1) + ".mp4");
                    if (outFile.exists()) { try { outFile.delete(); } catch (Exception ignored) {} }

                    MediaExtractor vEx = new MediaExtractor();
                    MediaExtractor aEx = new MediaExtractor();
                    MediaMuxer muxer = null;
                    try {
                        if (isContent) {
                            vEx.setDataSource(ctx, srcUri, null);
                            aEx.setDataSource(ctx, srcUri, null);
                        } else {
                            vEx.setDataSource(cleanPath);
                            aEx.setDataSource(cleanPath);
                        }
                        int vSrcTrack = -1, aSrcTrack = -1;
                        for (int ti = 0; ti < vEx.getTrackCount(); ti++) {
                            MediaFormat fmt = vEx.getTrackFormat(ti);
                            String mime = fmt.getString(MediaFormat.KEY_MIME);
                            if (mime != null && mime.startsWith("video/") && vSrcTrack < 0) vSrcTrack = ti;
                            else if (mime != null && mime.startsWith("audio/") && aSrcTrack < 0) aSrcTrack = ti;
                        }
                        if (vSrcTrack < 0) {
                            call.reject("No video track found");
                            return;
                        }

                        muxer = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                        if (rotDeg != 0) muxer.setOrientationHint(rotDeg);
                        int vMuxTrack = muxer.addTrack(vEx.getTrackFormat(vSrcTrack));
                        int aMuxTrack = aSrcTrack >= 0 ? muxer.addTrack(aEx.getTrackFormat(aSrcTrack)) : -1;
                        muxer.start();

                        vEx.selectTrack(vSrcTrack);
                        vEx.seekTo(cursorUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                        long actualStartUs = vEx.getSampleTime();
                        if (actualStartUs < 0) actualStartUs = cursorUs;
                        long actualEndUs = actualStartUs;

                        while (true) {
                            buf.clear();
                            int sz = vEx.readSampleData(buf, 0);
                            if (sz < 0) break;
                            long sampleTime = vEx.getSampleTime();
                            if (sampleTime > partEndUs && (vEx.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0) break;
                            if (sampleTime > partEndUs + 2_000_000L) break;
                            info.offset = 0;
                            info.size = sz;
                            info.presentationTimeUs = Math.max(0L, sampleTime - actualStartUs);
                            int sFlags = vEx.getSampleFlags();
                            info.flags = ((sFlags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0) ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                            muxer.writeSampleData(vMuxTrack, buf, info);
                            if (sampleTime > actualEndUs) actualEndUs = sampleTime;
                            vEx.advance();
                        }

                        if (aMuxTrack >= 0 && aSrcTrack >= 0) {
                            aEx.selectTrack(aSrcTrack);
                            aEx.seekTo(actualStartUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                            while (true) {
                                buf.clear();
                                int sz = aEx.readSampleData(buf, 0);
                                if (sz < 0) break;
                                long sampleTime = aEx.getSampleTime();
                                if (sampleTime < actualStartUs - 20_000L) { aEx.advance(); continue; }
                                if (sampleTime > actualEndUs + 50_000L) break;
                                info.offset = 0;
                                info.size = sz;
                                info.presentationTimeUs = Math.max(0L, sampleTime - actualStartUs);
                                info.flags = 0;
                                muxer.writeSampleData(aMuxTrack, buf, info);
                                aEx.advance();
                            }
                        }

                        muxer.stop();
                        muxer.release();
                        muxer = null;

                        // Immediately publish split part to Recent Gallery (scoped storage safe, no permission popup)
                        String galleryUriStr = Uri.fromFile(outFile).toString();
                        long partSizeBytes = outFile.length();
                        try {
                            long nowMs = System.currentTimeMillis();
                            long nowSec = nowMs / 1000L;
                            String dispName = "ExecutorSplit_Part" + (partIdx + 1) + "_" + nowMs + ".mp4";
                            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                                ContentResolver resolver = ctx.getContentResolver();
                                ContentValues cv = new ContentValues();
                                cv.put(MediaStore.Video.Media.DISPLAY_NAME, dispName);
                                cv.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                                cv.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ExecutorPro/SplitParts");
                                cv.put(MediaStore.Video.Media.DATE_ADDED, nowSec);
                                cv.put(MediaStore.Video.Media.DATE_MODIFIED, nowSec);
                                cv.put(MediaStore.Video.Media.DATE_TAKEN, nowMs);
                                cv.put(MediaStore.Video.Media.IS_PENDING, 1);
                                Uri col = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
                                Uri itemUri = resolver.insert(col, cv);
                                if (itemUri != null) {
                                    try (java.io.InputStream is = new java.io.FileInputStream(outFile);
                                         java.io.OutputStream os = resolver.openOutputStream(itemUri)) {
                                        if (os != null) {
                                            byte[] cp = new byte[65536];
                                            int n;
                                            while ((n = is.read(cp)) > 0) os.write(cp, 0, n);
                                            os.flush();
                                        }
                                    }
                                    ContentValues doneCv = new ContentValues();
                                    doneCv.put(MediaStore.Video.Media.IS_PENDING, 0);
                                    resolver.update(itemUri, doneCv, null, null);
                                    galleryUriStr = itemUri.toString();
                                    try { outFile.delete(); } catch (Exception ignored) {}
                                }
                            } else {
                                java.io.File pubDir = new java.io.File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "ExecutorPro/SplitParts");
                                if (!pubDir.exists()) pubDir.mkdirs();
                                java.io.File pubFile = new java.io.File(pubDir, dispName);
                                try (java.io.InputStream is = new java.io.FileInputStream(outFile);
                                     java.io.OutputStream os = new java.io.FileOutputStream(pubFile)) {
                                    byte[] cp = new byte[65536];
                                    int n;
                                    while ((n = is.read(cp)) > 0) os.write(cp, 0, n);
                                    os.flush();
                                }
                                android.media.MediaScannerConnection.scanFile(ctx, new String[]{pubFile.getAbsolutePath()}, new String[]{"video/mp4"}, null);
                                galleryUriStr = Uri.fromFile(pubFile).toString();
                                try { outFile.delete(); } catch (Exception ignored) {}
                            }
                        } catch (Exception gEx) {
                            android.util.Log.e("GpuExport", "splitPart gallery publish failed: " + gEx.getMessage(), gEx);
                        }

                        JSObject pObj = new JSObject();
                        pObj.put("index", partIdx + 1);
                        pObj.put("startSec", Math.round((actualStartUs / 1000.0)) / 1000.0);
                        pObj.put("endSec", Math.round((Math.min(totalUs, actualEndUs) / 1000.0)) / 1000.0);
                        pObj.put("path", outFile.getAbsolutePath());
                        pObj.put("uri", galleryUriStr);
                        pObj.put("galleryUri", galleryUriStr);
                        pObj.put("sizeBytes", partSizeBytes);
                        partsArr.put(pObj);

                        if (actualEndUs <= cursorUs + 100_000L) break;
                        cursorUs = actualEndUs;
                        partIdx++;
                    } finally {
                        if (muxer != null) { try { muxer.stop(); } catch (Exception ignored) {} try { muxer.release(); } catch (Exception ignored) {} }
                        try { vEx.release(); } catch (Exception ignored) {}
                        try { aEx.release(); } catch (Exception ignored) {}
                    }
                }

                JSObject res = new JSObject();
                res.put("parts", partsArr);
                res.put("totalDurationSec", totalUs / 1_000_000.0);
                call.resolve(res);
            } catch (Exception e) {
                call.reject("Split failed: " + e.getMessage());
            } finally {
                if (mmr != null) { try { mmr.release(); } catch (Exception ignored) {} }
            }
        }).start();
    }

}