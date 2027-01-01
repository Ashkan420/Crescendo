package crescendo.player;

import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.util.LruCache;
import android.util.SparseIntArray;

import androidx.core.graphics.ColorUtils;

import com.google.android.material.color.ColorRoles;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.color.utilities.Hct;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.WrappedResourceProvider;

import java.util.Arrays;

/**
 * The player's palette, the 13.1.1 app's shape (com.exteragram.messenger.player.PlayerColors):
 * thirteen tone roles lifted from the seed with {@link ColorTones#withTone} - never a re-derived
 * scheme, so every role keeps the cover's own hue and, within its per-role chroma cap, its own
 * vividness - plus the four glow colours the rhythm work reads, riding {@code blend} like every
 * other field. The accent pair comes from {@code MaterialColors.getColorRoles} (the seed re-toned,
 * not re-paletted); {@code wave} is the accent, {@code buffer} blends track/wave at 0.35, and
 * {@code divider} is textSecondary at 36 alpha.
 *
 * <p>Two fields are ours beyond the app's. {@code fromCover} says whether the seed came off the
 * cover at all: the app's {@code wrap} passes the base provider through untouched when it was
 * not, and ours keeps that contract - a theme-seeded (no-cover or colour-from-cover-off) palette
 * leaves the menus and popups on plain theme colours, while the sheet itself is fully tinted in
 * every case. {@code neutral} keeps the Phase 76 answer to a colourless cover: the buttons go
 * grey like the app's, and the menu's active tint hands back to the theme accent instead of
 * reading as "the icon stayed grey".</p>
 */
public final class PlayerColors {

    public boolean dark;
    public boolean fromCover;
    /** True on a colourless seed: the roles render grey, and the menu's accent comes from the theme. */
    public boolean neutral;
    public int background;
    public int surfaceContainer;
    public int text;
    public int textSecondary;
    public int icon;
    public int accent;
    public int onAccent;
    public int tonal;
    public int onTonal;
    public int wave;
    public int track;
    public int buffer;
    public int divider;
    public final int[] glow = new int[4];

    private static final double[] GLOW_HUE_SHIFT = {0.0d, 50.0d, -35.0d, 0.0d};
    private static final float[] GLOW_TONE_DARK = {42.0f, 48.0f, 36.0f, 60.0f};
    private static final float[] GLOW_TONE_LIGHT = {78.0f, 84.0f, 74.0f, 88.0f};
    private static final double[] GLOW_COVER_TONE_DARK = {36.0d, 60.0d};
    private static final double[] GLOW_COVER_TONE_LIGHT = {72.0d, 88.0d};

    /**
     * A colourful-enough seed stays colourful: the old scheme's monochrome switch sat at HSV
     * saturation 0.12, and this is its HCT-chroma reading. Under it (or on the extractor's grey
     * {@code NEUTRAL_SEED}) {@link #neutral} renders the roles grey on purpose.
     */
    private static final double NEUTRAL_SEED_CHROMA = 12.0;

    public PlayerColors copy() {
        PlayerColors copy = new PlayerColors();
        copy.set(this);
        return copy;
    }

    public void set(PlayerColors other) {
        background = other.background;
        surfaceContainer = other.surfaceContainer;
        text = other.text;
        textSecondary = other.textSecondary;
        icon = other.icon;
        accent = other.accent;
        onAccent = other.onAccent;
        tonal = other.tonal;
        onTonal = other.onTonal;
        wave = other.wave;
        track = other.track;
        buffer = other.buffer;
        divider = other.divider;
        System.arraycopy(other.glow, 0, glow, 0, glow.length);
        dark = other.dark;
        fromCover = other.fromCover;
        neutral = other.neutral;
    }

