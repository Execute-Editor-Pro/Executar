package com.executor.videostudio;

import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.view.Surface;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

@CapacitorPlugin(name = "FastMedia")
public class FastMediaPlugin extends Plugin {

    private MediaExtractor extractor;
    private MediaCodec codec;
    private Surface surface;
    private SurfaceTexture surfaceTexture;
    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private int texId = 0;
    private int glProgram = 0;
    private int outW = 720;
    private int outH = 1280;
    private ByteBuffer pixelBuf;
    private Bitmap frameBitmap;
    private ServerSocket serverSocket;
    private Thread serverThread;
    private volatile boolean running = false;
    private boolean inputDone = false;
    private boolean outputDone = false;
    private long lastPtsUs = -1;
    private final Object decodeLock = new Object();
    private final Object frameSync = new Object();
    private boolean frameAvailable = false;

    private static final float[] QUAD = {
        -1f, -1f, 0f, 1f,
         1f, -1f, 1f, 1f,
        -1f,  1f, 0f, 0f,
         1f,  1f, 1f, 0f
    };

    private static final String VS =
        "attribute vec2 aPos;\n" +
        "attribute vec2 aTex;\n" +
        "varying vec2 vTex;\n" +
        "void main() {\n" +
        "  gl_Position = vec4(aPos, 0.0, 1.0);\n" +
        "  vTex = aTex;\n" +
        "}";

    private static final String FS =
        "#extension GL_OES_EGL_image_external : require\n" +
        "precision mediump float;\n" +
        "varying vec2 vTex;\n" +
        "uniform samplerExternalOES uTex;\n" +
        "void main() {\n" +
        "  gl_FragColor = texture2D(uTex, vTex);\n" +
        "}";

    @PluginMethod
    public void open(PluginCall call) {
        String path = call.getString("path");
        int maxW = call.getInt("width", 720);
        int maxH = call.getInt("height", 1280);
        if (path == null || path.isEmpty()) {
            call.reject("Missing video path");
            return;
        }
        synchronized (decodeLock) {
            releaseInternal();
            try {
                outW = Math.max(2, maxW & ~1);
                outH = Math.max(2, maxH & ~1);
                initEgl(outW, outH);
                extractor = new MediaExtractor();
                if (path.startsWith("content://") || path.startsWith("file://")) {
                    extractor.setDataSource(getContext(), Uri.parse(path), null);
                } else {
                    extractor.setDataSource(path);
                }
                int trackIdx = -1;
                MediaFormat format = null;
                for (int i = 0; i < extractor.getTrackCount(); i++) {
                    MediaFormat f = extractor.getTrackFormat(i);
                    String mime = f.getString(MediaFormat.KEY_MIME);
                    if (mime != null && mime.startsWith("video/")) {
                        trackIdx = i;
                        format = f;
                        break;
                    }
                }
                if (trackIdx < 0 || format == null) {
                    throw new RuntimeException("No video track found");
                }
                extractor.selectTrack(trackIdx);
                String mime = format.getString(MediaFormat.KEY_MIME);
                codec = MediaCodec.createDecoderByType(mime);
                codec.configure(format, surface, null, 0);
                codec.start();
                inputDone = false;
                outputDone = false;
                lastPtsUs = -1;
                pixelBuf = ByteBuffer.allocateDirect(outW * outH * 4).order(ByteOrder.nativeOrder());
                frameBitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
                startHttpServer();

                JSObject res = new JSObject();
                res.put("port", serverSocket.getLocalPort());
                res.put("width", outW);
                res.put("height", outH);
                call.resolve(res);
            } catch (Exception e) {
                releaseInternal();
                call.reject("FastMedia open failed: " + e.getMessage(), e);
            }
        }
    }

    @PluginMethod
    public void close(PluginCall call) {
        synchronized (decodeLock) {
            releaseInternal();
        }
        call.resolve();
    }

