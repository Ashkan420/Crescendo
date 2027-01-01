package crescendo.player;

/**
 * The motion half of the lyrics renderer: every curve, spring and threshold the mobile renderer
 * uses, in one place so the drawing code only asks questions about time.
 *
 * <p>The values are not tuned here. They are the constants of
 * {@code lyrics/spicy/animation/AppleMusicMotion.kt} and {@code LyricsAnimator.kt}; the comment on
 * each one names the mobile constant it came from. A line's opacity and its line-mode scale are
 * pure functions of their tweens' clocks, and a word's wipe position of the playback clock, so a
 * seek lands where playing through would; the word springs are the one stateful motion, and a
 * seek glides across them the way the app's do.
 */
final class LyricsMotion {

    private LyricsMotion() {
    }

    // --- Apple Music motion -------------------------------------------------------------------

    // --- Letters -------------------------------------------------------------------------------

    /**
     * A word is sung letter by letter once it is held this long, whatever its length
     * (LetterSynthesizer.isLetterCapable, :95 - the reference has no upper bound, so an elongated
     * "sayin'" gets it as much as a short "I"), and never in an RTL script, whose letters join.
     */
    static final long LETTER_MIN_MS = 1000L;
    /** A word's letters finish this much before the word does (LetterSynthesizer, :122). */
    static final long LETTER_SUNG_TRIM_MS = 250L;
    /** A letter's lift is applied twice over (LyricsRenderer.kt:414). */
    static final float LETTER_Y_SCALE = 2f;
    /**
     * A letter's halo: blur {@code 4 + 8 * glow} CSS px at up to 80% (LyricsRenderer.kt:423-426
     * at v0.20.1). Was {@code 4 + 12} at 185% - the reference lowered both with the letters'
     * own timing (upstream 0742e0c: "a stronger glow sat at full alpha for most of each letter").
     */
    static final float LETTER_GLOW_BASE_CSS_PX = 4f;
    static final float LETTER_GLOW_SPAN_CSS_PX = 8f;
    static final float LETTER_GLOW_ALPHA = 0.8f;
    /**
     * A letter's halo is full this far into the letter, and starts to fade at this point of its
     * span to the word's end (LyricsAnimator.kt:96-97 at v0.20.1: LETTER_GLOW_RISE and
     * LETTER_GLOW_HOLD_UNTIL; the hold is the word glow's own plateau end).
     */
    static final float LETTER_GLOW_RISE = 0.15f;
    static final float LETTER_GLOW_HOLD_UNTIL = 0.6f;
    /** How fast the halo falls away with distance from the sung letter (LyricsAnimator.kt:921). */
    static final float LETTER_GLOW_FALLOFF = 0.9f;
    /**
     * How fast a letter's scale and lift targets fall away with distance from the letter being
     * sung: {@code 1 / (1 + d^2.8)} (LyricsAnimator.kt:920), steeper than the halo's own falloff,
     * so the swell belongs to the letter being sung and its neighbours carry it only part way.
     */
    static final float LETTER_POSE_FALLOFF = 2.8f;
    /** Glow-spline input for a sung letter of a word that has no active letter (:106). */
    static final float SUNG_LETTER_GLOW = 0.2f;
    /** The three states a letter's halo is read in (LyricsAnimator.elementState). */
    static final int LETTER_NOT_SUNG = 0;
    static final int LETTER_ACTIVE = 1;
    static final int LETTER_SUNG = 2;

    /**
     * The syllable fill's gradient, the CSS model every word and letter is drawn through
     * (drawWipeText, LyricsRenderer.kt:24-109): {@code linear-gradient(bright stop1%, dim stop2%)}
     * with {@code stop2 = stop1 + 20%}, both percentages of the word's full width, never
     * renormalized to a letter's own. The position runs over the word's window from
     * {@link #WIPE_POSITION_START} to 1 - a 1.2 span, the word's own 0..1 plus the band's width -
     * with the stops flat-clamped dim before and bright after. A word's position is linear
     * through its window (animateWord, LyricsAnimator.kt:782); the letter being sung fills
     * through {@link #easeSinOut} instead, and every other letter of a held word holds its flat
     * end (animateLetters, :938-946).
     */
    static final float WIPE_POSITION_START = -0.2f;
    static final float WIPE_POSITION_SPAN = 1.2f;
    /** The transition band's width, a fifth of the word (drawWipeText's {@code stop2 = stop1 + 20}). */
    static final float WORD_SWEEP_BAND = 0.2f;

    /**
     * The word fill's dim and lit stops - the app's {@code gradientAlphaDim} 0.5 (RenderConfig
     * .kt:48) and a lit stop of full white, measured: the reader's app's sung glyphs read
     * saturated next to ours (the 2026-10-29 side-by-side found hundreds of pixels past
     * min-channel 230 where our 0.85 first cut kept none), so the lit stop went back to 1.0
     * after that cut capped it at the reference's non-Simple {@code gradientAlphaBright} 0.85
     * (RenderConfig.kt:46's {@code if (simpleLyricsMode) 1f else 0.85f}) and read visibly
     * dimmer. A word's unsung side clamps flat to the dim stop and its sung side settles
     * continuously down from the lit stop as its line finishes.
     *
     * <p>Re-measured 2026-10-30 with the halo under the fill (Phase 89 Part B's gate): 0.85
     * over the under-halo still topped at min-channel 214 with no pixel past 230, where the
     * app's sung word on the same beat of Color Your Night reached ~240 with 329 past 230 on
     * the word row - the halo's blur spreads around the thin strokes and keeps almost nothing
     * under them, where the app's Shadow holds roughly 0.6 there. The measured full white
     * stands as a recorded divergence: the fill rides hotter than the reference's 0.85 to land
     * where the reader's app actually reads.
     */
    static final float DIM_ALPHA = 0.5f;
    static final float BRIGHT_ALPHA = 1.0f;

    /**
     * The share of its line's own alpha a supplement (a translation or a romanization) keeps, from
     * TranslationRenderer.drawTranslationText's fixed supplement dimmer (:57, :60): every
     * supplement draws White at its line's paint-plan alpha times this, so it can never outshine
     * the line it sits under. Ours drew a Phase 3 pair instead — onSurfaceVariant at a flat 0.85,
     * brighter than its own unread line (Phase 83's report).
     */
    static final float SUPPLEMENT_ALPHA = 0.65f;

    /**
     * A background vocal's word fill dim and lit stops - the app's own pair applied at the word
     * (drawStandardWord, LyricsRenderer.kt:509-510; RenderConfig.kt:20 "Background vocals keep
     * 0.6"), where the plugin used to stack the art layer's 0.4/0.75 on the line under the lead
     * words' pair, two Apples on the same glyph (Phase 85).
     */
    static final float WORD_BG_DIM_ALPHA = 0.3f;
    static final float WORD_BG_BRIGHT_ALPHA = 0.6f;

    /**
     * The Apple Music style's background line is done opening or folding once this close and this
     * slow, and the spring snaps onto its goal there, so the drawn row rests exactly where the
     * aim already says it will (LyricsAnimator.kt companion PRESENCE_SETTLE).
     */
    static final float PRESENCE_SETTLE = 0.0005f;

    // The background vocals' own spring (BACKGROUND_SPRING_FREQUENCY 1.2328 / DAMPING 1f, a
    // critically damped ~0.8 s settle, AppleMusicMotion.BACKGROUND_SPRING_STIFFNESS 60f) is
    // retired with 0580c6a: open and fold now step on the scroll's own spring
    // (SCROLL_FREQUENCY_HZ / SCROLL_DAMPING below), stepped with it. The rows below then move
    // once - a slower open would let the scroll carry them past their place and push them back
    // after.

    /**
     * A background vocal's opacity for how far open it is: it shows only once its room has
     * mostly opened, and is gone before it closes, so it is never squeezed half visible
     * (AppleMusicMotion.backgroundAlpha, :203-206).
     */
    static float backgroundAlpha(float presence) {
        float x = clamp01((presence - 0.3f) / 0.7f);
        return x * x * (3f - 2f * x);
    }


