package com.termux.hdrstudio;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Decoder surface -> GL tone mapping -> encoder surface.
 * The EGL window surface is the encoder input, so the picture is written
 * straight into the hardware encoder.
 */
final class GlRenderer {
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    private EGLDisplay display;
    private EGLContext context;
    private EGLSurface window;
    private SurfaceTexture texture;
    private Surface inputSurface;

    private int program;
    private int uTexMatrix, uMode, uStrength, uHlg, uOutHlg, uTex, aPos;
    private FloatBuffer quad;
    private int texId;
    private int texW, texH;
    private boolean photo;

    private final float[] texMatrix = new float[16];
    private final float[] uvRot = new float[16];
    private final float[] texCombined = new float[16];
    private final Object frameLock = new Object();
    private boolean frameAvailable;

    private static final String VERT = ""
            + "attribute vec2 aPos;\n"

            + "uniform mat4 uTexMatrix;\n"
            + "varying vec2 vTex;\n"
            + "void main() {\n"
            + "  gl_Position = vec4(aPos, 0.0, 1.0);\n"
            + "  vTex = (uTexMatrix * vec4(aPos * 0.5 + 0.5, 0.0, 1.0)).xy;\n"
            + "}\n";

    private static final String FRAG = ""
            + "#extension GL_OES_EGL_image_external : require\n"
            + "precision highp float;\n"
            + "uniform samplerExternalOES uTex;\n"
            + "uniform float uMode;\n"       // 0 = SDR->HDR, 1 = HDR->SDR
            + "uniform float uStrength;\n"
            + "uniform float uHlg;\n"       // 1 = source is HLG, 0 = PQ
            + "uniform float uOutHlg;\n"    // 1 = write HLG, 0 = write PQ
            + "varying vec2 vTex;\n"
            + "float pqOetf(float nits) {\n"
            + "  float y = clamp(nits / 10000.0, 0.0, 1.0);\n"
            + "  float p = pow(y, 0.1593017578125);\n"
            + "  return pow((0.8359375 + 18.8515625 * p) / (1.0 + 18.6875 * p), 78.84375);\n"
            + "}\n"
            + "float pqEotf(float e) {\n"
            + "  float p = pow(clamp(e, 0.0, 1.0), 1.0 / 78.84375);\n"
            + "  float num = max(p - 0.8359375, 0.0);\n"
            + "  float den = 18.8515625 - 18.6875 * p;\n"
            + "  return 10000.0 * pow(num / max(den, 1e-6), 1.0 / 0.1593017578125);\n"
            + "}\n"
            + "vec3 hlgEotf(vec3 e) {\n"
            + "  vec3 y = mix(e * e / 3.0, (exp((e - 0.55991073) / 0.17883277) + 0.28466892) / 12.0,\n"
            + "                step(0.5, e));\n"
            + "  float ys = max(dot(y, vec3(0.2627, 0.6780, 0.0593)), 1e-5);\n"
            + "  return 1000.0 * y * pow(ys, 0.2);\n" // BT.2100 OOTF, system gamma 1.2
            + "}\n"
            + "vec3 invOetf709(vec3 c) {\n"
            + "  return mix(c / 4.5, pow((c + 0.099) / 1.099, vec3(1.0 / 0.45)), step(0.081, c));\n"
            + "}\n"
            // BT.2100 HLG OETF. 8-bit PQ throws away most of the detail below ~10 nits and
            // looks flat on screens that cannot show HDR, so the 8-bit fallback writes HLG.
            + "vec3 hlgOetf(vec3 nits) {\n"
            + "  vec3 n = nits / 1000.0;\n"
            + "  float ys = max(dot(n, vec3(0.2627, 0.6780, 0.0593)), 1e-5);\n"
            + "  vec3 L = clamp(n * pow(ys, -1.0 / 6.0), 0.0, 1.0);\n" // undo the OOTF
            + "  return mix(sqrt(3.0 * L),\n"
            + "             0.17883277 * log(max(12.0 * L - 0.28466892, vec3(1e-6))) + 0.55991073,\n"
            + "             step(vec3(1.0 / 12.0), L));\n"
            + "}\n"
            + "vec3 oetf709(vec3 c) {\n"
            + "  return mix(c * 4.5, 1.099 * pow(max(c, 0.0), vec3(0.45)) - 0.099, step(0.018, c));\n"
            + "}\n"
            + "void main() {\n"
            + "  vec3 s = texture2D(uTex, vTex).rgb;\n"
            + "  if (uMode < 0.5) {\n"
            + "    vec3 lin = invOetf709(clamp(s, 0.0, 1.0));\n"
            + "    vec3 lin2020 = vec3(\n"
            + "      dot(lin, vec3(0.6274, 0.3293, 0.0433)),\n"
            + "      dot(lin, vec3(0.0691, 0.9195, 0.0114)),\n"
            + "      dot(lin, vec3(0.0164, 0.0880, 0.8956)));\n"
            + "    float y = dot(lin2020, vec3(0.2627, 0.6780, 0.0593));\n"
            // BT.2408 reference white (203 nits) is fixed: an SDR pixel keeps its exact
            // brightness, so colour, saturation and contrast arrive untouched, and the
            // slider only moves the highlight peak (10 nits per percent, 400..4000). Any
            // global gain, however small, is what made the picture look washed out before.
            + "    float peak = 400.0 + 3600.0 * uStrength;\n"
            // HLG carries 1000 nits nominal, so the 8-bit path squeezes the range into 400..1000
            + "    if (uOutHlg > 0.5) peak = 400.0 + 600.0 * uStrength;\n"
            + "    float t = smoothstep(0.90, 1.0, clamp(y, 0.0, 1.0));\n"
            + "    float gain = 1.0 + (peak / 203.0 - 1.0) * t;\n"
            + "    vec3 nits = lin2020 * 203.0 * gain;\n"
            + "    vec3 code = uOutHlg > 0.5\n"
            + "        ? hlgOetf(nits)\n"
            + "        : vec3(pqOetf(nits.r), pqOetf(nits.g), pqOetf(nits.b));\n"
            + "    float d = fract(sin(dot(gl_FragCoord.xy, vec2(12.9898, 78.233))) * 43758.5453);\n"
            + "    gl_FragColor = vec4(code + (d - 0.5) / 255.0, 1.0);\n"
            + "  } else {\n"
            + "    vec3 nits2020 = uHlg > 0.5\n"
            + "        ? hlgEotf(clamp(s, 0.0, 1.0))\n"
            + "        : vec3(pqEotf(s.r), pqEotf(s.g), pqEotf(s.b));\n"
            + "    vec3 lin = vec3(\n"
            + "      dot(nits2020, vec3(1.6605, -0.5876, -0.0728)),\n"
            + "      dot(nits2020, vec3(-0.1246, 1.1329, -0.0083)),\n"
            + "      dot(nits2020, vec3(-0.0182, -0.1006, 1.1187)));\n"
            + "    vec3 x = max(lin, 0.0) / 203.0;\n"
            + "    vec3 toned = clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);\n"
            + "    gl_FragColor = vec4(oetf709(toned), 1.0);\n"
            + "  }\n"
            + "}\n";

