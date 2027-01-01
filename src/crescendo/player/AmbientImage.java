package crescendo.player;

import java.util.Locale;

/**
 * The backdrop's small image, width×height: each frame is drawn in covering it at 1.3×, blurred
 * (BLUR_RADIUS, three box passes for about a 5px Gaussian), saturated 2.5× and dimmed to 0.65 —
 * the moving background's grade, so lyrics contrast is unchanged — and after the first, each
 * frame blends in at BLEND, which keeps the glow from flickering with fast cuts. The verbatim
 * port of the reference's {@code AmbientImage} (CanvasAmbient.kt:160-243, v0.19.0); the ARGB
 * layout it consumes is the fan-out's own sample format.
 *
 * <p>Every method here is pure array work — the /tmp harness runs the grade, blur and blend
 * against hand-computed pixels before the build.
 */
final class AmbientImage {

    static final float OVERSCAN = 1.3f;
    static final int BLUR_RADIUS = 4;
    static final float SATURATE = 2.5f;
    static final float BRIGHTNESS = 0.65f;
    static final float BLEND = 0.3f;

    final int width;
    final int height;
    private final float[] accumulated;
    private final float[] frame;
    private final float[] scratch;
    private boolean primed;

    AmbientImage(int width, int height) {
        this.width = width;
        this.height = height;
        accumulated = new float[width * height * 3];
        frame = new float[width * height * 3];
        scratch = new float[width * height * 3];
    }

    /** Draws a frame (source, ARGB, sourceWidth×sourceHeight) in; returns the image as ARGB. */
    int[] draw(int[] source, int sourceWidth, int sourceHeight) {
        cover(source, sourceWidth, sourceHeight);
        for (int pass = 0; pass < 3; pass++) {
            boxBlur(frame, scratch, true);
            boxBlur(scratch, frame, false);
        }
        grade(frame);
        float keep = primed ? 1f - BLEND : 0f;
        for (int i = 0; i < accumulated.length; i++) {
            accumulated[i] = accumulated[i] * keep + frame[i] * (1f - keep);
        }
        primed = true;
        int[] out = new int[width * height];
        for (int p = 0; p < out.length; p++) {
            int r = clamp255(accumulated[p * 3]);
            int g = clamp255(accumulated[p * 3 + 1]);
            int b = clamp255(accumulated[p * 3 + 2]);
            out[p] = (0xFF << 24) | (r << 16) | (g << 8) | b;
        }
        return out;
    }

    private static int clamp255(float v) {
        int rounded = Math.round(v);
        return rounded < 0 ? 0 : Math.min(rounded, 255);
    }

    /** The frame scaled to cover the image at 1.3×, centred, sampled bilinearly into frame. */
    private void cover(int[] source, int sw, int sh) {
        float scale = Math.max((float) width / sw, (float) height / sh) * OVERSCAN;
        float left = (width - sw * scale) / 2f;
        float top = (height - sh * scale) / 2f;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                float sx = clamp((x + 0.5f - left) / scale - 0.5f, 0f, sw - 1f);
                float sy = clamp((y + 0.5f - top) / scale - 0.5f, 0f, sh - 1f);
                int x0 = (int) sx;
                int y0 = (int) sy;
                int x1 = Math.min(x0 + 1, sw - 1);
                int y1 = Math.min(y0 + 1, sh - 1);
                float fx = sx - x0;
                float fy = sy - y0;
                int out = (y * width + x) * 3;
                for (int c = 0; c <= 2; c++) {
                    int shift = 16 - c * 8;
                    float top0 = at(source, sw, x0, y0, shift)
                            + (at(source, sw, x1, y0, shift) - at(source, sw, x0, y0, shift)) * fx;
                    float bottom = at(source, sw, x0, y1, shift)
                            + (at(source, sw, x1, y1, shift) - at(source, sw, x0, y1, shift)) * fx;
                    frame[out + c] = top0 + (bottom - top0) * fy;
                }
            }
        }
    }

    private static float clamp(float v, float low, float high) {
        return v < low ? low : Math.min(v, high);
    }

    private static float at(int[] source, int sw, int px, int py, int shift) {
        return (source[py * sw + px] >>> shift) & 0xFF;
    }

    /** One box pass of BLUR_RADIUS along a row or column, edges clamped. */
    private void boxBlur(float[] from, float[] to, boolean horizontal) {
        int lines = horizontal ? height : width;
        int length = horizontal ? width : height;
        int span = BLUR_RADIUS * 2 + 1;
        for (int line = 0; line < lines; line++) {
            for (int c = 0; c <= 2; c++) {
                float sum = 0f;
                for (int i = -BLUR_RADIUS; i <= BLUR_RADIUS; i++) {
                    sum += from[index(horizontal, line, i, length) + c];
                }
                for (int i = 0; i < length; i++) {
                    to[index(horizontal, line, i, length) + c] = sum / span;
                    sum += from[index(horizontal, line, i + BLUR_RADIUS + 1, length) + c]
                            - from[index(horizontal, line, i - BLUR_RADIUS, length) + c];
                }
            }
        }
    }

    private int index(boolean horizontal, int line, int at, int length) {
        int clamped = Math.max(0, Math.min(at, length - 1));
        // The Kotlin returns the CHANNEL index (its index() ends with * 3) — dropping the
        // stride reads the wrong positions and the blur silently scrambles.
        return (horizontal ? line * width + clamped : clamped * width + line) * 3;
    }

    /** CSS saturate(2.5) brightness(0.65) — the reference coerces the saturated value FIRST
     * and dims after (CanvasAmbient.kt:231-233), the opposite order of a clamp-after-dim. */
    private void grade(float[] pixels) {
        float s = SATURATE;
        for (int p = 0; p < width * height; p++) {
            int i = p * 3;
            float r = pixels[i];
            float g = pixels[i + 1];
            float b = pixels[i + 2];
            pixels[i] = clamp255f((0.213f + 0.787f * s) * r + (0.715f - 0.715f * s) * g
                    + (0.072f - 0.072f * s) * b) * BRIGHTNESS;
            pixels[i + 1] = clamp255f((0.213f - 0.213f * s) * r + (0.715f + 0.285f * s) * g
                    + (0.072f - 0.072f * s) * b) * BRIGHTNESS;
            pixels[i + 2] = clamp255f((0.213f - 0.213f * s) * r + (0.715f - 0.715f * s) * g
                    + (0.072f + 0.928f * s) * b) * BRIGHTNESS;
        }
    }

    private static float clamp255f(float v) {
        return v < 0f ? 0f : Math.min(v, 255f);
    }

    @Override
    public String toString() {
        return String.format(Locale.US, "AmbientImage(%dx%d)", width, height);
    }
}