    /** Lines that are not active are drawn slightly smaller. */
    static final float INACTIVE_SCALE = 0.98f;
    static final float ACTIVE_LINE_SCALE = 1.05f;

    /**
     * The line transition's duration (LyricsAnimator.kt:147, ".line" opacity and line-synced scale
     * transition: 0.2s): a line's opacity eases over it with {@link #OPACITY_EASING} and line
     * mode's active scale with {@link #SCALE_EASING}, both through {@code Tween} - the Spicy
     * style's own transition, where the Apple style's exponential 700 ms approach
     * (AppleMusicMotion.OPACITY_MS) used to run (Phase 80). The lit tween's rise runs on it too
     * (Phase 87) - the supplement share, the sung word's lit stop and a line-synced row's UNLIT
     * share all read that tween - so this is the fade a reached line's translation comes in on.
     */
    static final int LINE_TRANSITION_MS = 200;
    static final int SCALE_IN_MS = 500;
    static final int SCALE_OUT_MS = 700;

    /**
     * A sung word's own halo, from LyricsRenderer.kt:490 - blur {@code 4 + 2 * glow} CSS px at
     * {@code 0.35 * glow} - which is what makes the line read as lit rather than merely bright.
     */
    static final float WORD_GLOW_BASE_CSS_PX = 4f;
    static final float WORD_GLOW_SPAN_CSS_PX = 2f;
    static final float WORD_GLOW_ALPHA = 0.35f;

    /**
     * The reference's Spicy styles blur a line this many desktop px per line of distance from
     * the active one (LyricsAnimator.applyBlur, LyricsAnimator.kt:817-823, the desktop's
     * Shared.ts model). The Apple style's em ladder is a different model; this is the one the
     * reader watches.
     */
    static final float BLUR_PX_PER_LINE = 1.25f;
    /** The ladder's cap, the desktop's own expression (= 6.83125 desktop px). */
    static final float BLUR_MAX_PX = 1.25f * 5f + 1.25f * 0.465f;

    static final int BLUR_FADE_MS = 500;

    static final int LINE_SETTLE_MS = 600;

    /** The background layer's share of the cover gradient. */
    static final float BACKGROUND_SIZE = 0.7f;
    static final float BACKGROUND_FOLDED_SCALE = 0.96f;
    static final float BACKGROUND_FOLDED_SHIFT = 0.3f;
    /** Radians per second the background art rotates. */
    static final float ROTATION_SPEED = 0.25f;

    static final float STAGGER_S = 0.05f;
    static final int STAGGER_STEPS = 4;

    /**
     * The staggered scroll's trail tuning (Phase 128, ScrollTrail.kt): a scroll to a line sets the
     * delays' direction, and a frame's own movement takes it back only after this long - the
     * reference's SETTLE_NANOS (1.5 s), "longer than a scroll to the next line takes, with the
     * last late line behind it", which is also what lets a drag take the direction over.
     */
    static final float TRAIL_SETTLE_S = 1.5f;
    /** The trail keeps "catching up" while the view moved more than this over the longest delay
     *  (ScrollTrail.catchingUp's 0.25 px); under it every row draws at the current scroll and the
     *  trail does no work - the Phase 65A rest stop still ends the loop when idle. */
    static final float TRAIL_CATCHUP_PX = 0.25f;
    /**
     * How fast the stagger's peel dissolves and rebuilds, per second (Phase 128 walk r2): the
     * peel amount eases toward its target at this rate, so standing it down for an interlude's
     * transition - or for the reader's hand on the list - walks the late rows back to the
     * present instead of jumping them, and the walk-in after never replays the history the
     * dissolve covered. Upstream has no such gate at all; this is ours, from the reader's two
     * walk reports. 8/s lands a full dissolve in ~375 ms - well inside the 400 ms collapse, so
     * the snap-shut always plays with the peel already gone.
     */
    static final float TRAIL_PEEL_RATE = 8f;
    /**
     * How fast the trail's effective reference place eases toward the row scrolled to, per
     * second (Phase 128 walk r5). A reference change recomputes every row's delay at once, and
     * at a break the place jumps two rows - a moving list would step the late rows by the
     * movement over the changed delay. Eased, the delays glide. Upstream steps it; ours eases
     * because the peel now runs through interlude transitions (the smoothed shift landing
     * made that possible) and the flip is no longer hidden behind a gate.
     */
    static final float TRAIL_REFERENCE_RATE = 8f;

    /** After this long without a syllable change the line is considered settled. */
    static final int APPLE_SETTLE_MS = 15000;

    static final float REFERENCE_LYRIC_SIZE_CSS_PX = 56f;

    /**
     * An interlude row's height: it opens as the break becomes current (300 ms) and dips closed
     * 400 ms ahead of the singing returning, starting 500 ms before the break ends - the reference
     * animates the row rather than reserving it, which is what keeps the list's rhythm even
     * (LyricsAnimator.animateInterludeScale, DOT_GROUP_EXPANSION_MS / DOT_GROUP_COLLAPSE_MS /
     * PRE_HIDDEN_DOT_LINE_MS).
     */
    static final int DOT_GROUP_EXPANSION_MS = 300;
    static final int DOT_GROUP_COLLAPSE_MS = 400;
    static final long PRE_HIDDEN_DOT_LINE_MS = 500L;

    /**
     * One dot's spring tuning (LyricsAnimator.kt:91-99): the scale chase is the slowest and the
     * least damped, which is the pop's overshoot; the lift is quick and loose; the halo and the
     * fill share the reference's 1 Hz / 0.5 pair.
     */
    static final float DOT_SCALE_FREQUENCY = 0.7f;
    static final float DOT_SCALE_DAMPING = 0.6f;
    static final float DOT_Y_OFFSET_FREQUENCY = 1.25f;
    static final float DOT_Y_OFFSET_DAMPING = 0.4f;
    static final float DOT_GLOW_FREQUENCY = 1f;
    static final float DOT_GLOW_DAMPING = 0.5f;
    static final float DOT_OPACITY_FREQUENCY = 1f;
    static final float DOT_OPACITY_DAMPING = 0.5f;
    /** The break's own line fades in and out over this (MUSICAL_LINE_TRANSITION_MS, :145/:676). */
    static final int DOT_LINE_FADE_MS = 140;
    /**
     * Each dot's window is a third of the break shortened by this much
     * (INTERLUDE_TIME_PADDING_MS = -550, LyricsTimelineBuilder.kt:53; the animator's own copy at
     * LyricsAnimator.kt:1021-1025), so the last dot finishes rising 550 ms before the singing
     * returns - just before the group starts collapsing.
     */
    static final long DOT_TIME_PADDING_MS = 550L;
    /**
     * The dot group's collapse curve (Mixed.css {@code .pre-hidden .dotGroup}, ported verbatim
     * from LyricsAnimator.DOT_COLLAPSE_STOPS, :129-134): x, y pairs, piecewise-linear between
     * them. The y values dip below 0, so a 1→0 tween eased with it first swells past its start -
     * the group grows about 19% - and then snaps shut; the draw clamps the scale at 0 and 1.3 to
     * keep that visible without mirroring the dots (LyricsRenderer.kt:247-250).
     */
    static final float[] DOT_COLLAPSE_STOPS = {
            0f, 0f, 0.094f, -0.006f, 0.18f, -0.029f, 0.433f, -0.157f,
            0.514f, -0.185f, 0.559f, -0.189f, 0.6f, -0.182f, 0.639f, -0.163f,
            0.676f, -0.133f, 0.723f, -0.074f, 0.767f, 0.006f, 0.85f, 0.238f,
            0.927f, 0.566f, 1f, 1f,
    };

    /** The three easing curves the mobile renderer names. */
    static final float[] CSS_EASE = {0.25f, 0.1f, 0.25f, 1f};
    static final float[] OPACITY_EASING = {0.61f, 1f, 0.88f, 1f};
    static final float[] SCALE_EASING = {0.37f, 0f, 0.63f, 1f};

    // --- Scrolling ------------------------------------------------------------------------

