package crescendo.player;

import android.graphics.Bitmap;
import android.os.Build;

import androidx.core.graphics.ColorUtils;
import androidx.palette.graphics.Palette;

import com.google.android.material.color.utilities.Hct;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;

/**
 * The 13.1.1 app's cover colour extraction (com.exteragram.messenger.player.CoverColorExtractor),
 * minus the MessageObject/ImageReceiver plumbing our {@link PlayerArt} already owns: a 112 px
 * sample of the cover, AndroidX Palette (maxColorCount 24, filters cleared) over it, and the
 * CIELAB scoring that picks the seed and ranks the four glow colours. This replaces the old
 * QuantizerCelebi + Score pipeline inside PlayerArt; the upgrade caches, the pending drain and
 * the threading stay PlayerArt's (Phase 108's shape).
 *
 * <p>Scoring (the app's computeSeed, :230-312): a swatch's chroma is hypot(a,b) in CIELAB and
 * its hue atan2(b,a); swatches under chroma 8 or a 1% population weight drop; survivors group
 * with every other survivor within 15° of hue and score groupWeight·70 + (chroma−48)·
 * (chroma &lt; 48 ? 0.1 : 0.3) — the chroma term is the app's own substitute for the vivid
 * rescue our old {@code pickSeed} performed on Score's output. Nothing qualifies, the most
 * populous swatch wins.</p>
 *
 * <p>The glow set (:318-408): the swatches ranked by weight·(chroma/100·1.6 + 0.2), kept
 * distinct ({@link #isDistinct}), missing slots synthesized by rotating the last found colour's
 * hue i·18° and shifting its lightness ±12.</p>
 */
final class CoverColorExtractor {

    /** A cover whose visible swatches average under this much chroma is colourless: it themes neutral. */
    private static final double NEUTRAL_IMAGE_CHROMA = 8.0;
    /** Grey on purpose: {@link PlayerColors#fromSeed} renders it through the grey tone table. */
    static final int NEUTRAL_SEED = 0xff9e9e9e;
    /** Below this CIELAB lightness a swatch is the black floor, and it gets no vote on the cover's colour. */
    private static final double VISIBLE_TONE_MIN = 15.0;
    /** Above this CIELAB lightness a swatch is a blown highlight, and it gets no vote either. */
    private static final double VISIBLE_TONE_MAX = 90.0;

    private CoverColorExtractor() {
    }

    /**
     * The app's createSample (:215-228) verbatim: at most 112 px on the long edge, the
     * HARDWARE-config copy guard, and a result the extractor always owns — a no-scale needed
     * still returns a copy, so the caller's recycle discipline is unconditional.
     */
    static Bitmap createSample(Bitmap bitmap) {
        Bitmap copy = (Build.VERSION.SDK_INT < 26 || bitmap.getConfig() != Bitmap.Config.HARDWARE)
                ? bitmap : bitmap.copy(Bitmap.Config.ARGB_8888, false);
        int width = copy.getWidth();
        int height = copy.getHeight();
        float scale = Math.min(1.0f, 112.0f / Math.max(width, height));
        Bitmap sample = Bitmap.createScaledBitmap(copy,
                Math.max(1, Math.round(width * scale)), Math.max(1, Math.round(height * scale)), true);
        if (sample == bitmap) {
            return bitmap.copy(Bitmap.Config.ARGB_8888, false);
        }
        if (copy != bitmap && copy != sample) {
            copy.recycle();
        }
        return sample;
    }

    /**
     * The app's worker build (:122): 24 swatches, filters cleared. clearFilters went through
     * reflection because the 12.x host ships an R8-stripped palette without it — there the
     * palette's default filter stays on instead, which trims near-black/near-white swatches
     * before scoring ever sees them; every other step is identical. On 13.1.1 (the compile
     * target) this is the app's exact call.
     */
    static List<Palette.Swatch> swatches(Bitmap sample) {
        Palette.Builder builder = new Palette.Builder(sample).maximumColorCount(24);
        try {
            builder.getClass().getMethod("clearFilters").invoke(builder);
        } catch (Throwable ignored) {
        }
        return builder.generate().getSwatches();
    }