    /**
     * The app's blend (:69-97) verbatim: every field ARGB-blends, {@code dark} flips at the
     * midpoint, and {@code fromCover} rides the arrival - between fades anything that asks about
     * cover derivation gets the answer it is heading toward. {@code neutral} rides the
     * destination from the first frame (our settle's always-destination ride, kept from the old
     * lerp): the menu's active tint is read between fades, and a fade into a colourless cover
     * should hand the accent back to the theme at once, not halfway.
     */
    public void blend(PlayerColors from, PlayerColors to, float t) {
        background = ColorUtils.blendARGB(from.background, to.background, t);
        surfaceContainer = ColorUtils.blendARGB(from.surfaceContainer, to.surfaceContainer, t);
        text = ColorUtils.blendARGB(from.text, to.text, t);
        textSecondary = ColorUtils.blendARGB(from.textSecondary, to.textSecondary, t);
        icon = ColorUtils.blendARGB(from.icon, to.icon, t);
        accent = ColorUtils.blendARGB(from.accent, to.accent, t);
        onAccent = ColorUtils.blendARGB(from.onAccent, to.onAccent, t);
        tonal = ColorUtils.blendARGB(from.tonal, to.tonal, t);
        onTonal = ColorUtils.blendARGB(from.onTonal, to.onTonal, t);
        wave = ColorUtils.blendARGB(from.wave, to.wave, t);
        track = ColorUtils.blendARGB(from.track, to.track, t);
        buffer = ColorUtils.blendARGB(from.buffer, to.buffer, t);
        divider = ColorUtils.blendARGB(from.divider, to.divider, t);
        for (int i = 0; i < glow.length; i++) {
            glow[i] = ColorUtils.blendARGB(from.glow[i], to.glow[i], t);
        }
        dark = t < 0.5f ? from.dark : to.dark;
        fromCover = (t >= 0.5f ? to : from).fromCover;
        neutral = to.neutral;
    }

    /**
     * The settle's dedupe read - the app's equalsTo (:99-101, its thirteen roles + glow + dark)
     * plus our two rides. Neutral rides it on purpose: a colourless cover's upgrade differs by
     * the flag alone, and that difference is what hands the accent back to the theme. fromCover
     * rides it too: {@link #wrap}'s passthrough is decided by the flag, so a palette that
     * re-derives identical from a different seed source must still re-apply to swap the menus
     * between the palette and the plain theme.
     */
    public boolean equalsTo(PlayerColors other) {
        return other != null
                && background == other.background
                && surfaceContainer == other.surfaceContainer
                && text == other.text
                && textSecondary == other.textSecondary
                && icon == other.icon
                && accent == other.accent
                && onAccent == other.onAccent
                && tonal == other.tonal
                && onTonal == other.onTonal
                && wave == other.wave
                && track == other.track
                && buffer == other.buffer
                && divider == other.divider
                && Arrays.equals(glow, other.glow)
                && dark == other.dark
                && neutral == other.neutral
                && fromCover == other.fromCover;
    }

    /**
     * The app's fromSeed (:133-154) verbatim - the tone table is the look the reader asked for:
     * background 10/98 cap 6, surfaceContainer 17/93 cap 8, text 93/10 cap 4, textSecondary
     * 70/44 cap 10, icon 90/14 cap 8, tonal 30/90 cap 24, track 24/90 cap 16, the accent pair
     * from getColorRoles, wave = the accent, buffer = track/wave at 0.35, divider =
     * textSecondary at 36. The glow is synthesized from the seed's LAB hue; a cover-derived
     * bind overlays the extractor's ranked set through {@link #setCoverGlow}.
     *
     * <p>Phase 149 F10: the result is a pure function of {@code (seed, dark, fromCover)} — the
     * plan's key named only {@code seed|dark}, but {@code fromCover} rides the result (the
     * equalsTo comparison and the neutral gate read it), so it is in the key. The tonal
     * pipeline (~12 LAB conversions through MaterialColors) re-ran 2-5× per switch for the
     * same triple. The cache stores a pristine copy and every read — hit or miss — hands out
     * an instance nothing else holds: PlayerColors is mutable (the palette glide blends the
     * standing instance in place, Phase 108), and a shared stored object would let one blend
     * corrupt every future read of the triple.
     */
    private static final LruCache<String, PlayerColors> SEED_COLORS = new LruCache<>(24);

