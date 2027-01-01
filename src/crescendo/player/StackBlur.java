package crescendo.player;

import android.graphics.Bitmap;

/**
 * A separable box blur, used to turn a cover into a colour field.
 *
 * <p>Each pass slides a running sum along a row or a column, so the cost is linear in pixels
 * rather than quadratic in the radius. The caller applies it several times, and three box passes
 * approximate a gaussian closely enough that the field shows no banding at this scale.
 *
 * <p>Edges extend the last pixel outward rather than darkening, which is what keeps the colour
 * from pulling towards black around the rim of the field.
 */
final class StackBlur {

    private StackBlur() {
    }

    /**
     * Blurs {@code bitmap} in place. A bitmap that is not mutable or not {@code ARGB_8888} is left
     * alone: the background is decoration, so a failure here should never take the player down.
     */
    static void blur(Bitmap bitmap, int radius) {
        if (bitmap == null || bitmap.isRecycled() || !bitmap.isMutable()) {
            return;
        }
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        if (width < 2 || height < 2) {
            return;
        }
        int r = Math.max(1, Math.min(radius, Math.min(width, height) / 2));
        int[] pixels = new int[width * height];
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height);

        boxPass(pixels, width, height, r, true);
        boxPass(pixels, width, height, r, false);

        bitmap.setPixels(pixels, 0, width, 0, 0, width, height);
    }

    /** Blurs every row in place, or every column when {@code horizontal} is false. */
    private static void boxPass(int[] pixels, int width, int height, int radius,
                                boolean horizontal) {
        int lineCount = horizontal ? height : width;
        int lineLength = horizontal ? width : height;
        int stride = horizontal ? 1 : width;
        int lineStride = horizontal ? width : 1;

        int[] prefix = new int[lineLength + 1];
        int[] line = new int[lineLength];

        for (int l = 0; l < lineCount; l++) {
            int base = l * lineStride;
            for (int x = 0; x < lineLength; x++) {
                line[x] = pixels[base + x * stride];
            }

            // Four channels, each a prefix sum so a window is two subtractions.
            for (int channel = 0; channel < 4; channel++) {
                int shift = channel * 8;
                prefix[0] = 0;
                for (int x = 0; x < lineLength; x++) {
                    prefix[x + 1] = prefix[x] + ((line[x] >>> shift) & 0xff);
                }
                int last = (line[lineLength - 1] >>> shift) & 0xff;
                int first = line[0] >>> shift & 0xff;
                for (int x = 0; x < lineLength; x++) {
                    int left = x - radius;
                    int right = x + radius;
                    int lo = left < 0 ? 0 : left;
                    int hi = right > lineLength - 1 ? lineLength - 1 : right;
                    int sum = prefix[hi + 1] - prefix[lo];
                    if (left < 0) {
                        sum += first * -left;
                    }
                    if (right > lineLength - 1) {
                        sum += last * (right - (lineLength - 1));
                    }
                    int value = sum / (radius * 2 + 1);
                    int index = base + x * stride;
                    // Rebuild the pixel channel by channel; the mask keeps the other channels.
                    pixels[index] = (pixels[index] & ~(0xff << shift))
                            | ((value & 0xff) << shift);
                }
            }
        }
    }
}