    /**
     * The three scroll styles the app has (ScrollManager.kt:72-95, 231-268). Apple Music uses
     * its own spring, Smooth Scrolling its 1 Hz critically damped one, and the glide is
     * Chromium's programmatic scroll animation - the app's motion when neither of those is on.
     */
    static final int SCROLL_STYLE_GLIDE = 0;
    static final int SCROLL_STYLE_SMOOTH = 1;
    static final int SCROLL_STYLE_APPLE = 2;

    /** Apple Music's scroll spring (AppleMusicMotion.SCROLL_FREQUENCY_HZ / SCROLL_DAMPING). */
    static final float SCROLL_FREQUENCY_HZ = 1.5915494f;
    static final float SCROLL_DAMPING = 0.9f;
    /** Smooth Scrolling's: 1 Hz and critically damped, so it never overshoots (ScrollManager.kt:305). */
    static final float SMOOTH_SCROLL_FREQUENCY = 1f;
    static final float SMOOTH_SCROLL_DAMPING = 1f;
    /**
     * The glide's: at most 90 frames of 1/60 s on cubic-bezier(0.4, 0, 0, 1), which are
     * Chrome's programmatic scroll animation defaults (ScrollManager.kt:297-303). The 56 px
     * reference lyric size is the one the renderer already converts blur through.
     */
    static final float MAX_GLIDE_FRAMES = 90f;
    static final float[] GLIDE_EASING = {0.4f, 0f, 0f, 1f};

    // --- Line mode ----------------------------------------------------------------------------

    /**
     * The bright and dim halves of a line-mode sweep, from RenderConfig's
     * {@code gradientAlphaBright} (0.85) and {@code lineGradientAlphaDim} (0.35). They are not the
     * word alphas above: a line fills as one block, not letter by letter. The bright half keeps
     * the reference's default-branch 0.85 on purpose - the measured lit-stop correction above
     * (Phase 85) covered the word and text-row fills, whose app ink saturates; no line-synced
     * side-by-side has said whether the sweep should follow, so it waits for one.
     */
    static final float GRADIENT_ALPHA_BRIGHT = 0.85f;
    static final float LINE_GRADIENT_ALPHA_DIM = 0.35f;

    /**
     * The share of a line's full height its sweep feathers across. The reference draws the band
     * as {@code [p, p + 20]} percent of the line height (LyricsRenderer.drawVerticalWipeText,
     * :190-191), which is why a wrapped line fills as one rectangle rather than row by row.
     */
    static final float LINE_SWEEP_BAND = 0.20f;

    /**
     * Line mode's whole-line glow spring: 1 Hz, 0.5 damped (LyricsAnimator
     * LINE_GLOW_FREQUENCY / LINE_GLOW_DAMPING). The word glow above is a different spring at
     * 1.18 Hz; a line-mode line uses this one.
     */
    static final float LINE_GLOW_FREQUENCY = 1f;
    static final float LINE_GLOW_DAMPING = 0.5f;

    /**
     * {@code lineGlowSpline} in LyricsAnimator: {@code spline(0f to 0f, 0.5f to 1f, 1f to 0f)}.
     * The halo peaks at the middle of the line and is gone by its end, so a sung line blooms and
     * releases instead of holding a fixed glow. Interpolated linearly between those three points.
     */
    static float lineGlowSpline(float progress) {
        float p = clamp01(progress);
        return p < 0.5f ? p * 2f : (1f - p) * 2f;
    }

    /**
     * One desktop CSS pixel of effect, in device pixels at {@code sizePx}
     * (LyricsRenderer.cssPx, :327): the lyric size over the 56 px reference size the effects were
     * tuned at, and nothing else. An effect keeps the same size next to the letters as it has on a
     * desktop page, whatever the density.
     */
    static float cssPx(float sizePx) {
        return sizePx / REFERENCE_LYRIC_SIZE_CSS_PX;
    }

    // --- Small helpers ------------------------------------------------------------------------

    static float clamp(float value, float min, float max) {
        return value < min ? min : (value > max ? max : value);
    }

    static float clamp01(float value) {
        return value < 0f ? 0f : (value > 1f ? 1f : value);
    }

    /** The CSS {@code ease-out} curve: fast start, long settle. */
    static float smoothstep(float t) {
        float x = clamp01(t);
        return x * x * (3f - 2f * x);
    }

    /**
     * The reference's {@code easeSinOut} (LyricsAnimator.kt:1126): {@code sin(t * PI / 2)}. The
     * letter being sung fills through it, so its flip starts fast and eases into the flat bright
     * it hands the next letter. Callers pass a clamped progress, as the reference's do.
     */
    static float easeSinOut(float t) {
        return (float) Math.sin(t * (Math.PI / 2f));
    }

    static float lerp(float from, float to, float t) {
        return from + (to - from) * t;
    }

    /** How far through a word or line {@code now} is, clamped to 0..1. */
    static float progress(long startMs, long endMs, long nowMs) {
        return progress(startMs, endMs, nowMs, 0f);
    }

    /**
     * The same, but a zero-length word is treated as fully sung rather than divided by zero; the
     * {@code leadMs} is how far before its start a word begins to light, which only the lead-in
     * of the very first word uses.
     */
    static float progress(long startMs, long endMs, long nowMs, float leadMs) {
        long span = endMs - startMs;
        if (span <= 0L) {
            return nowMs >= startMs ? 1f : 0f;
        }
        float p = (nowMs - startMs + leadMs) / (float) span;
        return clamp01(p);
    }

    /**
     * Distance blur in desktop px for a line {@code distance} places from the active one: the
     * active line and the anchor are sharp, every other line linear in its distance, capped
     * (LyricsAnimator.applyBlur, LyricsAnimator.kt:817-823).
     */
    static float spicyBlurPx(int distance) {
        return Math.min(Math.abs(distance) * BLUR_PX_PER_LINE, BLUR_MAX_PX);
    }

    /**
     * What a line that has already been sung keeps while "Keep finished lines white" is on: full
     * strength.
     *
     * <p>That switch defaults on, a deliberate difference from the reference. The app settles a
     * finished line back to grey along with the ones still to come; the reader asked for the
     * opposite: once a line has been sung it stays white, because that is the state a
     * scrolled-back lyric should be in (Phase 47). It moves nothing else — lines still to come sit
     * at the flat level below in both switch states, so only the heard lines answer a flip
     * (Phase 83).
     */
    static final float READ_OPACITY = 1f;

    /**
     * The level of every line that is not white — heard or still to come, in both states of
     * "Keep finished lines white": the reference's own flat level ({@code opacityNotSung} 0.51,
     * RenderConfig.kt:53; it spends no distance term on a line's opacity and no resting term on
     * the switch), so a heard line and one still to come read the same. The distance ladder the
     * switch used to run under itself mixed the app's two style families and shifted the whole
     * panel on a flip; it is gone (Phase 83).
     */
    static final float QUIET_OPACITY = 0.51f;

    // --- Word rise ----------------------------------------------------------------------------

    /**
     * A critically damped spring's step, 0 → 1, settling over about {@code response} seconds
     * (AppleMusicMotion.springProgress, :36).
     *
     * <p>Closed form rather than a stepped spring, so a seek lands on the same pose a play-through
     * would: nothing about this motion depends on how it was reached.
     */
    static float springProgress(float t, float response) {
        if (t <= 0f) {
            return 0f;
        }
        if (Float.isInfinite(t)) {
            return 1f;
        }
        float phase = 2f * (float) Math.PI * t / Math.max(0.001f, response);
        return 1f - (1f + phase) * (float) Math.exp(-phase);
    }

    /**
     * A natural cubic spline over (time, value) points: the reference's CubicSplineInterpolator, a
     * port of the "cubic-spline" npm package. Its coefficients are solved once, when the constant
     * below is built, so reading a value while drawing allocates nothing.
     */
    static final class Spline {
        private final float[] xs;
        private final float[] ys;
        private final float[] ks;

        Spline(float[] x, float[] y) {
            xs = x;
            ys = y;
            ks = coefficients(x, y);
        }