    /** Builds the EGL chain. rotation is clockwise degrees (0/90/180/270). */
    void init(Surface encoderSurface, int srcW, int srcH, int rotation, int mode, float strength,
              boolean hlg, boolean outHlg) {
        init(encoderSurface, null, srcW, srcH, rotation, mode, strength, hlg, outHlg);
    }

    /** Same chain, but the source is one still bitmap instead of a video stream. */
    void initPhoto(Surface encoderSurface, android.graphics.Bitmap bmp, float strength) {
        init(encoderSurface, bmp, bmp.getWidth(), bmp.getHeight(), 0, Transcoder.MODE_SDR_TO_HDR,
                strength, false, false);
    }

    private void init(Surface encoderSurface, android.graphics.Bitmap bmp, int srcW, int srcH,
                      int rotation, int mode, float strength, boolean hlg, boolean outHlg) {
        texW = srcW;
        texH = srcH;

        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] ver = new int[2];
        EGL14.eglInitialize(display, ver, 0, ver, 1);

        int[] attribs = {
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE};
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0) || count[0] == 0) {
            throw new RuntimeException("No EGL config");
        }
        int[] ctxAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
        if (context == null || context == EGL14.EGL_NO_CONTEXT) throw new RuntimeException("No EGL context");

        int[] surfAttribs = {EGL14.EGL_NONE};
        window = EGL14.eglCreateWindowSurface(display, configs[0], encoderSurface, surfAttribs, 0);
        if (window == null || window == EGL14.EGL_NO_SURFACE) throw new RuntimeException("No EGL window");
        if (!EGL14.eglMakeCurrent(display, window, window, context)) throw new RuntimeException("eglMakeCurrent failed");

        int vs = compile(GLES20.GL_VERTEX_SHADER, VERT);
        int fs = compile(GLES20.GL_FRAGMENT_SHADER, bmp == null ? FRAG : frag2D());
        program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vs);
        GLES20.glAttachShader(program, fs);
        GLES20.glLinkProgram(program);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        if (linked[0] == 0) throw new RuntimeException("Shader link: " + GLES20.glGetProgramInfoLog(program));

        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix");
        uMode = GLES20.glGetUniformLocation(program, "uMode");
        uStrength = GLES20.glGetUniformLocation(program, "uStrength");
        uHlg = GLES20.glGetUniformLocation(program, "uHlg");
        uOutHlg = GLES20.glGetUniformLocation(program, "uOutHlg");
        uTex = GLES20.glGetUniformLocation(program, "uTex");
        aPos = GLES20.glGetAttribLocation(program, "aPos");
        quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(new float[]{-1, -1, 1, -1, -1, 1, 1, 1}).position(0);

        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        texId = tex[0];
        if (bmp != null) {
            photo = true;
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
            // bitmap row 0 is the top of the picture, GL's v=0 is the bottom row
            android.opengl.Matrix.setIdentityM(uvRot, 0);
            android.opengl.Matrix.scaleM(uvRot, 0, 1f, -1f, 1f);
            android.opengl.Matrix.translateM(uvRot, 0, 0f, 1f, 0f);
            android.opengl.Matrix.setIdentityM(texMatrix, 0);
        } else {
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        texture = new SurfaceTexture(texId);
        texture.setDefaultBufferSize(srcW, srcH);
        texture.setOnFrameAvailableListener(st -> {
            synchronized (frameLock) {
                frameAvailable = true;
                frameLock.notifyAll();
            }
        }, new Handler(Looper.getMainLooper())); // must be a live looper or frames never wake us
        inputSurface = new Surface(texture);

        }

        // Rotate the sampled coordinates, not the quad: the quad already spans the (portrait)
        // viewport 1:1, so rotating the geometry would stretch the picture.
        if (bmp == null) android.opengl.Matrix.setIdentityM(uvRot, 0);
        android.opengl.Matrix.translateM(uvRot, 0, 0.5f, 0.5f, 0f);
        android.opengl.Matrix.rotateM(uvRot, 0, rotation, 0f, 0f, 1f);
        android.opengl.Matrix.translateM(uvRot, 0, -0.5f, -0.5f, 0f);

        GLES20.glUseProgram(program);
        GLES20.glUniform1f(uMode, mode == Transcoder.MODE_HDR_TO_SDR ? 1f : 0f);
        GLES20.glUniform1f(uStrength, Math.max(0f, Math.min(1f, strength)));
        GLES20.glUniform1f(uHlg, hlg && mode == Transcoder.MODE_HDR_TO_SDR ? 1f : 0f);
        GLES20.glUniform1f(uOutHlg, outHlg && mode == Transcoder.MODE_SDR_TO_HDR ? 1f : 0f);
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
    }

    /** The same fragment program, sampling a plain 2D texture instead of the camera/OES one. */
    private static String frag2D() {
        return FRAG.replace("#extension GL_OES_EGL_image_external : require\n", "")
                .replace("samplerExternalOES", "sampler2D");
    }

    private static int compile(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) throw new RuntimeException("Shader compile: " + GLES20.glGetShaderInfoLog(s));
        return s;
    }

    Surface inputSurface() {
        return inputSurface;
    }

    /** Blocks until the decoder produced a frame. */
    boolean awaitFrame(long timeoutMs) {
        synchronized (frameLock) {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (!frameAvailable) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) return false;
                try {
                    frameLock.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            frameAvailable = false;
            return true;
        }
    }

    void drawFrame(long ptsUs, int outW, int outH) {
        if (texture != null) {
            texture.updateTexImage();
            texture.getTransformMatrix(texMatrix);
        }
        android.opengl.Matrix.multiplyMM(texCombined, 0, texMatrix, 0, uvRot, 0);
        GLES20.glViewport(0, 0, outW, outH);
        GLES20.glUseProgram(program);
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texCombined, 0);

        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        if (photo) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId);
        } else {
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        }
        GLES20.glUniform1i(uTex, 0);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPos);

        // hand the encoder the presentation time so HDR playback keeps real timing
        EGLExt.eglPresentationTimeANDROID(display, window, ptsUs * 1000L);
        if (!EGL14.eglSwapBuffers(display, window)) throw new RuntimeException("eglSwapBuffers failed");
    }

    void release() {
        if (display != null) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (window != null) EGL14.eglDestroySurface(display, window);
            if (context != null) EGL14.eglDestroyContext(display, context);
            EGL14.eglTerminate(display);
        }
        display = null;
        window = null;
        context = null;
        if (inputSurface != null) inputSurface.release();
        if (texture != null) texture.release();
        if (texId != 0) GLES20.glDeleteTextures(1, new int[]{texId}, 0);
        if (program != 0) GLES20.glDeleteProgram(program);
    }
}