    private void startHttpServer() throws Exception {
        serverSocket = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        running = true;
        serverThread = new Thread(() -> {
            while (running && serverSocket != null && !serverSocket.isClosed()) {
                try (Socket sock = serverSocket.accept()) {
                    BufferedReader br = new BufferedReader(new InputStreamReader(sock.getInputStream()));
                    String reqLine = br.readLine();
                    if (reqLine == null) continue;
                    String line;
                    while ((line = br.readLine()) != null && !line.isEmpty()) {}

                    double sec = 0.0;
                    int qIdx = reqLine.indexOf("t=");
                    if (qIdx >= 0) {
                        int endIdx = reqLine.indexOf(' ', qIdx);
                        String num = endIdx > qIdx ? reqLine.substring(qIdx + 2, endIdx) : reqLine.substring(qIdx + 2);
                        int amp = num.indexOf('&');
                        if (amp >= 0) num = num.substring(0, amp);
                        try {
                            sec = Double.parseDouble(num);
                        } catch (Exception ignored) {}
                    }

                    byte[] jpeg = decodeFrameAt((long) (sec * 1_000_000.0));
                    OutputStream os = sock.getOutputStream();
                    if (jpeg != null) {
                        String hdr = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: image/jpeg\r\n" +
                            "Content-Length: " + jpeg.length + "\r\n" +
                            "Access-Control-Allow-Origin: *\r\n" +
                            "Cache-Control: no-store\r\n\r\n";
                        os.write(hdr.getBytes("UTF-8"));
                        os.write(jpeg);
                    } else {
                        String hdr = "HTTP/1.1 204 No Content\r\n" +
                            "Access-Control-Allow-Origin: *\r\n" +
                            "Cache-Control: no-store\r\n\r\n";
                        os.write(hdr.getBytes("UTF-8"));
                    }
                    os.flush();
                } catch (Exception ignored) {}
            }
        }, "FastMediaServer");
        serverThread.start();
    }

    private byte[] decodeFrameAt(long targetUs) {
        synchronized (decodeLock) {
            if (codec == null || extractor == null || frameBitmap == null) return null;
            try {
                if (lastPtsUs >= 0 && targetUs < lastPtsUs - 200_000L) {
                    extractor.seekTo(Math.max(0L, targetUs), MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                    codec.flush();
                    inputDone = false;
                    outputDone = false;
                    lastPtsUs = -1;
                }

                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                boolean rendered = false;
                int loops = 0;
                long startNs = System.nanoTime();

                while (!outputDone && loops < 250) {
                    loops++;
                    if ((System.nanoTime() - startNs) > 1_500_000_000L) {
                        break;
                    }

                    if (!inputDone) {
                        int inIdx = codec.dequeueInputBuffer(5000);
                        if (inIdx >= 0) {
                            ByteBuffer buf = codec.getInputBuffer(inIdx);
                            int sz = extractor.readSampleData(buf, 0);
                            if (sz < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                long pts = extractor.getSampleTime();
                                codec.queueInputBuffer(inIdx, 0, sz, pts, 0);
                                extractor.advance();
                            }
                        }
                    }

                    int outIdx = codec.dequeueOutputBuffer(info, 10000);
                    if (outIdx >= 0) {
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true;
                        }
                        boolean wantRender = info.size > 0 && (info.presentationTimeUs >= targetUs - 8000L || outputDone);
                        if (wantRender) {
                            synchronized (frameSync) {
                                frameAvailable = false;
                            }
                            codec.releaseOutputBuffer(outIdx, true);
                            lastPtsUs = info.presentationTimeUs;
                            waitForFrame();
                            drawAndReadPixels();
                            rendered = true;
                            break;
                        } else {
                            codec.releaseOutputBuffer(outIdx, false);
                            lastPtsUs = info.presentationTimeUs;
                        }
                    }
                }

                if (!rendered || frameBitmap == null) {
                    return null;
                }

                ByteArrayOutputStream baos = new ByteArrayOutputStream(65536);
                frameBitmap.compress(Bitmap.CompressFormat.JPEG, 90, baos);
                return baos.toByteArray();
            } catch (Exception e) {
                return null;
            }
        }
    }