    /**
     * Our neutral gate riding the new swatches: the Phase 41 visible-band population-weighted
     * chroma over the Palette swatches instead of the QuantizerCelebi clusters, same 8.0 line.
     * Under it the seed is still {@link #NEUTRAL_SEED} — the Kings-of-Leon behaviour stands (a
     * black-and-white cover's one sticker takes the theme from almost the whole picture). Above
     * it the app's CIELAB score picks; its zero return (an empty or zero-population list) falls
     * back to the theme seed like the old pipeline's empty Score result did.
     */
    static int deriveSeed(List<Palette.Swatch> swatches, int fallback) {
        if (swatches == null || swatches.isEmpty()) {
            return fallback;
        }
        HashMap<Integer, Integer> populations = new HashMap<>();
        for (Palette.Swatch swatch : swatches) {
            populations.put(swatch.getRgb(), swatch.getPopulation());
        }
        if (meanChroma(populations) < NEUTRAL_IMAGE_CHROMA) {
            return NEUTRAL_SEED;
        }
        int seed = computeSeed(swatches);
        return seed != 0 ? seed : fallback;
    }

    /**
     * The app's computeSeed (:230-312) verbatim: CIELAB chroma/hue per swatch, the 8-chroma and
     * 1%-weight drop, the 15° grouping, the groupWeight·70 + chroma-term score, and the most
     * populous swatch when nothing qualifies.
     */
    private static int computeSeed(List<Palette.Swatch> swatches) {
        int size = swatches.size();
        double[] chromas = new double[size];
        double[] hues = new double[size];
        float[] weights = new float[size];
        double[] lab = new double[3];
        long population = 0;
        for (Palette.Swatch swatch : swatches) {
            population += swatch.getPopulation();
        }
        if (population <= 0) {
            return 0;
        }
        for (int i = 0; i < size; i++) {
            ColorUtils.colorToLAB(swatches.get(i).getRgb(), lab);
            chromas[i] = Math.hypot(lab[1], lab[2]);
            hues[i] = Math.toDegrees(Math.atan2(lab[2], lab[1]));
            weights[i] = swatches.get(i).getPopulation() / (float) population;
        }
        int best = -1;
        double bestScore = -Double.MAX_VALUE;
        int mostPopulous = 0;
        for (int i = 0; i < size; i++) {
            if (weights[i] > weights[mostPopulous]) {
                mostPopulous = i;
            }
            if (chromas[i] < 8.0 || weights[i] < 0.01f) {
                continue;
            }
            double groupWeight = 0;
            for (int j = 0; j < size; j++) {
                if (chromas[j] >= 8.0 && hueDistance(hues[i], hues[j]) <= 15.0) {
                    groupWeight += weights[j];
                }
            }
            double score = groupWeight * 70.0 + (chromas[i] - 48.0) * (chromas[i] < 48.0 ? 0.1 : 0.3);
            if (score > bestScore) {
                bestScore = score;
                best = i;
            }
        }
        return swatches.get(best >= 0 ? best : mostPopulous).getRgb() | 0xff000000;
    }

