package crescendo.player;

import androidx.core.graphics.ColorUtils;

/**
 * The 13.1.1 app's {@code utils/ui/ColorTones.java} verbatim: CIELAB re-toning. {@link #withTone}
 * sets a colour's lightness and caps its chroma - it never lifts chroma and never turns the hue,
 * so every role it builds keeps the cover's own hue and, within the cap, its own vividness. That
 * is the whole trick behind the app's palette accuracy: nothing re-derives a scheme, the seed is
 * carried tone by tone. The shared LAB scratch array matches the app's; every caller is on the
 * UI thread.
 */
final class ColorTones {

    private static final double[] lab = new double[3];

    private ColorTones() {
    }

    static boolean isLightSurface(int color) {
        return getTone(color) > 50.0f;
    }

    static float getTone(int color) {
        ColorUtils.colorToLAB(color, lab);
        return (float) lab[0];
    }

    static int withTone(int color, float tone, double chromaCap) {
        ColorUtils.colorToLAB(color, lab);
        double chroma = Math.hypot(lab[1], lab[2]);
        if (chroma > chromaCap && chroma > 0.0) {
            double scale = chromaCap / chroma;
            lab[1] *= scale;
            lab[2] *= scale;
        }
        return ColorUtils.LABToColor(tone, lab[1], lab[2]);
    }
}
