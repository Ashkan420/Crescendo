package crescendo.player;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.graphics.SurfaceTexture;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The GL side of {@link MotionCoverStream}, on a thread of its own: the decoder's texture, the
 * views' window surfaces and the sampler's two reduction targets. The verbatim port of the
 * reference's {@code VideoFanOut} (MotionCoverStream.kt:131-509, v0.19.0) — a player feeds one
 * surface only, so this is what lets the cover slot and the ambient sampler show one decode.
 *
 * <p>Main thread for the public methods, GL thread for everything below {@code start}.
 */
final class VideoFanOut {

    private static final String TAG = "Crescendo";

    private final HandlerThread thread;
    private final Handler handler;

    // Everything below belongs to the GL thread.
    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLConfig config;
    private EGLSurface idleSurface = EGL14.EGL_NO_SURFACE;
    private SurfaceTexture input;
    private Surface inputSurface;
    private int inputTexture;
    private final float[] texMatrix = new float[16];
    private boolean hasFrame;
    private boolean dead;
    private int videoWidth;
    private int videoHeight;
    private final LinkedHashMap<SurfaceTexture, Output> outputs = new LinkedHashMap<>();
    private final ArrayList<Sampler> samplers = new ArrayList<>();
    private Program copyProgram;
    private Program reduceOesProgram;
    private Program reduceProgram;
    private Target[] stages;
    private ByteBuffer readBuffer;

    private static final class Output {
        final EGLSurface surface;
        final Runnable onFirstFrame;
        boolean drawn;

        Output(EGLSurface surface, Runnable onFirstFrame) {
            this.surface = surface;
            this.onFirstFrame = onFirstFrame;
        }
    }

    private static final class Sampler {
        final int longSide;
        final long intervalMs;
        final MotionCoverStream.SamplerCallback onFrame;
        long lastMs;

        Sampler(int longSide, long intervalMs, MotionCoverStream.SamplerCallback onFrame) {
            this.longSide = longSide;
            this.intervalMs = intervalMs;
            this.onFrame = onFrame;
        }
    }

    /** An offscreen texture to draw into. */
    private static final class Target {
        final int width;
        final int height;
        final int texture;
        final int framebuffer;

        Target(int width, int height, int texture, int framebuffer) {
            this.width = width;
            this.height = height;
            this.texture = texture;
            this.framebuffer = framebuffer;
        }
    }