    /**
     * The app's computeGlow (:318-408) verbatim: the swatches ranked by weight·(chroma/100·1.6 +
     * 0.2), the first four that pass {@link #isDistinct} against everything already kept (the
     * seed itself is slot 0 and never competes), under-1%-weight swatches skipped; missing slots
     * synthesized from the last kept colour — hue rotated i·18°, lightness +12 on odd slots and
     * −12 on even, clamped into the LAB range.
     */
    static int[] computeGlow(List<Palette.Swatch> swatches, int seed) {
        long population = 0;
        for (Palette.Swatch swatch : swatches) {
            population += swatch.getPopulation();
        }
        int size = swatches.size();
        Integer[] order = new Integer[size];
        double[] weights = new double[size];
        for (int i = 0; i < size; i++) {
            order[i] = i;
            Palette.Swatch swatch = swatches.get(i);
            double[] lab = toLab(swatch.getRgb());
            weights[i] = (population > 0 ? (double) swatch.getPopulation() / population : 0.0)
                    * ((Math.hypot(lab[1], lab[2]) / 100.0) * 1.6 + 0.2);
        }
        Arrays.sort(order, (a, b) -> Double.compare(weights[b], weights[a]));
        int[] glow = new int[4];
        double[][] labs = new double[4][];
        labs[0] = toLab(seed);
        glow[0] = seed | 0xff000000;
        int count = 1;
        for (int i = 0; i < size && count < 4; i++) {
            Palette.Swatch swatch = swatches.get(order[i]);
            if (population > 0 && (double) swatch.getPopulation() / population < 0.01) {
                continue;
            }
            double[] lab = toLab(swatch.getRgb());
            boolean distinct = true;
            for (int j = 0; j < count && distinct; j++) {
                distinct = isDistinct(lab, labs[j]);
            }
            if (distinct) {
                labs[count] = lab;
                glow[count] = swatch.getRgb() | 0xff000000;
                count++;
            }
        }
        for (int i = count; i < 4; i++) {
            double[] base = labs[i % count];
            double chroma = Math.hypot(base[1], base[2]);
            double hue = Math.atan2(base[2], base[1]) + Math.toRadians(i * 18.0);
            double lightness = base[0] + (i % 2 == 1 ? 12.0 : -12.0);
            glow[i] = ColorUtils.LABToColor(Math.max(0.0, Math.min(100.0, lightness)),
                    chroma * Math.cos(hue), chroma * Math.sin(hue)) | 0xff000000;
        }
        return glow;
    }

    private static double[] toLab(int color) {
        double[] lab = new double[3];
        ColorUtils.colorToLAB(color, lab);
        return lab;
    }

    /**
     * The app's isDistinct (:416-418) verbatim: different sides of the chroma-12 line, or more
     * than 22 lightness apart, or more than 22° of hue apart.
     */
    private static boolean isDistinct(double[] a, double[] b) {
        boolean aMuted = Math.hypot(a[1], a[2]) <= 12.0;
        boolean bMuted = Math.hypot(b[1], b[2]) <= 12.0;
        return aMuted != bMuted
                || Math.abs(a[0] - b[0]) > 22.0
                || hueDistance(Math.toDegrees(Math.atan2(a[2], a[1])),
                        Math.toDegrees(Math.atan2(b[2], b[1]))) > 22.0;
    }

    private static double hueDistance(double a, double b) {
        double distance = Math.abs(a - b) % 360.0;
        return distance > 180.0 ? 360.0 - distance : distance;
    }

    /**
     * The visible swatches' population-weighted mean chroma: how much colour the art carries
     * where colour can show. Swatches outside the lightness band are the black floor and the
     * blown highlight, and they get no vote - LAB chroma collapses toward zero at both ends of
     * the lightness scale, and the floor dominates any dark cover's population, so the raw
     * weighted mean over every swatch measured how dark the art was, not whether it carried
     * colour: the black-and-gold Dariush cover read 3.21 raw against the black-and-white Kings
     * of Leon cover's ~2.1 - indistinguishable - while its gold script reads 33.91 across the
     * 6.6% of the sample that sits in the band. A cover with nothing in the band at all is all
     * floor, and themes neutral, so the empty case returns 0. (The band and the line ride the
     * Phase 41 QuantizerCelebi version unchanged; only the source of the clusters moved.)
     */
    private static double meanChroma(HashMap<Integer, Integer> populations) {
        long visible = 0;
        double weighted = 0;
        for (HashMap.Entry<Integer, Integer> e : populations.entrySet()) {
            Hct swatch = Hct.fromInt(e.getKey());
            double tone = swatch.getTone();
            if (tone >= VISIBLE_TONE_MIN && tone <= VISIBLE_TONE_MAX) {
                visible += e.getValue();
                weighted += (double) e.getValue() * swatch.getChroma();
            }
        }
        return visible == 0 ? 0.0 : weighted / visible;
    }
}