        /** The spline at {@code t}, clamped to its ends. */
        float at(float t) {
            float clamped = Math.max(xs[0], Math.min(xs[xs.length - 1], t));
            int i = 1;
            while (i < xs.length - 1 && xs[i] < clamped) {
                i++;
            }
            int seg = i - 1;
            float dx = xs[seg + 1] - xs[seg];
            if (dx == 0f) {
                return ys[seg];
            }
            float localT = (clamped - xs[seg]) / dx;
            float a = ks[seg] * dx - (ys[seg + 1] - ys[seg]);
            float b = -ks[seg + 1] * dx + (ys[seg + 1] - ys[seg]);
            return (1f - localT) * ys[seg] + localT * ys[seg + 1]
                    + localT * (1f - localT) * (a * (1f - localT) + b * localT);
        }

        /** Second derivatives per point, by the tridiagonal algorithm, with free ends. */
        private static float[] coefficients(float[] xs, float[] ys) {
            int n = xs.length;
            float[] ks = new float[n];
            if (n == 2) {
                float slope = (ys[1] - ys[0]) / (xs[1] - xs[0]);
                ks[0] = slope;
                ks[1] = slope;
                return ks;
            }
            float[] a = new float[n];
            float[] b = new float[n];
            float[] c = new float[n];
            float[] d = new float[n];
            a[0] = 0f;
            b[0] = 2f / (xs[1] - xs[0]);
            c[0] = 1f / (xs[1] - xs[0]);
            d[0] = 3f * (ys[1] - ys[0]) / ((xs[1] - xs[0]) * (xs[1] - xs[0]));
            for (int i = 1; i < n - 1; i++) {
                float dx0 = xs[i] - xs[i - 1];
                float dx1 = xs[i + 1] - xs[i];
                a[i] = 1f / dx0;
                b[i] = 2f * (1f / dx0 + 1f / dx1);
                c[i] = 1f / dx1;
                d[i] = 3f * ((ys[i] - ys[i - 1]) / (dx0 * dx0) + (ys[i + 1] - ys[i]) / (dx1 * dx1));
            }
            int last = n - 1;
            float dxLast = xs[last] - xs[last - 1];
            a[last] = 1f / dxLast;
            b[last] = 2f / dxLast;
            c[last] = 0f;
            d[last] = 3f * (ys[last] - ys[last - 1]) / (dxLast * dxLast);
            for (int i = 1; i < n; i++) {
                float m = a[i] / b[i - 1];
                b[i] -= m * c[i - 1];
                d[i] -= m * d[i - 1];
            }
            ks[last] = d[last] / b[last];
            for (int i = n - 2; i >= 0; i--) {
                ks[i] = (d[i] - c[i] * ks[i + 1]) / b[i];
            }
            return ks;
        }
    }

    /**
     * The app's own style - {@code LyricsStyle.Spicy}, which is its default - moves every word
     * through these three splines as the song sings it (LyricsAnimator.scaleSpline, yOffsetSpline
     * and glowSpline, :56-78): it starts 5% small and a hair low, swells past its size at 70%
     * (1.04 since the reference's v0.20.1, upstream 0742e0c - was 1.0505), lifts 1/60 em and
     * comes back to rest, while its halo rises fast, holds and leaves.
     *
     * <p>These are targets, not poses. Every word carries three springs - scale, lift, glow - that
     * chase them frame by frame (Phase 80, the reference's animateWord, LyricsAnimator.kt:848-908),
     * and the chase's lag is what smears a word's swell into one continuous gesture instead of a
     * pump inside its own window. Both ends of each spline are the resting values of the
     * neighbouring state (not sung 0.95/0.01/0, sung 1/0/0), so the targets are continuous at a
     * word's edges.
     */
    static final Spline WORD_SCALE = new Spline(
            new float[]{0f, 0.7f, 1f}, new float[]{0.95f, 1.04f, 1f});
    static final Spline WORD_Y_OFFSET = new Spline(
            new float[]{0f, 0.9f, 1f}, new float[]{0.01f, -1f / 60f, 0f});
    /** Where the word glow's rise-and-hold plateau ends; the fall to 0 is the word's own end. */
    static final float GLOW_PLATEAU_END = 0.6f;
    static final Spline WORD_GLOW = new Spline(
            new float[]{0f, 0.15f, GLOW_PLATEAU_END, 1f}, new float[]{0f, 1f, 1f, 0f});

    /**
     * The word glow spring's tuning (LyricsAnimator.kt:88-89), the pair the reference chases every
     * word's halo with. The scale and lift pairs it lives beside there are shared with the letters
     * and sit on {@code LyricsSurface} with the springs that use them (:66-69).
     */
    static final float WORD_GLOW_FREQUENCY = 1.18f;
    static final float WORD_GLOW_DAMPING = 0.56f;

    /**
     * The word lift spring's damping since the reference's v0.20.1 (LyricsAnimator.kt:91,
     * upstream 0742e0c, "port stable's calmer Spring"): 0.52 where every spring used to share
     * 0.4 - "Spring words rise with less overshoot, so a sung word settles instead of bouncing".
     * The frequency is unchanged.
     */
    static final float WORD_Y_OFFSET_DAMPING = 0.52f;
    /**
     * The held-word letters' own dampings (LyricsAnimator.kt:93-94): "Each letter replays the
     * whole rise, so letters are near critically damped to not wobble." Scale and lift.
     */
    static final float LETTER_SCALE_DAMPING = 0.8f;
    static final float LETTER_Y_OFFSET_DAMPING = 0.75f;

    /** A word's scale over its own length: 0.95, past its size at 70%, then 1. */
    static float wordScale(float progress) {
        return WORD_SCALE.at(clamp01(progress));
    }

    /** A word's rise in em (positive is down): it lifts and comes back over its own length. */
    static float wordYOffset(float progress) {
        return WORD_Y_OFFSET.at(clamp01(progress));
    }

    /**
     * The phone's word motion boost (AppSettings.kt:294-297, "sung words grow and lift this much
     * more than the desktop amount, which reads better on a phone"). The app's "Original word
     * motion" switch (AppSettings.kt:52, default off) hands back 1.0. It multiplies a sung word's
     * growth past 1 and its upward lift at draw time and nothing else - never the glow, never the
     * wipe, never the measure - which is why the app can change it without a relayout
     * (LyricsView.kt:127).
     */
    static final float WORD_MOTION_BOOST = 1.25f;

    /**
     * {@code scale} with its growth past 1 multiplied by the boost (LyricsRenderer.kt:338-341).
     * Below 1 it passes through: boosting the resting 0.95 too would shrink unsung and settling
     * words further. WordMotionBoostTest.kt is the contract: 1.05 → 1.0625 at 1.25, 0.95 and 1.0
     * unchanged.
     */
    static float boostedScale(float scale, float boost) {
        return scale > 1f ? 1f + (scale - 1f) * boost : scale;
    }

    /**
     * {@code yOffset} with its lift (negative, upward) multiplied by the boost
     * (LyricsRenderer.kt:342-343); the resting +0.01 dip passes through. The contract: −0.02 →
     * −0.025, +0.01 unchanged.
     */
    static float boostedLift(float yOffset, float boost) {
        return yOffset < 0f ? yOffset * boost : yOffset;
    }

    /**
     * A letter's swell and lift, over its own slice of the word's window: 0.95 to 1.175 at 70% and
     * back to 1, and 0.01 em down to 1/56 em up at 90% and back to rest
     * (LyricsAnimator.letterScaleSpline / letterYOffsetSpline, :75-78). The swell is bigger than the
     * word's own, which is what makes a single letter step forward out of a long word.
     */
    static final Spline LETTER_SCALE = new Spline(
            new float[]{0f, 0.7f, 1f}, new float[]{0.95f, 1.175f, 1f});
    static final Spline LETTER_Y_OFFSET = new Spline(
            new float[]{0f, 0.9f, 1f}, new float[]{0.01f, -1f / 56f, 0f});

    /**
     * Where a syllable scales from, as a fraction of its width (Mixed.css, ported at
     * LyricsRenderer.scaleAnchor:305): the first syllable of a split word grows from its right
     * edge, middle ones from their centre and the last from its left edge, so the word spreads
     * outward from inside. A whole word uses its centre. Mirrored for RTL.
     */
    static float scaleAnchor(boolean gluedBefore, boolean gluedAfter, boolean rtl) {
        float ltr;
        if (gluedAfter && !gluedBefore) {
            ltr = 1f;
        } else if (gluedBefore && !gluedAfter) {
            ltr = 0f;
        } else {
            ltr = 0.5f;
        }
        return rtl ? 1f - ltr : ltr;
    }