    VideoFanOut() {
        thread = new HandlerThread("MotionCoverGL");
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    void start(final OnSurface onSurface) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    setUpGl();
                    SurfaceTexture texture = new SurfaceTexture(inputTexture);
                    texture.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
                        @Override
                        public void onFrameAvailable(SurfaceTexture s) {
                            onFrame();
                        }
                    }, handler);
                    input = texture;
                    Surface surface = new Surface(texture);
                    inputSurface = surface;
                    onSurface.onSurface(surface);
                } catch (RuntimeException e) {
                    // Nothing then shows; the views keep what's beneath them.
                    Log.w(TAG, "No GL for the animated cover", e);
                    // §BH: mirrored into LyricsLog — a healthy-looking trace that cannot say
                    // why nothing displays was the reader's House of the Rising Sun report.
                    LyricsLog.warn("canvas", "no GL for the animated cover (nothing will display)");
                    dead = true;
                }
            }
        });
    }

    /** The decoder's surface handoff, once the GL side has one to give. */
    interface OnSurface {
        void onSurface(Surface surface);
    }

    void setVideoSize(final int width, final int height) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (width <= 0 || height <= 0 || (width == videoWidth && height == videoHeight)) {
                    return;
                }
                videoWidth = width;
                videoHeight = height;
                for (SurfaceTexture texture : outputs.keySet()) {
                    texture.setDefaultBufferSize(width, height);
                }
                stages = null;
                // The first frame can land before its size does; held still (paused with the
                // music), it's the only one coming, so the samplers get it now.
                if (hasFrame && !dead) {
                    sample();
                }
            }
        });
    }

    void addOutput(final SurfaceTexture texture, final Runnable onFirstFrame) {
        final boolean posted = handler.post(new Runnable() {
            @Override
            public void run() {
                if (dead) {
                    return;
                }
                if (videoWidth > 0) {
                    texture.setDefaultBufferSize(videoWidth, videoHeight);
                }
                EGLSurface surface;
                try {
                    surface = EGL14.eglCreateWindowSurface(display, config, texture,
                            new int[]{EGL14.EGL_NONE}, 0);
                } catch (IllegalArgumentException e) {
                    Log.w(TAG, "View surface refused", e);
                    // §BH: mirrored into LyricsLog — this path was invisible on the Logs page.
                    LyricsLog.warn("canvas", "view surface refused (the output never registered)");
                    return;
                }
                if (surface == EGL14.EGL_NO_SURFACE) {
                    return;
                }
                Output output = new Output(surface, onFirstFrame);
                outputs.put(texture, output);
                // Never waits on a view that isn't drawing: a newer frame replaces one it
                // hasn't taken.
                if (EGL14.eglMakeCurrent(display, surface, surface, context)) {
                    EGL14.eglSwapInterval(display, 0);
                }
                if (hasFrame) {
                    draw(texture, output);
                }
            }
        });
        if (!posted) {
            texture.release();
        }
    }

    void resizeOutput(final SurfaceTexture texture) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (videoWidth > 0 && outputs.containsKey(texture)) {
                    texture.setDefaultBufferSize(videoWidth, videoHeight);
                }
            }
        });
    }

    void removeOutput(final SurfaceTexture texture) {
        final boolean posted = handler.post(new Runnable() {
            @Override
            public void run() {
                Output output = outputs.remove(texture);
                if (output != null) {
                    destroySurface(output.surface);
                }
                texture.release();
            }
        });
        // Already released: its surface went with the rest.
        if (!posted) {
            texture.release();
        }
    }

    /** Registers a sampler; the returned Runnable stops it. */
    Runnable addSampler(final int longSide, final long intervalMs,
                        final MotionCoverStream.SamplerCallback onFrame) {
        final Sampler sampler = new Sampler(longSide, intervalMs, onFrame);
        handler.post(new Runnable() {
            @Override
            public void run() {
                samplers.add(sampler);
                // The frame up already, so a paused loop (no new frames coming) still gives one.
                if (hasFrame && !dead) {
                    sample();
                }
            }
        });
        return new Runnable() {
            @Override
            public void run() {
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        samplers.remove(sampler);
                    }
                });
            }
        };
    }

    void release() {
        handler.post(new Runnable() {
            @Override
            public void run() {
                dead = true;
                for (Output output : outputs.values()) {
                    destroySurface(output.surface);
                }
                outputs.clear();
                samplers.clear();
                if (input != null) {
                    input.release();
                }
                if (inputSurface != null) {
                    inputSurface.release();
                }
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_CONTEXT);
                    if (idleSurface != EGL14.EGL_NO_SURFACE) {
                        EGL14.eglDestroySurface(display, idleSurface);
                    }
                    // The context takes its textures, framebuffers and programs with it.
                    EGL14.eglDestroyContext(display, context);
                    EGL14.eglReleaseThread();
                }
            }
        });
        thread.quitSafely();
    }

    private void onFrame() {
        SurfaceTexture texture = input;
        if (texture == null || dead) {
            return;
        }
        // The idle surface keeps a context current to latch the frame with.
        EGL14.eglMakeCurrent(display, idleSurface, idleSurface, context);
        texture.updateTexImage();
        texture.getTransformMatrix(texMatrix);
        hasFrame = true;
        ArrayList<SurfaceTexture> lost = new ArrayList<>(0);
        for (Map.Entry<SurfaceTexture, Output> entry : outputs.entrySet()) {
            if (!draw(entry.getKey(), entry.getValue())) {
                lost.add(entry.getKey());
            }
        }
        // A view that went away without saying (its window gone): stop drawing into it.
        for (SurfaceTexture view : lost) {
            Output output = outputs.remove(view);
            if (output != null) {
                destroySurface(output.surface);
            }
        }
        sample();
    }

    /** Draws the latest frame into the output; false when its surface is gone. */
    private boolean draw(SurfaceTexture view, Output output) {
        if (!EGL14.eglMakeCurrent(display, output.surface, output.surface, context)) {
            // §BH: this return used to be silent — a dropped output with no trace anywhere
            // (each failed output drops once: onFrame removes it, so no spam).
            LyricsLog.warn("canvas", "output draw: eglMakeCurrent failed (output dropped)");
            return false;
        }
        int[] size = new int[2];
        EGL14.eglQuerySurface(display, output.surface, EGL14.EGL_WIDTH, size, 0);
        EGL14.eglQuerySurface(display, output.surface, EGL14.EGL_HEIGHT, size, 1);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(0, 0, size[0], size[1]);
        copyProgram.draw(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, inputTexture, texMatrix, 0f, 0f, false);
        if (!EGL14.eglSwapBuffers(display, output.surface)) {
            Log.w(TAG, "View surface lost (EGL error " + EGL14.eglGetError() + ") for " + view);
            LyricsLog.warn("canvas", "view surface lost (EGL error " + EGL14.eglGetError() + ")");
            return false;
        }
        if (!output.drawn) {
            output.drawn = true;
            Runnable callback = output.onFirstFrame;
            MAIN.post(callback);
        }
        return true;
    }

    /**
     * Shrinks the frame for the samplers that are due: to four times the sample size, then to
     * the sample, each step averaging four bilinear taps (a 4×4 box) so detail doesn't shimmer
     * in.
     */
    private void sample() {
        if (samplers.isEmpty() || videoWidth <= 0) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        ArrayList<Sampler> due = new ArrayList<>(samplers.size());
        for (Sampler sampler : samplers) {
            // Due a little early rather than a frame late, so the rate holds at the video's own.
            if (now - sampler.lastMs >= sampler.intervalMs * 3 / 4) {
                due.add(sampler);
            }
        }
        if (due.isEmpty()) {
            return;
        }
        int longSide = 0;
        for (Sampler sampler : due) {
            longSide = Math.max(longSide, sampler.longSide);
        }
        long started = System.nanoTime();
        Target[] current = stagesFor(longSide);
        EGL14.eglMakeCurrent(display, idleSurface, idleSurface, context);
        Target big = current[0];
        Target small = current[1];
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, big.framebuffer);
        GLES20.glViewport(0, 0, big.width, big.height);
        reduceOesProgram.draw(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, inputTexture, texMatrix,
                1f / videoWidth, 1f / videoHeight, false);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, small.framebuffer);
        GLES20.glViewport(0, 0, small.width, small.height);
        // Flipped, so the rows read back top first.
        reduceProgram.draw(GLES20.GL_TEXTURE_2D, big.texture, IDENTITY,
                1f / big.width, 1f / big.height, true);
        if (readBuffer == null || readBuffer.capacity() < small.width * small.height * 4) {
            readBuffer = ByteBuffer.allocateDirect(small.width * small.height * 4)
                    .order(ByteOrder.nativeOrder());
        }
        ByteBuffer buffer = readBuffer;
        buffer.clear();
        GLES20.glReadPixels(0, 0, small.width, small.height, GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE, buffer);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        int[] pixels = new int[small.width * small.height];
        for (int i = 0; i < pixels.length; i++) {
            int r = buffer.get(i * 4) & 0xFF;
            int g = buffer.get(i * 4 + 1) & 0xFF;
            int b = buffer.get(i * 4 + 2) & 0xFF;
            pixels[i] = (0xFF << 24) | (r << 16) | (g << 8) | b;
        }
        MotionCoverStream.Sample frame = new MotionCoverStream.Sample(
                pixels, small.width, small.height, System.nanoTime() - started);
        for (Sampler sampler : due) {
            sampler.lastMs = now;
            sampler.onFrame.onFrame(frame);
        }
    }

    private Target[] stagesFor(int longSide) {
        int w;
        int h;
        if (videoWidth >= videoHeight) {
            w = longSide;
            h = Math.max(1, longSide * videoHeight / videoWidth);
        } else {
            w = Math.max(1, longSide * videoWidth / videoHeight);
            h = longSide;
        }
        if (stages != null && stages[1].width == w && stages[1].height == h) {
            return stages;
        }
        if (stages != null) {
            for (Target target : stages) {
                deleteTarget(target);
            }
        }
        Target[] built = new Target[]{createTarget(w * 4, h * 4), createTarget(w, h)};
        stages = built;
        return built;
    }

    private void setUpGl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2];
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
            throw new IllegalStateException("eglInitialize");
        }
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        int[] attributes = new int[]{
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE,
        };
        if (!(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] > 0)) {
            throw new IllegalStateException("eglChooseConfig");
        }
        config = configs[0];
        context = EGL14.eglCreateContext(
                display, config, EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        if (context == EGL14.EGL_NO_CONTEXT) {
            throw new IllegalStateException("eglCreateContext");
        }
        idleSurface = EGL14.eglCreatePbufferSurface(
                display, config, new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
        if (!EGL14.eglMakeCurrent(display, idleSurface, idleSurface, context)) {
            throw new IllegalStateException("eglMakeCurrent");
        }

        int[] ids = new int[1];
        GLES20.glGenTextures(1, ids, 0);
        inputTexture = ids[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, inputTexture);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        copyProgram = new Program(VERTEX_SHADER,
                "#extension GL_OES_EGL_image_external : require\n" + fragmentShader("samplerExternalOES", 1));
        reduceOesProgram = new Program(VERTEX_SHADER,
                "#extension GL_OES_EGL_image_external : require\n" + fragmentShader("samplerExternalOES", 4));
        reduceProgram = new Program(VERTEX_SHADER, fragmentShader("sampler2D", 4));
    }

    private Target createTarget(int width, int height) {
        int[] ids = new int[1];
        GLES20.glGenTextures(1, ids, 0);
        int texture = ids[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glGenFramebuffers(1, ids, 0);
        int framebuffer = ids[0];
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, texture, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        return new Target(width, height, texture, framebuffer);
    }

    private void deleteTarget(Target target) {
        GLES20.glDeleteFramebuffers(1, new int[]{target.framebuffer}, 0);
        GLES20.glDeleteTextures(1, new int[]{target.texture}, 0);
    }

    private void destroySurface(EGLSurface surface) {
        EGL14.eglMakeCurrent(display, idleSurface, idleSurface, context);
        EGL14.eglDestroySurface(display, surface);
    }

    /** A full-target quad sampling one texture through a texture matrix. */
    private static final class Program {
        private final int id;
        private final int position;
        private final int coord;
        private final int matrix;
        private final int texel;
        private final int flipY;
        /** x, y, u, v for a triangle strip over the whole target. */
        private final FloatBuffer quad = ByteBuffer.allocateDirect(16 * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();

        {
            quad.put(new float[]{-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f});
            quad.position(0);
        }

        Program(String vertex, String fragment) {
            id = GLES20.glCreateProgram();
            GLES20.glAttachShader(id, compile(GLES20.GL_VERTEX_SHADER, vertex));
            GLES20.glAttachShader(id, compile(GLES20.GL_FRAGMENT_SHADER, fragment));
            GLES20.glLinkProgram(id);
            int[] status = new int[1];
            GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, status, 0);
            if (status[0] == 0) {
                throw new IllegalStateException("link: " + GLES20.glGetProgramInfoLog(id));
            }
            position = GLES20.glGetAttribLocation(id, "aPosition");
            coord = GLES20.glGetAttribLocation(id, "aCoord");
            matrix = GLES20.glGetUniformLocation(id, "uTexMatrix");
            texel = GLES20.glGetUniformLocation(id, "uTexel");
            flipY = GLES20.glGetUniformLocation(id, "uFlipY");
        }

        void draw(int target, int texture, float[] texMatrix, float texelX, float texelY, boolean flip) {
            GLES20.glUseProgram(id);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(target, texture);
            GLES20.glUniformMatrix4fv(matrix, 1, false, texMatrix, 0);
            if (texel >= 0) {
                GLES20.glUniform2f(texel, texelX, texelY);
            }
            GLES20.glUniform1f(flipY, flip ? -1f : 1f);
            quad.position(0);
            GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 16, quad);
            GLES20.glEnableVertexAttribArray(position);
            quad.position(2);
            GLES20.glVertexAttribPointer(coord, 2, GLES20.GL_FLOAT, false, 16, quad);
            GLES20.glEnableVertexAttribArray(coord);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        }

        private static int compile(int type, String source) {
            int shader = GLES20.glCreateShader(type);
            GLES20.glShaderSource(shader, source);
            GLES20.glCompileShader(shader);
            int[] status = new int[1];
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0);
            if (status[0] == 0) {
                throw new IllegalStateException("compile: " + GLES20.glGetShaderInfoLog(shader));
            }
            return shader;
        }
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final float[] IDENTITY = new float[16];

    static {
        Matrix.setIdentityM(IDENTITY, 0);
    }

    private static final String VERTEX_SHADER = ""
            + "attribute vec4 aPosition;\n"
            + "attribute vec4 aCoord;\n"
            + "uniform mat4 uTexMatrix;\n"
            + "uniform float uFlipY;\n"
            + "varying vec2 vCoord;\n"
            + "void main() {\n"
            + "    gl_Position = vec4(aPosition.x, aPosition.y * uFlipY, 0.0, 1.0);\n"
            + "    vCoord = (uTexMatrix * aCoord).xy;\n"
            + "}\n";

    /** One tap copies; four bilinear taps a texel off each way average a 4×4 box. */
    private static String fragmentShader(String sampler, int taps) {
        StringBuilder out = new StringBuilder();
        out.append("precision mediump float;\nvarying vec2 vCoord;\nuniform ")
                .append(sampler).append(" uTexture;\n");
        if (taps == 1) {
            out.append("void main() { gl_FragColor = texture2D(uTexture, vCoord); }\n");
        } else {
            out.append("uniform vec2 uTexel;\n");
            out.append("void main() {\n");
            out.append("    gl_FragColor = 0.25 * (texture2D(uTexture, vCoord + vec2(-uTexel.x, -uTexel.y))\n");
            out.append("        + texture2D(uTexture, vCoord + vec2(uTexel.x, -uTexel.y))\n");
            out.append("        + texture2D(uTexture, vCoord + vec2(-uTexel.x, uTexel.y))\n");
            out.append("        + texture2D(uTexture, vCoord + vec2(uTexel.x, uTexel.y)));\n");
            out.append("}\n");
        }
        return out.toString();
    }
}