    public static PlayerColors fromSeed(int seed, boolean dark, boolean fromCover) {
        String cacheKey = seed + "|" + dark + "|" + fromCover;
        PlayerColors cached = SEED_COLORS.get(cacheKey);
        if (cached != null) {
            return cached.copy();
        }
        PlayerColors colors = new PlayerColors();
        ColorRoles roles = MaterialColors.getColorRoles(seed, !dark);
        colors.dark = dark;
        colors.fromCover = fromCover;
        colors.neutral = seed == CoverColorExtractor.NEUTRAL_SEED
                || Hct.fromInt(seed).getChroma() < NEUTRAL_SEED_CHROMA;
        colors.background = ColorTones.withTone(seed, dark ? 10.0f : 98.0f, 6.0d);
        colors.surfaceContainer = ColorTones.withTone(seed, dark ? 17.0f : 93.0f, 8.0d);
        colors.text = ColorTones.withTone(seed, dark ? 93.0f : 10.0f, 4.0d);
        colors.textSecondary = ColorTones.withTone(seed, dark ? 70.0f : 44.0f, 10.0d);
        colors.icon = ColorTones.withTone(seed, dark ? 90.0f : 14.0f, 8.0d);
        colors.accent = roles.getAccent();
        colors.onAccent = roles.getOnAccent();
        colors.tonal = ColorTones.withTone(seed, dark ? 30.0f : 90.0f, 24.0d);
        colors.onTonal = ColorTones.withTone(seed, dark ? 90.0f : 30.0f, dark ? 24.0d : 40.0d);
        colors.wave = roles.getAccent();
        int trackColor = ColorTones.withTone(seed, dark ? 24.0f : 90.0f, 16.0d);
        colors.track = trackColor;
        colors.buffer = ColorUtils.blendARGB(trackColor, colors.wave, 0.35f);
        colors.divider = ColorUtils.setAlphaComponent(colors.textSecondary, 36);
        colors.setGlow(seed);
        SEED_COLORS.put(cacheKey, colors.copy());
        return colors;
    }

    private void setGlow(int seed) {
        double[] lab = new double[3];
        ColorUtils.colorToLAB(seed, lab);
        double chroma = Math.min(Math.hypot(lab[1], lab[2]), 70.0d);
        double hue = Math.atan2(lab[2], lab[1]);
        for (int i = 0; i < glow.length; i++) {
            double angle = Math.toRadians(GLOW_HUE_SHIFT[i]) + hue;
            glow[i] = ColorUtils.LABToColor(dark ? GLOW_TONE_DARK[i] : GLOW_TONE_LIGHT[i],
                    Math.cos(angle) * chroma, chroma * Math.sin(angle)) | 0xff000000;
        }
    }

    /**
     * The app's setCoverGlow (:167-176) verbatim: the extractor's ranked swatch colours clamp
     * into the visible band (lightness 36-60 dark / 72-88 light, chroma 70) and take over the
     * synthesized set - the glow reads like the cover, not like its seed.
     */
    public void setCoverGlow(int[] coverGlow) {
        double[] lab = new double[3];
        double[] band = dark ? GLOW_COVER_TONE_DARK : GLOW_COVER_TONE_LIGHT;
        for (int i = 0; i < glow.length && i < coverGlow.length; i++) {
            ColorUtils.colorToLAB(coverGlow[i], lab);
            double chroma = Math.hypot(lab[1], lab[2]);
            double scale = chroma > 70.0d ? 70.0d / chroma : 1.0d;
            glow[i] = ColorUtils.LABToColor(Math.max(band[0], Math.min(band[1], lab[0])),
                    lab[1] * scale, lab[2] * scale) | 0xff000000;
        }
    }

    public static boolean isDark(Theme.ResourcesProvider resourcesProvider) {
        if (resourcesProvider != null) {
            try {
                return resourcesProvider.isDark();
            } catch (Throwable ignored) {
            }
        }
        try {
            return Theme.isCurrentThemeDark();
        } catch (Throwable ignored) {
        }
        try {
            int bg = Theme.getColor(Theme.key_windowBackgroundGray, resourcesProvider);
            if (Color.alpha(bg) == 0) {
                bg = Theme.getColor(Theme.key_dialogBackground, resourcesProvider);
            }
            if (Color.alpha(bg) == 0) {
                bg = Theme.getColor(Theme.key_windowBackgroundWhite, resourcesProvider);
            }
            return ColorUtils.calculateLuminance(bg) < 0.5;
        } catch (Throwable ignored) {
        }
        return false;
    }