    // --- Held words ---------------------------------------------------------------------------

    /** Whether a word is sung letter by letter; see {@link #LETTER_MIN_MS}. */
    static boolean singsLetters(String text, int letterCount, long durationMs) {
        return text != null && letterCount >= 1 && durationMs >= LETTER_MIN_MS && !isRtl(text);
    }

    /**
     * The settings header's title model now (SettingsHeaderView.step), kept whole so the title
     * draws as it was judged: the player's letters moved to the reference's own-timing model
     * ({@link #letterPoseAt}, v0.20.1). What follows describes this model as the reference had
     * it before.
     *
     * One letter's scale and lift targets, written into {@code out} rather than returned:
     * {@code out[0]} is the scale and {@code out[1]} the lift in em (positive is down - the draw
     * applies {@link #LETTER_Y_SCALE}, not this).
     *
     * <p>A letter's targets are not a function of its own slice. They are sampled at the letter
     * being sung and spread over the distance from it (LyricsAnimator.animateLetters, :879-936):
     * the active letter takes the splines' full value at its own progress, and every other letter
     * takes a share of that blended in from rest by {@code 1 / (1 + d^2.8)}, so one rise travels
     * along the word and the letter being sung swells with room opening around it - instead of
     * each letter swelling alone through its own window, which read as eight independent pops. A
     * letter not yet sung keeps its rest whatever the blend would give it (the reference's
     * override, :930-933): the wave has not reached it. These are targets, not poses - the surface
     * chases them through per-letter springs, whose lag is the velocity the reader reads. Once the
     * word has no active letter left the caller sets every target to the splines' final values,
     * the reference's settle pass (finalizeWord, :978-991).
     *
     * @param index          which letter of the word this is
     * @param active         the letter being sung, or -1 once the word's letters are all done
     * @param activeProgress how far through that letter the song is, 0..1
     * @param state          {@link #LETTER_NOT_SUNG}, {@link #LETTER_ACTIVE} or {@link #LETTER_SUNG}
     */
    static void letterPose(int index, int active, float activeProgress, int state, float[] out) {
        if (active < 0 || state == LETTER_NOT_SUNG) {
            out[0] = LETTER_SCALE.at(0f);
            out[1] = LETTER_Y_OFFSET.at(0f);
            return;
        }
        float restingScale = LETTER_SCALE.at(0f);
        float restingLift = LETTER_Y_OFFSET.at(0f);
        float falloff = 1f / (1f + (float) Math.pow(Math.abs(index - active), LETTER_POSE_FALLOFF));
        float p = clamp01(activeProgress);
        out[0] = restingScale + (LETTER_SCALE.at(p) - restingScale) * falloff;
        out[1] = restingLift + (LETTER_Y_OFFSET.at(p) - restingLift) * falloff;
    }

    /**
     * The settings header's title halo now (SettingsHeaderView.step): the blob model the
     * player's letters had before the reference's v0.20.1, kept whole so the title draws as it
     * was judged. The player's letters read {@link #letterGlowTarget} instead.
     *
     * A letter's halo level, 0..1 (LyricsAnimator.animateWordLetters, :893-936).
     *
     * <p>The halo is not something each letter owns for the length of its own slice. It is a blob
     * centred on the letter being sung: every letter the sweep has already passed glows at that
     * letter's level, thinned by {@code 1 / (1 + 0.9 * distance)} so the light trails behind the
     * sweep and fades down the word, and the letters ahead of it stay dark. The blob's level is
     * the word's own glow spring (Phase 80) - the same 1.18 Hz spring that carries a plain word's
     * halo - whose lag holds the light through the last letter's fall and then carries it away
     * from wherever the sweep left it. That is the reference's own settle, which replaced the
     * timed window and the plateau clamp Phase 23 emulated it with: raising every letter back to
     * the plateau when the word ends is what flashed it a second time
     * ({@link #SUNG_LETTER_GLOW}), and the spring's lag is why the raise-back never shows.
     *
     * @param distance how many letters the letter sits from the blob's centre, either way - the
     *                 letter being sung, or the last one once the sweep is done
     * @param active   the letter being sung, or -1 when the word has none
     * @param state    {@link #LETTER_NOT_SUNG}, {@link #LETTER_ACTIVE} or {@link #LETTER_SUNG}
     * @param glow     the word's glow spring value, 0..1 - the blob's level while the word sings
     *                 and its decay after
     */
    static float letterGlow(int distance, int active, int state, float glow) {
        if (active >= 0) {
            if (state == LETTER_NOT_SUNG) {
                return 0f;
            }
            return glow / (1f + LETTER_GLOW_FALLOFF * Math.abs(distance));
        }
        return state == LETTER_SUNG
                ? WORD_GLOW.at(SUNG_LETTER_GLOW)
                        / (1f + LETTER_GLOW_FALLOFF * Math.abs(distance)) * glow
                : 0f;
    }

    /**
     * One letter's scale and lift targets, written into {@code out} rather than returned:
     * {@code out[0]} is the scale and {@code out[1]} the lift in em (positive is down - the draw
     * applies {@link #LETTER_Y_SCALE}, not this).
     *
     * <p>Each letter follows its own timing (LyricsAnimator.animateLetters, :1053-1054 at
     * v0.20.1, upstream 0742e0c): the letter splines read at how far through the letter the song
     * is, and nothing else. Before, the targets were sampled at the letter being sung and spread
     * over the distance from it ({@link #letterPose}, the model the settings header keeps), so
     * the letters around the sung one rose and fell with it. Before the letter: rest. After it:
     * the splines' final values, which is the reference's settle (finalizeWord) with no window.
     * These are targets, not poses - the surface chases them through per-letter springs, whose
     * near-critical damping ({@link #LETTER_SCALE_DAMPING},
     * {@link #LETTER_Y_OFFSET_DAMPING}) is what keeps a letter that replays the whole rise
     * from wobbling.
     *
     * @param ownProgress how far through the letter the song is, 0..1
     */
    static void letterPoseAt(float ownProgress, float[] out) {
        float p = clamp01(ownProgress);
        out[0] = LETTER_SCALE.at(p);
        out[1] = LETTER_Y_OFFSET.at(p);
    }

    /**
     * A letter's halo target, 0..1 (LyricsAnimator.animateLetters, :1055-1058 at v0.20.1,
     * upstream 0742e0c and 20d5d86).
     *
     * <p>Each letter owns its halo: it comes in over the first {@link #LETTER_GLOW_RISE} of the
     * letter itself, so it is there as the letter starts, and fades out slowly behind the
     * singing over the span from the letter's start to the word's end ({@link #WORD_GLOW} read
     * on that span, held to {@link #LETTER_GLOW_HOLD_UNTIL}) instead of dropping when the next
     * letter starts. Stretching the rise over that span too made a held word's glow build late
     * and weak (the reference's own first cut, which 20d5d86 fixed). The fade's value is clamped
     * to 0..1 as the reference's is: its curve bulges past 1 between its two peaks, a part of the
     * span that lies under the hold, so today the clamp is a guard and not a correction. Gone at
     * the word's end, so nothing glows into the line that follows.
     *
     * @param ownProgress  how far through the letter the song is
     * @param spanProgress how far the song is from the letter's start to the word's end
     */
    static float letterGlowTarget(float ownProgress, float spanProgress) {
        float glowIn = clamp01(clamp01(ownProgress) / LETTER_GLOW_RISE);
        float span = clamp01(spanProgress);
        float glowOut = span < LETTER_GLOW_HOLD_UNTIL ? 1f : clamp01(WORD_GLOW.at(span));
        return Math.min(glowIn, glowOut);
    }

    /**
     * A word's halo level, 0..1: up by 15% of the word, held to 60% and gone at its end
     * (LyricsAnimator.glowSpline, :57). The target the word's glow spring chases; the draw reads
     * the spring, and this stands in for it only before the first build.
     */
    static float wordGlow(float progress) {
        return WORD_GLOW.at(clamp01(progress));
    }