    private void waitForFrame() {
        synchronized (frameSync) {
            long deadline = System.currentTimeMillis() + 300;
            while (!frameAvailable && System.currentTimeMillis() < deadline) {
                try {
                    frameSync.wait(50);
                } catch (InterruptedException ignored) {
                    break;
                }
            }
        }
        surfaceTexture.updateTexImage();
    }

    private void drawAndReadPixels() {
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext);
        GLES20.glViewport(0, 0, outW, outH);
        GLES20.glUseProgram(glProgram);
        FloatBuffer fb = ByteBuffer.allocateDirect(QUAD.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        fb.put(QUAD).position(0);
        int aPos = GLES20.glGetAttribLocation(glProgram, "aPos");
        int aTex = GLES20.glGetAttribLocation(glProgram, "aTex");
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, fb);
        fb.position(2);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, fb);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(glProgram, "uTex"), 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        pixelBuf.rewind();
        GLES20.glReadPixels(0, 0, outW, outH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixelBuf);
        pixelBuf.rewind();
        frameBitmap.copyPixelsFromBuffer(pixelBuf);
    }

    private void initEgl(int w, int h) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] ver = new int[2];
        EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1);
        int[] cfgAttr = {
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE
        };
        EGLConfig[] cfgs = new EGLConfig[1];
        int[] num = new int[1];
        EGL14.eglChooseConfig(eglDisplay, cfgAttr, 0, cfgs, 0, 1, num, 0);
        int[] ctxAttr = { EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE };
        eglContext = EGL14.eglCreateContext(eglDisplay, cfgs[0], EGL14.EGL_NO_CONTEXT, ctxAttr, 0);
        int[] surfAttr = { EGL14.EGL_WIDTH, w, EGL14.EGL_HEIGHT, h, EGL14.EGL_NONE };
        eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, cfgs[0], surfAttr, 0);
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext);

        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        texId = tex[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        int vs = loadShader(GLES20.GL_VERTEX_SHADER, VS);
        int fs = loadShader(GLES20.GL_FRAGMENT_SHADER, FS);
        glProgram = GLES20.glCreateProgram();
        GLES20.glAttachShader(glProgram, vs);
        GLES20.glAttachShader(glProgram, fs);
        GLES20.glLinkProgram(glProgram);

        surfaceTexture = new SurfaceTexture(texId);
        surfaceTexture.setOnFrameAvailableListener(st -> {
            synchronized (frameSync) {
                frameAvailable = true;
                frameSync.notifyAll();
            }
        });
        surface = new Surface(surfaceTexture);
    }

    private int loadShader(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        return s;
    }

    private void releaseInternal() {
        running = false;
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (Exception ignored) {}
            serverSocket = null;
        }
        if (codec != null) {
            try { codec.stop(); codec.release(); } catch (Exception ignored) {}
            codec = null;
        }
        if (extractor != null) {
            try { extractor.release(); } catch (Exception ignored) {}
            extractor = null;
        }
        if (surface != null) {
            try { surface.release(); } catch (Exception ignored) {}
            surface = null;
        }
        if (surfaceTexture != null) {
            try { surfaceTexture.release(); } catch (Exception ignored) {}
            surfaceTexture = null;
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface);
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext);
            EGL14.eglTerminate(eglDisplay);
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY;
        eglContext = EGL14.EGL_NO_CONTEXT;
        eglSurface = EGL14.EGL_NO_SURFACE;
        frameBitmap = null;
        pixelBuf = null;
    }

    @Override
    protected void handleOnDestroy() {
        synchronized (decodeLock) {
            releaseInternal();
        }
    }
}