    public static int themeSeed(Theme.ResourcesProvider resourcesProvider) {
        boolean dark = isDark(resourcesProvider);

        if (Build.VERSION.SDK_INT >= 31 && ApplicationLoader.applicationContext != null) {
            try {
                if (Theme.isCurrentThemeMonet()) {
                    int id = ApplicationLoader.applicationContext.getResources().getIdentifier(dark ? "system_accent1_200" : "system_accent1_600", "color", "android");
                    if (id != 0) {
                        int c = ApplicationLoader.applicationContext.getColor(id);
                        if (Color.alpha(c) != 0) {
                            return c | 0xff000000;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        try {
            Theme.ThemeInfo curTheme = Theme.getCurrentTheme();
            if (curTheme != null) {
                Theme.ThemeAccent accent = curTheme.getAccent(false);
                if (accent != null && accent.accentColor != 0) {
                    float lum = (float) ColorUtils.calculateLuminance(accent.accentColor);
                    if ((!dark || lum <= 0.8f) && (dark || lum >= 0.15f)) {
                        return accent.accentColor | 0xff000000;
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        int[] candidateKeys = new int[]{
                Theme.key_windowBackgroundWhiteBlueText,
                Theme.key_featuredStickers_addButton,
                Theme.key_inappPlayerPlayPause,
                Theme.key_chat_outBubble,
                Theme.key_chats_actionBackground
        };

        for (int key : candidateKeys) {
            int c = Theme.getColor(key, resourcesProvider);
            if (Color.alpha(c) != 0) {
                float lum = (float) ColorUtils.calculateLuminance(c);
                if ((!dark || lum <= 0.8f) && (dark || lum >= 0.15f)) {
                    return c | 0xff000000;
                }
            }
        }

        return dark ? 0xff2b2b2b : 0xffe0e0e0;
    }

    public static int noCoverSeed(Theme.ResourcesProvider resourcesProvider) {
        if (Build.VERSION.SDK_INT >= 31 && ApplicationLoader.applicationContext != null) {
            try {
                int id = ApplicationLoader.applicationContext.getResources().getIdentifier("system_accent1_500", "color", "android");
                if (id != 0) {
                    int c = ApplicationLoader.applicationContext.getColor(id);
                    if (Color.alpha(c) != 0) {
                        return c | 0xff000000;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return themeSeed(resourcesProvider);
    }

    public static int fallbackSeed(Theme.ResourcesProvider resourcesProvider) {
        return themeSeed(resourcesProvider);
    }

    public boolean lightStatusBar() {
        return ColorUtils.calculateLuminance(background) > 0.5;
    }

    public int scrim() {
        return dark ? 0x8c000000 : 0x52000000;
    }

    public int shadow() {
        return dark ? 0xff000000 : ColorUtils.blendARGB(accent, Color.BLACK, 0.4f);
    }

    public int ripple() {
        return ColorUtils.setAlphaComponent(text, 0x1f);
    }

    /**
     * The app's wrap (:212-214) verbatim: a palette not derived from the cover passes the base
     * provider straight through - the menus and popups keep plain theme colours on a no-cover or
     * colour-from-cover-off track, part of the look. A cover-derived palette projects the ~40-key
     * override table instead, so every child surface reads the cover's colours without knowing
     * the palette exists.
     */
    public Theme.ResourcesProvider wrap(Theme.ResourcesProvider resourcesProvider) {
        return !fromCover ? resourcesProvider : new CoverResourcesProvider(resourcesProvider, buildOverrides(), dark);
    }

    /**
     * The app's buildOverrides (:256-301) verbatim, plus two keys ours reads and the app's table
     * never names - key_dialogTextGray2 (our popups' secondary text) mapped to textSecondary and
     * key_windowBackgroundGray (the sectioned sheets' background) mapped to surfaceContainer -
     * so surfaces the app never opens under this provider still speak the palette instead of
     * falling through to the theme.
     */
    private SparseIntArray buildOverrides() {
        SparseIntArray overrides = new SparseIntArray();
        overrides.put(Theme.key_dialogBackground, background);
        overrides.put(Theme.key_windowBackgroundWhite, background);
        overrides.put(Theme.key_player_background, background);
        overrides.put(Theme.key_dialogTextBlack, text);
        overrides.put(Theme.key_windowBackgroundWhiteBlackText, text);
        overrides.put(Theme.key_windowBackgroundWhiteGrayText, textSecondary);
        overrides.put(Theme.key_windowBackgroundWhiteGrayText2, textSecondary);
        overrides.put(Theme.key_player_actionBarTitle, text);
        overrides.put(Theme.key_player_time, textSecondary);
        overrides.put(Theme.key_player_button, icon);
        overrides.put(Theme.key_player_buttonActive, accent);
        overrides.put(Theme.key_player_progress, wave);
        overrides.put(Theme.key_player_progressBackground, track);
        overrides.put(Theme.key_featuredStickers_addButton, accent);
        overrides.put(Theme.key_featuredStickers_addButtonPressed, accent);
        overrides.put(Theme.key_featuredStickers_buttonText, onAccent);
        overrides.put(Theme.key_actionBarDefaultSubmenuBackground, surfaceContainer);
        overrides.put(Theme.key_actionBarDefaultSubmenuItem, text);
        overrides.put(Theme.key_actionBarDefaultSubmenuItemIcon, textSecondary);
        overrides.put(Theme.key_groupcreate_sectionText, textSecondary);
        overrides.put(Theme.key_actionBarDefaultSubmenuSeparator, ColorUtils.setAlphaComponent(textSecondary, 24));
        overrides.put(Theme.key_listSelector, ColorUtils.setAlphaComponent(text, 20));
        overrides.put(Theme.key_dialogButtonSelector, ColorUtils.setAlphaComponent(text, 20));
        overrides.put(Theme.key_divider, divider);
        overrides.put(Theme.key_windowBackgroundWhiteBlueText4, accent);
        overrides.put(Theme.key_chat_inLoader, accent);
        overrides.put(Theme.key_chat_inMediaIcon, onAccent);
        overrides.put(Theme.key_chat_inLoaderSelected, accent);
        overrides.put(Theme.key_chat_inMediaIconSelected, onAccent);
        overrides.put(Theme.key_chat_inAudioProgress, background);
        overrides.put(Theme.key_chat_inAudioSelectedProgress, background);
        overrides.put(Theme.key_dialogEmptyImage, textSecondary);
        overrides.put(Theme.key_dialogEmptyText, textSecondary);
        overrides.put(Theme.key_emptyListPlaceholder, textSecondary);
        overrides.put(Theme.key_progressCircle, accent);
        overrides.put(Theme.key_dialogSearchBackground, surfaceContainer);
        overrides.put(Theme.key_dialogSearchHint, textSecondary);
        overrides.put(Theme.key_dialogSearchIcon, textSecondary);
        overrides.put(Theme.key_dialogSearchText, text);
        // Ours beyond the app's table - see the javadoc.
        overrides.put(Theme.key_dialogTextGray2, textSecondary);
        overrides.put(Theme.key_windowBackgroundGray, surfaceContainer);
        int red = ColorTones.withTone(-1754827, dark ? 68.0f : 46.0f, 80.0d);
        overrides.put(Theme.key_text_RedRegular, red);
        overrides.put(Theme.key_text_RedBold, red);
        return overrides;
    }

    /**
     * The app's CoverResourcesProvider (:303-347) verbatim: a WrappedResourceProvider over the
     * override map. getColor needs no override - the base class consults the map itself on both
     * the 12.x and the 13.1.1 host (the app's own subclass relies on exactly that); the OrDefault
     * and CurrentColor variants do not, so they are overridden here.
     */
    public static final class CoverResourcesProvider extends WrappedResourceProvider {
        private final Theme.ResourcesProvider base;
        private final boolean dark;
        private final Paint dividerPaint;

        public CoverResourcesProvider(Theme.ResourcesProvider resourcesProvider, SparseIntArray sparseIntArray, boolean dark) {
            super(resourcesProvider);
            this.dividerPaint = new Paint();
            this.base = resourcesProvider;
            this.dark = dark;
            this.sparseIntArray = sparseIntArray;
        }

        @Override
        public int getColorOrDefault(int key) {
            int index = sparseIntArray.indexOfKey(key);
            return index >= 0 ? sparseIntArray.valueAt(index) : super.getColorOrDefault(key);
        }

        @Override
        public int getCurrentColor(int key) {
            int index = sparseIntArray.indexOfKey(key);
            return index >= 0 ? sparseIntArray.valueAt(index) : super.getCurrentColor(key);
        }

        @Override
        public Paint getPaint(String paintKey) {
            if ("paintDivider".equals(paintKey)) {
                dividerPaint.setColor(Theme.getColor(Theme.key_divider, this));
                return dividerPaint;
            }
            return super.getPaint(paintKey);
        }

        @Override
        public boolean isDark() {
            return dark;
        }

        @Override
        public boolean isMonet() {
            return base != null ? base.isMonet() : Theme.isCurrentThemeMonet();
        }
    }
}