    /**
     * A shadow's radius in device px: CSS px through {@link #cssPx}, exactly as the reference's
     * {@code Shadow(blurRadius = (4f + 12f * glow) * cssPx(...))} does (LyricsRenderer.kt:423).
     *
     * <p>This used to carry {@code BLUR_CSS_PX_PER_EM} as well, which was the Apple distance
     * blur's em-to-px factor and not a CSS px: a 16 CSS px halo reached 2253 px at an 81 px lyric
     * instead of 23, and a mask blurred that far leaves nothing on screen. That is why the halos,
     * word and letter alike, were invisible while the motion around them worked.
     */
    static float cssPxToShadow(float cssPx, float sizePx) {
        return cssPx * cssPx(sizePx);
    }

    /**
     * The alpha of a line that is neither the active one nor the one about to be, once the reader
     * has taken over and every line should be legible.
     */
    static float readingOpacity(int distance) {
        int d = Math.abs(distance);
        return d == 0 ? 1f : (d == 1 ? 0.94f : 0.86f);
    }

    /**
     * Right-to-left scripts, kept whole: their letters join, so they cannot move apart
     * (AppleMusicMotion.isRtl, :283). Hebrew through Arabic.
     */
    static boolean isRtl(String text) {
        if (text == null) {
            return false;
        }
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (cp >= 0x0590 && cp <= 0x08ff) {
                return true;
            }
            i += Character.charCount(cp);
        }
        return false;
    }

    /**
     * Letter count as a reader counts it: graphemes, not code points, so "e" plus a combining
     * accent is one letter, not two. The same segmentation splits a held word for drawing
     * (GraphemeSegmenter), so the count, the time slices and the glyphs always agree.
     */
    static int letters(String text) {
        return GraphemeSegmenter.count(text);
    }

    // --- Glass progress bar (Phase 69) --------------------------------------------------------

    /**
     * The app's seek bar thickness animates between its 10 dp rest and its 14 dp dragged height
     * over {@code height 0.28s cubic-bezier(0.34, 1.56, 0.64, 1)} (TimelineRow's Bar,
     * LyricsControls.kt:1131) - the reference's Overshoot curve (SpicyMotion.Overshoot); the 1.56
     * control point is what carries the bounce past the target height.
     */
    static final float[] PROGRESS_GLASS_CURVE = {0.34f, 1.56f, 0.64f, 1f};
    static final long PROGRESS_GLASS_TWEEN_MS = 280L;

    // --- Wavy progress bar (Phase 102, off the 13.1.1 player's WavySeekBar) --------------------
    //
    // The bar's M3 retune: every number below was taken off the decompiled player
    // (exteraGram-13.1.1 player/ui/WavySeekBar.java) at the line the comment cites.

    /** The wave's swing in dp - the app's amplitudeDp default (:86). Was 4 dp. */
    static final float WAVE_AMPLITUDE_DP = 3f;
    /** The wave's period in dp (:87). Was 34 dp. */
    static final float WAVELENGTH_DP = 40f;
    /**
     * How far the crests travel per second at 1x playback, in dp of phase (:88): the phase
     * advance is min(0.05, dt) * 2pi * this * min(playbackSpeed, 2) / wavelength
     * (advancePhase :436-447). Ours was a fixed 6 rad/s. The positive sign on
     * sin(x * k + phase) is what sends the crests leftward, toward the line start.
     */
    static final float WAVE_PHASE_SPEED_DP = 24f;
    /** The wave's sample pitch in dp (:493). Was 2 dp. */
    static final float WAVE_SAMPLE_DP = 1.5f;
    /**
     * Below this much swing in px the waved run degrades to a straight line of the wave colour
     * (:488-491). Ours degraded below 0.05 dp.
     */
    static final float WAVE_FLAT_PX = 0.25f;
    /**
     * The amplitude profile is the song fraction (:481-485): flat at the very start and end of
     * the song (0-10% in, 90-100% out), full through the middle. Ours faded by pixel distance.
     */
    static final float WAVE_FADE_FRACTION = 0.1f;
    /** The handle pill's rest size in dp (:89-90). Ours was a static 3/5 x 28/34 rect. */
    static final float HANDLE_W_DP = 4f;
    static final float HANDLE_H_DP = 18f;
    /** The pill's width in dp while a drag is down (:317). */
    static final float HANDLE_DRAG_W_DP = 2f;
    /** The notch around the handle: handleWidth/2 + this on both sides (:455). */
    static final float HANDLE_MARGIN_DP = 4f;
    /** The line's inset from the view's edges in dp (:280-281). Ours was 3 dp. */
    static final float LINE_INSET_DP = 2f;
    /**
     * The loaded segment's one brightness step over the track: the app's
     * blendARGB(trackColor, waveColor, this) in both of its colour paths
     * (13.1.1 PlayerColors.java:126 theme, :150 seed).
     */
    static final float BUFFER_BLEND = 0.35f;

    // The bar's springs, as (frequencyHz, dampingRatio) pairs for SpringSimulation. The app's
    // Material3Tokens springs take (stiffness, damping) at mass 1, where f = sqrt(stiffness) / 2pi.
    /** amplitude 1.0/260 -> sqrt(260)/6.2832 = 2.566 Hz - the playing/paused swell (:245-265). */
    static final float WAVE_SPRING_AMPLITUDE_HZ = 2.566f;
    static final float WAVE_SPRING_AMPLITUDE_DAMPING = 1f;
    /** handle 0.6/800 -> sqrt(800)/6.2832 = 4.502 Hz - the pill's 4 -> 2 dp drag thinning (:317). */
    static final float WAVE_SPRING_HANDLE_HZ = 4.502f;
    static final float WAVE_SPRING_HANDLE_DAMPING = 0.6f;
    /** jump 1.0/300 -> sqrt(300)/6.2832 = 2.757 Hz - a >= 0.05 progress jump glides (:226-228). */
    static final float WAVE_SPRING_JUMP_HZ = 2.757f;
    static final float WAVE_SPRING_JUMP_DAMPING = 1f;
    /** buffer 1.0/750 -> sqrt(750)/6.2832 = 4.358 Hz - the loaded amount's glide (MusicPlayerSheet :726). */
    static final float WAVE_SPRING_BUFFER_HZ = 4.358f;
    static final float WAVE_SPRING_BUFFER_DAMPING = 1f;

    // --- Cubic bezier -------------------------------------------------------------------------

    /** A CSS cubic-bezier timing function, evaluated without allocating. */
    static final class CubicBezier {

        private CubicBezier() {
        }

        /** {@code t} is the x position; the return is the eased y. */
        static float evaluate(float[] curve, float x) {
            if (x <= 0f) {
                return 0f;
            }
            if (x >= 1f) {
                return 1f;
            }
            float t = solve(curve, x);
            return bezier(curve[1], curve[3], t);
        }

        private static float bezier(float p1, float p2, float t) {
            float u = 1f - t;
            return 3f * u * u * t * p1 + 3f * u * t * t * p2 + t * t * t;
        }

        /** Newton's method on x(t), falling back to bisection when the slope is too flat. */
        private static float solve(float[] curve, float x) {
            float t = x;
            for (int i = 0; i < 8; i++) {
                float current = bezier(curve[0], curve[2], t) - x;
                if (Math.abs(current) < 1e-4f) {
                    return t;
                }
                float u = 1f - t;
                float slope = 3f * u * u * curve[0] + 6f * u * t * (curve[2] - curve[0])
                        + 3f * t * t * (1f - curve[2]);
                if (Math.abs(slope) < 1e-5f) {
                    break;
                }
                t -= current / slope;
                if (t < 0f || t > 1f) {
                    break;
                }
            }
            float lo = 0f;
            float hi = 1f;
            t = x;
            for (int i = 0; i < 30; i++) {
                float current = bezier(curve[0], curve[2], t);
                if (Math.abs(current - x) < 1e-4f) {
                    return t;
                }
                if (current < x) {
                    lo = t;
                } else {
                    hi = t;
                }
                t = (lo + hi) * 0.5f;
            }
            return t;
        }
    }

    // --- Spring -------------------------------------------------------------------------------

    /**
     * A damped spring in the mobile renderer's terms: a frequency in Hz and a damping ratio, with
     * the closed-form solution stepped in small slices so a late frame never overshoots.
     *
     * <p>{@link Spring} in this package takes a stiffness instead, which is a different unit and a
     * different feel; the renderer's word and letter springs, and the line glow, all use these
     * numbers.
     */
    static final class SpringSimulation {

        private static final float MAX_STEP_S = 0.05f;

        private final float omega;
        private final float zeta;

        private float value;
        private float velocity;
        private float goal;

        /** {@code frequencyHz} is cycles per second, {@code dampingRatio} 1 for critical damping. */
        SpringSimulation(float frequencyHz, float dampingRatio) {
            this.omega = (float) (2.0 * Math.PI * frequencyHz);
            this.zeta = dampingRatio;
        }

        void resetTo(float v) {
            value = v;
            velocity = 0f;
            goal = v;
        }

        /** Sets the target. {@code replacePosition} snaps there instead of animating. */
        void setGoal(float target, boolean replacePosition) {
            goal = target;
            if (replacePosition) {
                value = target;
                velocity = 0f;
            }
        }

        float value() {
            return value;
        }

        float velocity() {
            return velocity;
        }

        float goal() {
            return goal;
        }

        boolean settled() {
            return Math.abs(goal - value) < 0.0005f && Math.abs(velocity) < 0.002f;
        }

        /** Advances by {@code dt} seconds, substepped so the closed form stays accurate. */
        void step(float dt) {
            if (dt <= 0f) {
                return;
            }
            float remaining = dt > MAX_STEP_S * 4f ? MAX_STEP_S * 4f : dt;
            while (remaining > 0f) {
                float slice = Math.min(remaining, MAX_STEP_S);
                advance(slice);
                remaining -= slice;
            }
        }

        private void advance(float dt) {
            float d0 = value - goal;
            float v0 = velocity;
            if (zeta < 1f) {
                float wd = omega * (float) Math.sqrt(1f - zeta * zeta);
                float decay = (float) Math.exp(-zeta * omega * dt);
                float cos = (float) Math.cos(wd * dt);
                float sin = (float) Math.sin(wd * dt);
                float a = d0;
                float b = (v0 + zeta * omega * d0) / wd;
                value = goal + decay * (a * cos + b * sin);
                velocity = decay * ((b * wd - zeta * omega * a) * cos
                        - (a * wd + zeta * omega * b) * sin);
            } else if (zeta == 1f) {
                float decay = (float) Math.exp(-omega * dt);
                float c = v0 + omega * d0;
                value = goal + (d0 + c * dt) * decay;
                velocity = (c - omega * (d0 + c * dt)) * decay;
            } else {
                float root = (float) Math.sqrt(zeta * zeta - 1f);
                float r1 = -omega * (zeta - root);
                float r2 = -omega * (zeta + root);
                float a = (v0 - r2 * d0) / (r1 - r2);
                float b = d0 - a;
                float e1 = (float) Math.exp(r1 * dt);
                float e2 = (float) Math.exp(r2 * dt);
                value = goal + a * e1 + b * e2;
                velocity = a * r1 * e1 + b * r2 * e2;
            }
        }
    }

    // --- Eased tween ---------------------------------------------------------------------------

    /**
     * A CSS transition: a value that eases from where it is to a goal over a fixed duration,
     * driven by the frame clock. Everything the reference animates with
     * {@code tween(ms, easing = CSS_EASE)} rather than with a spring uses this — how lit a finished
     * line stays, a line's opacity and line mode's active scale (Phase 80), the distance blur, the
     * dot group — so the same curve and the same durations apply
     * here instead of an exponential approach that happens to look similar.
     *
     * <p>The value is a closed form of the elapsed time, so a dropped frame lands exactly where
     * playing through would have; only the current value, the goal and the start time are stored,
     * and nothing is allocated once the tween exists.
     */

    // --- Interlude dots ------------------------------------------------------------------------

    /**
     * A dot's scale over its own third of the break: it starts a quarter small, overshoots past
     * its size at 70% and settles (dotScaleSpline, LyricsAnimator.kt:58). This is the target the
     * springs chase, never a value read directly.
     */
    static final Spline DOT_SCALE = new Spline(
            new float[]{0f, 0.7f, 1f}, new float[]{0.75f, 1.05f, 1f});
    /** A dot's lift in em: up to 0.12 at 90% of its third and back (dotYOffsetSpline, :59). */
    static final Spline DOT_Y_OFFSET = new Spline(
            new float[]{0f, 0.9f, 1f}, new float[]{0f, -0.12f, 0f});
    /** A dot's halo level: up by 60% of its third and held (dotGlowSpline, :60). */
    static final Spline DOT_GLOW = new Spline(
            new float[]{0f, 0.6f, 1f}, new float[]{0f, 1f, 1f});
    /** A dot's fill: it rests at 35% and reaches full by 60% of its third (dotOpacitySpline, :79). */
    static final Spline DOT_OPACITY = new Spline(
            new float[]{0f, 0.6f, 1f}, new float[]{0.35f, 1f, 1f});

    // --- The renderer mask ----------------------------------------------------------------------

    /**
     * The sole renderer mask (Phase 61): the whole lyrics pass draws into an offscreen layer and
     * one vertical gradient multiplies its alpha through DST_IN, so lines dissolve under the song
     * card instead of clipping at the panel's edge. The stops are the reference's own
     * ({@code lyricsMaskStops}, LyricsMask.kt:10-19): transparent through the outer depth, ramping
     * to opaque at the inner depth, with a symmetric bottom edge. Both depths clamp to half the
     * canvas height so a very short window keeps a ramp at all (LyricsMask.kt:12-13).
     */
    static final float MASK_FADE_OUTER_DP = 16f;
    static final float MASK_FADE_INNER_DP = 64f;

    // --- The Refined footer ---------------------------------------------------------------------

    /**
     * The credit block's dim while the song is still being sung ("Refined Credits stay dim until
     * the last line has been sung", LyricsView.kt:394-395), eased per frame toward 1 at the same
     * file's {@code (deltaTime × 6).coerceAtMost(1)}.
     */
    static final float CREDIT_DIM = 0.55f;
    static final float CREDIT_DIM_EASE = 6f;

    // --- The portrait Top anchor ----------------------------------------------------------------

    /**
     * The compact player's "Top" scroll (Phase 109): the active line's TOP is held this far below
     * the panel's top - never its centre - so a line's first row sits in one place however many
     * rows it wraps to and its tail grows downward (the reader's report: a long line's top climbed
     * into the top fade under the centred model). The number is the desktop call's
     * {@code scrollLyricsToIndex(i, "start", _, -85)} (CompactHeaderMetrics.kt:69-74), scaled
     * against the compact lyric size the way the reference scales every CSS-px constant next to
     * the lyrics.
     */
    static final float TOP_ANCHOR_CSS_PX = 85f;
    /**
     * The compact lyric size the desktop CSS px sit against, {@code clamp(3rem, 7cqw, 4rem)}'s own
     * clamp in px (CompactHeaderMetrics.kt:146-147). Deliberately a different clamp from our
     * portrait face's (29.6..56 sp, {@code LyricsMeasure.timedFontPx}) - the app's lyricsScale
     * divides its own face by this reference size, and the anchor keeps that ratio.
     */
    static final float TOP_ANCHOR_MIN_REF_PX = 48f;
    static final float TOP_ANCHOR_MAX_REF_PX = 64f;

    /**
     * The portrait Top anchor in device px - the app's folded arithmetic ({@code lyricsScale}
     * into {@code activeLineTopPx}, CompactHeaderMetrics.kt:66, :74): 85 CSS px over the compact
     * reference size, against the face the measure lays out with. The reference's own 7cqw share
     * (0.07 of the page width) sits in the middle of the clamp exactly as its source writes it.
     */
    static float topAnchorPx(float facePx, int width, float density) {
        float ref = Math.max(TOP_ANCHOR_MIN_REF_PX, Math.min(TOP_ANCHOR_MAX_REF_PX,
                width / Math.max(1f, density) * 0.07f));
        return TOP_ANCHOR_CSS_PX * facePx / ref;
    }

    // --- Loading skeleton ---------------------------------------------------------------------

    /**
     * The loading skeleton, ported from {@code LyricsSkeleton.kt}: ragged bars where the lines will
     * land, one highlight sweeping across them with a 60 ms stagger per bar so the pass reads as
     * diagonal, and "Loading Lyrics" with three bouncing dots just above the first bar.
     *
     * <p>The reference sizes the whole thing from the lyric size rather than from fixed dp values
     * ({@code lineHeight = size * 0.72}, {@code gap = size * 0.62}, {@code radius = size * 0.18}),
     * so the placeholder keeps its proportions at whatever size the panel picks for its width.
     */
    static final long SKELETON_SWEEP_MS = 1600L;
    /** Each bar waits this much longer than the one above it before its sweep starts. */
    static final long SKELETON_STAGGER_MS = 60L;
    /** {@code SweepEasing}: cubic-bezier(0.45, 0, 0.55, 1), slow at both ends. */
    static final float[] SKELETON_EASE = {0.45f, 0f, 0.55f, 1f};
    static final float SKELETON_ROW_EM = 0.72f;
    static final float SKELETON_GAP_EM = 0.62f;
    static final float SKELETON_RADIUS_EM = 0.18f;
    /** Bar and sweep alphas: {@code LineColor} 0.09 and {@code SweepColor} 0.10. */
    static final float SKELETON_BAR_ALPHA = 0.09f;
    static final float SKELETON_SWEEP_ALPHA = 0.10f;
    /** The sweep's bright middle: clear at 0, solid from 0.45 to 0.55, clear again at 1. */
    static final float SKELETON_SWEEP_START = 0.45f;
    static final float SKELETON_SWEEP_END = 0.55f;
    /** The mask-image ramp (0.72 to 0.97 of the panel's height) that fades the last bars out. */
    static final float SKELETON_FADE_START = 0.72f;
    static final float SKELETON_FADE_END = 0.97f;
    /** The status row: 13 sp semibold at 1.35 line height, 72% white, 14 dp above the first bar. */
    static final float SKELETON_STATUS_SP = 13f;
    static final float SKELETON_STATUS_HEIGHT_EM = 1.35f;
    static final float SKELETON_STATUS_GAP_DP = 14f;
    static final float SKELETON_STATUS_ALPHA = 0.72f;
    /** The three dots: 0.3 em across, 0.2 em apart, 0.3 em after the label, lifting 0.18 em. */
    static final float SKELETON_DOT_EM = 0.3f;
    static final float SKELETON_DOT_GAP_EM = 0.2f;
    static final float SKELETON_DOT_SPACE_EM = 0.3f;
    static final float SKELETON_DOT_LIFT_EM = 0.18f;
    static final long SKELETON_DOT_MS = 1200L;
    static final long SKELETON_DOT_STAGGER_MS = 160L;
    /** {@code CssEaseInOut}: cubic-bezier(0.42, 0, 0.58, 1), one segment per keyframe. */
    static final float[] SKELETON_DOT_EASE = {0.42f, 0f, 0.58f, 1f};

    /**
     * Where a bar's sweep is in its own pass, 0 to 1. A bar waits out its stagger before starting,
     * and every bar repeats on its own clock, which is what makes the highlight run diagonally down
     * the group rather than all at once (LyricsSkeleton.sweepFraction).
     */
    static float skeletonSweep(long elapsedMs, long delayMs) {
        long local = elapsedMs - delayMs;
        if (local < 0L) {
            return 0f;
        }
        return CubicBezier.evaluate(SKELETON_EASE, (local % SKELETON_SWEEP_MS) / (float) SKELETON_SWEEP_MS);
    }

    /**
     * One status dot's pose, at 40% and 60% of the 1.2 s cycle: {@code out[0]} is its opacity
     * (0.25 rising to 1) and {@code out[1]} its lift in em. The reference eases each keyframe
     * segment separately, so a dot settles at the top of its hop before falling back.
     */
    static void skeletonDot(long elapsedMs, long delayMs, float[] out) {
        long local = elapsedMs - delayMs;
        if (local < 0L) {
            out[0] = 0.25f;
            out[1] = 0f;
            return;
        }
        float p = (local % SKELETON_DOT_MS) / (float) SKELETON_DOT_MS;
        float k = p < 0.4f
                ? CubicBezier.evaluate(SKELETON_DOT_EASE, p / 0.4f)
                : 1f - CubicBezier.evaluate(SKELETON_DOT_EASE, (p - 0.4f) / 0.6f);
        out[0] = 0.25f + 0.75f * k;
        out[1] = SKELETON_DOT_LIFT_EM * k;
    }

    /** The skeleton's bottom fade at a fraction of the panel's height. */
    static float skeletonFade(float fraction) {
        if (fraction <= SKELETON_FADE_START) {
            return 1f;
        }
        return 1f - clamp01((fraction - SKELETON_FADE_START)
                / (SKELETON_FADE_END - SKELETON_FADE_START));
    }

    static final class Tween {

        private float value;
        private float from;
        private float to;
        private long startMs;
        private int durationMs;
        private boolean done = true;

        void resetTo(float v) {
            value = v;
            from = v;
            to = v;
            done = true;
        }

        /**
         * Whether a tween is mid-flight. The idle-loop check asks this right after a retarget and
         * before the step, so the frame a settle finishes on still counts as moved and its final
         * state is the one that gets drawn.
         */
        boolean moving() {
            return !done;
        }

        /**
         * Starts easing towards {@code target}. A retarget part-way through carries on from the
         * value on screen rather than jumping to the previous start, which is what Compose's
         * {@code animateTo} does and what keeps a fast line change from flickering.
         *
         * <p>Only a change of goal may start one: the tick calls this for every line every frame,
         * and re-anchoring on the same goal restarted the clock at fraction 0 each time, which
         * froze the lit settle and the distance-blur fade wherever they happened to be (the dot
         * tweens escaped it only because they kept their own target arrays).
         */
        void retarget(float target, int duration, long nowMs) {
            if (duration <= 0) {
                resetTo(target);
                return;
            }
            if (target == to) {
                return;
            }
            from = value;
            to = target;
            durationMs = duration;
            startMs = nowMs;
            done = false;
        }

        float step(long nowMs, float[] easing) {
            if (!done) {
                float fraction = (nowMs - startMs) / (float) durationMs;
                if (fraction >= 1f) {
                    value = to;
                    done = true;
                } else if (fraction <= 0f) {
                    value = from;
                } else {
                    value = from + (to - from) * CubicBezier.evaluate(easing, fraction);
                }
            }
            return value;
        }

        /**
         * Steps through a piecewise stops curve (x0, y0, x1, y1, ...) instead of a cubic bezier.
         * Only the dot group's collapse needs it: its stops leave [0, 1] - dipping below zero -
         * so the eased value overshoots the tween's own ends, which a bezier pair cannot express.
         */
        float stepStops(long nowMs, float[] stops) {
            if (!done) {
                float fraction = (nowMs - startMs) / (float) durationMs;
                if (fraction >= 1f) {
                    value = to;
                    done = true;
                } else if (fraction <= 0f) {
                    value = from;
                } else {
                    int index = 0;
                    while (index < stops.length - 4 && fraction > stops[index + 2]) {
                        index += 2;
                    }
                    float span = Math.max(0.0001f, stops[index + 2] - stops[index]);
                    float eased = stops[index + 1]
                            + (stops[index + 3] - stops[index + 1])
                            * ((fraction - stops[index]) / span);
                    value = from + (to - from) * eased;
                }
            }
            return value;
        }

        float value() {
            return value;
        }

        /**
         * The goal the tween is eased towards - the aim column's contract reads this, never the
         * value it is still animating through (the presence aim judges 0 or 1 exactly; Phase
         * 153). At rest it is the value itself.
         */
        float target() {
            return to;
        }

        /** True once the goal has been reached, so a caller can stop stepping it. */
        boolean finished() {
            return done;
        }
    }
}
