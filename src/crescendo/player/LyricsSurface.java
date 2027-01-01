package crescendo.player;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;
import android.graphics.RenderNode;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.LruCache;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;


/**
 * The lyrics themselves: one view, one canvas, no child views.
 *
 * <p>Layout is measured once per size, document and settings change, and the draw call only walks
 * the rows that are on screen. Word wiping is a gradient whose position comes straight from the
 * playback clock; a line's alpha and its line-mode scale are tweens; and every word's scale, lift
 * and glow run on their own springs (Phase 80), so the words move as one continuous gesture the
 * way the app's do.
 *
 * <p>The drawn order matches the mobile renderer: dim shadow pass for the distance blur, then the
 * glyphs, then the wipe over them, then the emphasis glow on the active word.
 */
final class LyricsSurface extends View {

    interface Host {
        void onSeek(long ms);

        void onAction(int state);
    }

    // --- Palette ------------------------------------------------------------------------------

    private static final int UNLIT_ALPHA = 89;          // 0.35 of 255 - the app's lineGradientAlphaDim

    /**
     * The skeleton's bar widths, as percentages of the lyric column. Fixed, so the placeholder reads
     * like ragged lyric lines and never reshuffles; the same sixteen as the reference's
     * {@code LineWidths} (LyricsSkeleton.kt:180).
     */
    private static final int[] SKELETON_WIDTHS = {
            74, 58, 86, 49, 68, 81, 55, 72, 63, 84, 52, 77, 66, 88, 57, 70
    };

    // --- Animation timing ---------------------------------------------------------------------

    /**
     * The reference's word-spring frequencies (LyricsAnimator.kt:86 and :88 at v0.20.1): scale
     * 0.88 Hz and lift 1.45 Hz. The dampings are no longer shared since that release (upstream
     * 0742e0c, "port stable's calmer Spring"): the per-word scale keeps 0.64 here, the per-word
     * lift takes {@link LyricsMotion#WORD_Y_OFFSET_DAMPING}, and the held-word letters their own
     * pair, {@link LyricsMotion#LETTER_SCALE_DAMPING} and
     * {@link LyricsMotion#LETTER_Y_OFFSET_DAMPING}.
     */
    private static final float SCALE_FREQUENCY = 0.88f;
    private static final float SCALE_DAMPING = 0.64f;
    private static final float LIFT_FREQUENCY = 1.45f;

    /** A frame longer than this is treated as a stall, so a resume never jumps. */
    private static final long MAX_FRAME_MS = 64L;

    /**
     * How long a just-planted tap mark may refuse to die when an outside seek arrives
     * ({@link #tapFlightUntilMs}): the async seek's flight, covered wall-clock regardless of
     * playback speed.
     */
    private static final long TAP_FLIGHT_MS = 1000L;

    private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    private final TextPaint boldPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    private final Paint wipePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Scratch for one held letter's pose targets; mid-draw the emphasis may not allocate, so it
     * is a reused field. */
    private final float[] letterTarget = new float[2];
    /** Scratch for {@code stepDot}'s moved report; cleared by {@code updateInterludes} each tick. */
    private final boolean[] dotMovedOut = new boolean[1];
    /** Reused for the held word's vertical pivot; filled by {@code getFontMetrics}. */
    private final Paint.FontMetrics fontMetrics = new Paint.FontMetrics();
    /**
     * A blurred word's whole rendering: the glyphs in the text colour at the line's alpha, softened
     * by the distance blur (the reference's drawInactiveText). Its colour and alpha are set per
     * draw, like the halo's.
     */
    private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint skeletonPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Draws a footer avatar as a circle: the cached bitmap through its shader, scaled into the slot. */
    private final Paint avatarPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** The avatar shader's placement, re-placed per draw — never allocated in onDraw. */
    private final Matrix avatarMatrix = new Matrix();
    /** The Refined footer's eased dim, 0.55 until the song's last line has been sung. */
    private float footerDim = 1f;
    /** The end pose's one-shot latch: re-arms when the clock drops back below the last line. */
    private boolean endPoseFired;
    /**
     * The mask gradient's colours, paired with the stops of {@link #drawEdgeMask}: clear, clear,
     * opaque, opaque, clear, clear. With DST_IN only the alpha channel matters, so the opaque
     * half is plain black.
     */
    private static final int[] MASK_COLORS = {0x00000000, 0x00000000,
            0xFF000000, 0xFF000000, 0x00000000, 0x00000000};
    /**
     * The passes that sit under a word's fill: the blur silhouette, the halo and the wipe. They are
     * sized per line with the fill, because they are shared with the footer, which is much smaller.
     */
    private final Paint[] wordPaints = {shadowPaint, glowPaint, wipePaint};
    private final RectF rect = new RectF();
    /**
     * The one-pass dim composite's scratch pair (Phase 59): the saveLayer bounds, computed per
     * draw from the same geometry the draws use, and the composite paint - the glyphs draw
     * opaque inside the layer, and this paint's alpha (and, under the sweep, the gradient)
     * applies once at restore, where joined outlines can no longer stack. Reused by every layer
     * site, each of which sets both fields before its own save.
     */
    private final RectF layerRect = new RectF();
    private final Paint layerPaint = new Paint();

    /**
     * The skeleton's sweep: one horizontal gradient, re-placed per bar by {@link #skeletonMatrix}.
     * It is its own shader, not the line-mode one further down: a line sweep is vertical and only
     * two colours, this one is horizontal and clear at both ends.
     */
    private static final float[] SKELETON_STOPS = {0f, LyricsMotion.SKELETON_SWEEP_START,
            LyricsMotion.SKELETON_SWEEP_END, 1f};
    private final int[] skeletonSweepColors = new int[4];
    private final Matrix skeletonMatrix = new Matrix();
    /** The matrix as nine values; only scale-x and translate-x ever move. */
    private final float[] skeletonValues = {1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f};
    private LinearGradient skeletonSweep;
    private int skeletonSweepColor;
    /** The status dots' opacity and lift for the frame being drawn. */
    private final float[] skeletonDotPose = new float[2];

    /**
     * The line-mode wipe: a vertical gradient that is bright above the band, dim below it and
     * feathered across the band itself, which is the reference's 180deg {@code .line} gradient. It
     * is in canvas space while a text row draws through its own translate, so the matrix is moved
     * back by the row's origin before each row; the shader object itself is built once.
     * {@link #sweepGradientH} is its horizontal sibling for an RTL line's right-to-left sweep -
     * bright must stay stop 0 there, because the mirrored band's negative x-scale flips stop 0
     * onto the band's right edge. Both are built by the one {@link #ensureSweepGradient} rebuild.
     */
    private LinearGradient sweepGradient;
    private LinearGradient sweepGradientH;
    private int sweepGradientColor;
    private final Matrix sweepMatrix = new Matrix();
    private final float[] sweepValues = new float[9];

    /**
     * The two mask filters, cached by radius (Phase 149 F3): the old single-slot caches
     * thrashed during the post-landing all-mover window — visible lines sit at different
     * ladder distances, so the slot alternated per word draw and every radius change paid a
     * native BlurMaskFilter allocation, 10-40 per frame for ~500 ms after each delivery. A
     * 12-entry LRU keyed on the radius quantized to 0.5 px stops holds the whole ladder at
     * once ({@code spicyBlurPx} is distance × 1.25, so the distinct keys are few) and a warm
     * draw allocates nothing. The slot rule's 0.35 px rebuild threshold becomes the 0.5 px
     * key stop: the applied radius may differ from the ask by up to 0.25 px, drift the look
     * already absorbed at 0.35 px, and the 0.5 px floor keeps the constructor's radius > 0
     * contract where a sub-quarter-pixel ask would have thrown.
     */
    private static final int BLUR_FILTER_SLOTS = 12;
    private final LruCache<Integer, BlurMaskFilter> shadowFilters = new LruCache<>(BLUR_FILTER_SLOTS);
    private final LruCache<Integer, BlurMaskFilter> glowFilters = new LruCache<>(BLUR_FILTER_SLOTS);

    /**
     * The mask gradient is built from the stops of {@link LyricsMotion#MASK_FADE_OUTER_DP} and is
     * rebuilt only when the panel's height changes; the source label's slot (and so the panel's
     * bottom edge) moves with the show-source switch, and the dissolve has to follow it.
     */
    private LinearGradient maskGradient;
    private float maskHeight;

    /**
     * Two wipe gradients, each in its own unit space and placed by a local matrix, so the draw
     * path stays allocation free. {@code wipeGradient} is the held-word letter path's
     * clear-to-solid shader - a letter's dim base is still a solid draw beneath it. {@code
     * wordWipeGradient} is the word path's own: its stops carry the lit and dim colours with
     * their alphas, so a word draws exactly once wherever it sits in its window - the
     * reference's "every word goes through the same brush path" (LyricsRenderer.kt:75-78).
     */
    private LinearGradient wipeGradient;
    private int wipeGradientColor;
    private LinearGradient wordWipeGradient;
    private long wordWipeKey;
    private final Matrix wipeMatrix = new Matrix();
    private final float[] wipeValues = new float[9];

    private final LyricsScroll scroll = new LyricsScroll();
    /**
     * The staggered scroll's trail (Phase 128): the scroll's recent positions and each frame's
     * per-row shifts, so a row past the sung one follows the same move a little late. The state
     * is the reference's own (ScrollTrail.kt); our divergence is its scope - it records whenever
     * {@link #staggeredScroll} is on and the document is timed, under every scroll style, not
     * only Apple Music's.
     */
    private final LyricsScrollTrail trail = new LyricsScrollTrail();
    /** The frame time the late rows draw at while one is still behind; 0 once all have caught up
     *  (the reference's trailNow). 0 is also the off switch: the stagger never samples at 0. */
    private long trailTimeNanos;
    /** The reader's "Staggered scroll" switch, default on - the app's look the reader asked for. */
    private boolean staggeredScroll = true;
    /**
     * How much of the stagger's peel is live, 0 to 1, eased toward its target every tick
     * (Phase 128 walk r2). Since walk r5 the only target that drops it to 0 is the reader's
     * hand on the list - rows crossing the sung line's delay boundary under a finger read as
     * the list tearing - because the interlude transitions need no gate any more: the shift
     * twin lands the room on a smooth curve, so the trail's history carries no snap to echo.
     * Easing rather than switching is the whole point: a hard cut while the list is moving
     * jumps the late rows by the movement the peel was lagging them by, which is the "very
     * small step right after" the reader caught on the interlude's arrival - the peel re-armed
     * mid-glide. Eased, the rows walk into and out of their lag.
     */
    private float peelAmount = 1f;
    /**
     * The stagger counts rows, and a row is a line or a dot block: these map each line slot and
     * each dot block to its row in the merged document order (lines and breaks sorted by top -
     * the same walk updateInterludes runs). Rebuilt with the layout, so the trail's places and
     * the shift arrays always describe what is drawn. Upstream's layouts list IS this merge.
     */
    private int[] lineRow = new int[0];
    private int[] dotsRow = new int[0];
    /**
     * The per-row shift scratch and the array the trail actually holds: the scratch is filled
     * every frame from the drawn rows, and only when its content changed is it cloned into the
     * published array - the identity change is what tells the trail a fold moved without the
     * scroll having to (the reference's own publish rule, LyricsView.kt:470-472).
     */
    private float[] shiftScratch = new float[0];
    private float[] publishedShifts = new float[0];

    // --- The still-row layer (Phase 126B) -------------------------------------------------------

    /**
     * The look generation: bumped by every remeasure and by every setter that changes what a
     * settled row draws without its per-slot values moving - colours, glow, blur strength and
     * switch, keep-white, word boost, the stagger and fold switches, the anchors, the state. A
     * bump makes the whole still cache draw direct again: upstream catches the same thing with
     * config equality inside StillSet.equals (RenderConfig is a data class, its layouts compare
     * by identity), and a counter is our shape of the same rule. The mechanical rule for new
     * setters: bump it wherever a visual lyrics setter wakes or remeasures - missing one
     * replays a stale look, bumping an unnecessary one costs one re-record frame.
     */
    private int stillGen;
    /**
     * The three planner slots (upstream StaticLines.kt): the set drawn this frame, the one
     * drawn last frame, and the one the node holds. A set is its generation, the global shift,
     * the reader's lift flag and the still rows' indices; a repeat of the recorded set replays,
     * a repeat of last frame's set records, anything else draws direct.
     */
    private int[] stillCurRows = new int[0];
    private int[] stillPrevRows = new int[0];
    private int[] stillRecRows = new int[0];
    private int stillCurCount;
    private int stillPrevCount;
    private int stillRecCount;
    private int stillPrevGen;
    private int stillRecGen;
    private float stillPrevShift;
    private float stillRecShift;
    private boolean stillPrevHolding;
    private boolean stillRecHolding;
    /** The previous frame's per-slot values the stillness test compares against (upstream's
     *  previousStates): the frame-end snapshot of what was actually drawn. The glow spring is
     *  absent on purpose - its settled() gate replaces the value compare (the p126b harness
     *  measured a rest spring's residual walking at denormal scale under varying dt). */
    private float[] stillPrevScale = new float[0];
    private float[] stillPrevAlpha = new float[0];
    private float[] stillPrevLit = new float[0];
    private float[] stillPrevBlur = new float[0];
    private float[] stillPrevPresence = new float[0];
    private float[] stillPrevDrawTop = new float[0];
    /** True for the rows riding the node this frame, read by the draw loop's skip. */
    private boolean[] stillMask = new boolean[0];
    /**
     * The stagger delta of every row this frame, computed once by the plan pass and reused by
     * the draw loop - the cull needs the delta before it can know whether the row rides the
     * node, so computing it twice would be pure waste.
     */
    private float[] stillDelta = new float[0];
    /** The shift and lift state this frame was planned with, so the frame-end snapshot records
     *  the set actually drawn. */
    private float stillFrameShift;
    private boolean stillFrameHolding;
    /**
     * Set by tick() whenever the held-letter springs moved ({@code stepHeldWordSprings}'s
     * return): the letters ride no per-slot array the stillness test compares, so a held motion
     * busts the whole cache for that one frame. Held words belong to the line being sung, which
     * is a mover anyway - this is the belt for the hold-a-held-line window (the 2e88657 rule).
     */
    private boolean stillHeldMoved;
    /** The display list the still rows replay from, null below API 29 - see {@link StillLayer}. */
    private StillLayer stillLayer;
    private static final int PLAN_DIRECT = 0;
    private static final int PLAN_RECORD = 1;
    private static final int PLAN_REPLAY = 2;
    /**
     * The focus anchor as a fraction of the viewport, with a lift in px below it - the
     * reference's per-call-site composition (LyricsView.kt:197-205): the landscape page
     * centres the sung line (fraction 0.5 minus a face-scaled lift, MainActivity.kt:2149-2150)
     * while portrait keeps the library default 0.25 with no lift. The draw shift, the aim's
     * cap, the resume window and the tap-seek all read it through {@link #anchorPx()}.
     */
    private float anchorFraction = LyricsScroll.FOCUS_ANCHOR_FRACTION;
    private float anchorLiftPx = 0f;
    /**
     * The portrait look's Top scroll (Phase 109): the active line's TOP - not its centre - is
     * held 85·scale below the panel's top, the app's compact player (MainActivity.kt:1255 passes
     * {@code activeLineTopPx}; LyricsView.kt:94-96, "Top" scrolling). Height never enters the
     * aim, so a line's first row sits put however many rows it wraps to. {@link
     * #setLandscapeAnchor} clears this - one key, the same look switch both paths share - and
     * nothing else sets it, so every other {@code LyricsView} keeps the centred model.
     */
    private boolean topAnchored;
    /** The cached Top anchor in device px, recomputed by {@link #updateRestTop()} on every size
     * change and look switch (the px is width-dependent). Only read while {@link #topAnchored}. */
    private float topAnchorPx;
    private final LyricsMeasure.Config config = new LyricsMeasure.Config();

    private LyricsDocument document;
    private LyricsMeasure layout;
    private Host host;

    private long positionMs;
    /**
     * Where the reader last sent the song by tapping a line, or -1. Until playback moves past it
     * the tapped line counts as unsung, however exactly its start the position sits on: otherwise
     * the line he pointed at came back white instead of lighting as it is sung.
     */
    private long seekMarkMs = -1L;
    /**
     * The uptime deadline until which a just-planted tap mark survives an outside seek
     * ({@code SystemClock.uptimeMillis() + TAP_FLIGHT_MS}, recorded by {@link #rewindTo}). The
     * tap route performs no optimistic position write - {@code PlayerSheet.onSeek} only sends
     * {@code seekToProgressMs}, unlike the seekbar's {@code onSeekEnd} - so every progress tick
     * between the tap and the async seek's landing pushes the pre-tap clock, and a far tap's
     * delta enters {@link #setPosition}'s seek branch looking exactly like a scrubber seek.
     * Clearing the mark there unguarded would kill it mid-flight and fade the lines
     * {@code rewindTo} seeded white; inside the window an outside seek keeps the mark until the
     * next one (the recorded trade), and any seek after it clears (Phase 135 Part 4).
     */
    private long tapFlightUntilMs;
    /**
     * Set by {@link #setDocument} and consumed by the next {@link #remeasure()} that gets past
     * its size gate: the per-line tweens, springs and the interlude dot clocks are then recreated
     * even when the new document's counts equal the old one's, so two consecutive songs of the
     * same shape never draw each other's opacity, blur, scale, lit, presence or dot states, index
     * for index (upstream 4ca8075). Surviving the size gate is deliberate - a document set before
     * the panel has a size remeasures nowhere, and the flag must still be there for the first
     * real measure.
     */
    private boolean freshDocument;
    private long lastFrameMs;
    private boolean playing = true;

    /** Which face the lyrics are drawn in; see {@link #setLyricsFont}. */
    private int fontStyle = FONT_DEFAULT;
    private static final int FONT_DEFAULT = 0;
    private static final int FONT_SYSTEM = 1;
    /** The faces the plugin ships for Default, as pushed paths; null until Python delivers them. */
    private String fontRegularPath;
    private String fontBoldPath;
    private boolean attached;
    /** Whether any window can show this panel right now; a GONE panel is aggregated-invisible. */
    private boolean visible;

    private int state = LyricsView.STATE_LOADING;

    private int textColor = Color.WHITE;
    private int onSurfaceVariant = 0x99ffffff;
    private int accentColor = Color.WHITE;
    private int scrimColor = Color.TRANSPARENT;

    /**
     * Line mode's active-line scale, per slot, as a {@link LyricsMotion.Tween} over
     * {@code LINE_TRANSITION_MS} with SCALE_EASING (Phase 80): the reference tweens the active
     * line's 1.05 (animateTweenScale, LyricsAnimator.kt:806-815, target :334-335) where a spring
     * on the word tuning and an invented -0.012 em lift used to run. A word-synced song holds
     * every line at 1.
     */
    private LyricsMotion.Tween[] scaleTweens;
    /** Line mode's own glow spring: 1 Hz / 0.5. The word glow runs on its own spring per word. */
    private LyricsMotion.SpringSimulation[] lineGlowSprings;
    /**
     * How open each background vocal is, 0 to 1, on the reference's critically damped spring: a
     * vocal opens while it or its lead is sung and folds away after, taking its room with it.
     * The spring carries the Apple (and pre-Phase-153) tuning; the style decides which animator
     * is live - {@link #presenceGlideTweens} under the glide style, this under every other.
     */
    private LyricsMotion.SpringSimulation[] presenceSprings;
    /**
     * The glide style's presence animator, per slot, beside the springs. Both sets are always
     * built together (the style only picks the active one), so a mid-style swap migrates value
     * and goal across and no path needs a null-guard beyond the springs' shared pre-measure
     * one. The glide drives the fold on the scroll's own easing and duration formula: within
     * the glide style the fold and the scroll are one motion (the reader's uniform-per-style
     * call, Phase 153).
     */
    private LyricsMotion.Tween[] presenceGlideTweens;
    /**
     * The reader's scroll style, one of the {@link LyricsMotion} SCROLL_STYLE_ constants. The
     * fold follows it (Phase 153): Smooth retunes the springs to the smooth constants so fold
     * and scroll share one spring (Phase 127's own invariant), glide swaps the fold to the
     * tween, Apple keeps 0580c6a's scroll spring byte-identical. Default Apple, the
     * PlayerConfig default, so a lagging bind cannot change today's look.
     */
    private int scrollStyle = LyricsMotion.SCROLL_STYLE_APPLE;
    /** Device pixels per reference CSS pixel, which the presence glide measures durations in
     * (the scroll's glide uses the same unit; set beside it in {@link #remeasure()}). */
    private float pxPerReferencePx = 1f;
    /**
     * Whether a background vocal folds under its line when it is not singing, the Apple Music
     * style's own behaviour. Switched off, every vocal stays where it is at its own dimness, which
     * is what the reader saw before 18b and a fair thing to want.
     */
    private boolean foldBackground = true;
    /** Early scroll: how far ahead of the singer the list is aimed, in ms. 0 is off. */
    private long scrollLeadMs;
    /** Unsynced lyrics scroll through at the song's pace (AppSettings.staticAutoScroll). */
    private boolean staticAutoScroll = true;
    /** How far through an unsynced song the player is, 0..1; -1 when the document is timed. */
    private float staticProgress = -1f;
    /**
     * A line's opacity, per slot, as a {@link LyricsMotion.Tween} over {@code LINE_TRANSITION_MS}
     * with OPACITY_EASING (Phase 80) - the Spicy style's 200 ms line transition
     * (animateLineOpacity, LyricsAnimator.kt:763-769), where the Apple style's exponential 700 ms
     * approach used to run.
     */
    private LyricsMotion.Tween[] alphaTweens;
    /**
     * How lit a line still is, per slot: 1 while it is being sung, then a {@link LyricsMotion.Tween}
     * back to 0 over {@code LINE_SETTLE_MS}. It is the reference's {@code LineAnimState.lit}, and it
     * is why a line that has just finished keeps its brightness for a moment and then settles
     * instead of dimming on the frame the next line starts. Pinned at 1 for a heard line while
     * "Keep finished lines white" is on, which is the default.
     */
    private LyricsMotion.Tween[] litTweens;
    /**
     * Distance blur, per slot, in desktop px, as a {@link LyricsMotion.Tween} over
     * {@code BLUR_FADE_MS}. The reference animates it the same way, so lines soften and sharpen as
     * the singer moves rather than snapping to their new radius on the frame the active line
     * changes.
     */
    private LyricsMotion.Tween[] blurTweens;
    /**
     * One spring set per dot of each break - scale, lift, halo, fill - built with the layout and
     * stepped every frame (LyricsAnimator.DotSprings, :184-189). Indexed [break][dot][kind],
     * kind 0..3 in that order.
     */
    private LyricsMotion.SpringSimulation[][][] dotSprings;
    /** The layout the springs were built for; a new one drops them, the reference's cachedFor. */
    private LyricsMeasure dotSpringsLayout;
    /**
     * Set when the position jumps (a seek) so the springs are dropped instead of carrying their
     * popped pose across it and decaying visibly - the reference's forgetLine on a seek back
     * (LyricsAnimator.kt:386-390).
     */
    private boolean dotSpringsDirty;
    /**
     * Three springs per letter of each held word - scale, lift and glow - built with the layout
     * and stepped every frame from tick(). Indexed [held word][k * 3 + kind], kind 0 the scale,
     * 1 the lift in em (the draw applies {@code LyricsMotion.LETTER_Y_SCALE}) and 2 the halo's
     * level. The targets they chase follow each letter's own timing
     * ({@code LyricsMotion.letterPoseAt} and {@code letterGlowTarget}), so a letter swells and
     * glows as it is sung without its neighbours rising with it.
     */
    private LyricsMotion.SpringSimulation[][] heldSprings;
    /** The emphasized words those springs belong to, in layout order; parallel to {@link #heldSprings}. */
    private LyricsMeasure.Word[] heldWords;
    /** Set with {@link #dotSpringsDirty} on a seek: the letter springs re-pin rather than unwind. */
    private boolean heldSpringsDirty;
    /**
     * The break's own fade, 0 to 1: the reference fades its line in over
     * {@code DOT_LINE_FADE_MS} when the break starts and out again when it ends, and every dot's
     * fill and halo multiply it (animateLineOpacity, LyricsAnimator.kt:657/:676).
     */
    private LyricsMotion.Tween[] dotFadeTweens;
    private float[] dotFadeTargets;
    /**
     * One height tween per break, its last target, and the distance collapsed after each of them.
     * The reference animates a break's row height instead of reserving it (its scroll takes a
     * heights array every frame), which is what keeps the lines' rhythm even instead of leaving a
     * permanent hole where the intro is. The tween's value is the ONE source both the drawn
     * glyphs and the room below take (walk r10 reunified r5's shift twin away): their gap is the
     * tween's own extent, so a room on a different curve closes while the glyphs are still in the
     * overshoot swell and the rising next line clips through the dots (the r10 sim measured the
     * twin's ink overlap at ~0.4 rows for ~170 ms; the one-value construction never overlaps).
     */
    private LyricsMotion.Tween[] dotOpenTweens;
    private float[] dotOpenTargets;
    private float[] dotCollapse;
    /** The content height the scroll was last bounded to, after the breaks above it collapsed. */
    private float lastContentHeight = -1f;
    /**
     * The same height in aim space - every running break already at its target - which is what the
     * aim is built from. It moves the frame a break's open target flips, ahead of the drawn height
     * its tween is still catching up with, and the follower has to re-aim on that frame.
     */
    private float lastAimHeight = -1f;

    private int activeIndex = -1;
    private int previousActiveIndex = -1;

    /**
     * The Effects group's frame cap in ms, 0 for Display — no gate at all, the panel follows the
     * display's own rate. 60/40/30 draw at most every 1000/fps: the eye cannot follow the
     * halving on lyric motion; the phone halves the redraw work of the whole column.
     */
    private int fpsCapMs;
    /** Whether a sung word carries its halo; the Effects group's "Glow" switch. */
    private boolean wordGlow = true;
    /** Whether a line blurs by its distance from the active one; the app's "Blur distant lines". */
    private boolean distanceBlur = true;
    /**
     * How much of the reference's distance blur the lines draw, 0 for none: the app's radii were
     * measured on a full screen and the plugin draws in a window, so the reader dials the strength
     * down from 1 (the ported value) to taste.
     */
    private float blurStrength = 1f;
    /**
     * Whether a line the song has already passed keeps the sung look. On (the default) it stays
     * white and sharp when the reader scrolls back; off, only the line being sung is white and a
     * heard line settles to grey like the ones still to come, which is the reference's own rule.
     */
    private boolean keepFinishedWhite = true;
    /**
     * The boost the sung words' grow and lift draw through - 1.25, the app's phone default
     * (AppSettings.WORD_MOTION_BOOST), or 1.0 when "Less pronounced motion" is on. The boost
     * lives entirely on the canvas transforms, so a toggle never remeasures.
     */
    private float wordMotionBoost = LyricsMotion.WORD_MOTION_BOOST;
    private String emptyTitle;
    private String emptyBody;
    private String offerLabel;
    private String errorLabel;

    // --- Touch --------------------------------------------------------------------------------
    private float downX;
    private float downY;
    private boolean dragging;
    /**
     * A finger is on the panel, whether or not it has crossed the slop into a drag yet. While it
     * is down the frame loop may not stop: a paused panel's loop dies at the first idle frame,
     * and a drag's early MOVEs (which wake only once {@code dragging} is true) would then play
     * catch-up in one clamped jump - the snappy second scroll. The idle stop is for true rest
     * (Phase 97, the held branch 1.12.121's lift).
     */
    private boolean fingerDown;
    private boolean dragConsumed;
    private float lastTouchY;
    private long lastTouchTime;
    private float flingVelocity;
    private final int touchSlop;

    private final Choreographer.FrameCallback frameCallback = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            if (!attached) {
                return;
            }
            // Under a picked cap the gate goes first: frames closer together than fpsCapMs are
            // skipped outright, with the re-post keeping the loop alive so a moving panel never
            // stalls. lastFrameMs only advances on real ticks, so tick()'s dt math and
            // MAX_FRAME_MS are untouched, and the at-rest stop below still ends the loop when
            // nothing moves — the cap bounds frames while something moves, the rest-stop
            // handles idle.
            if (fpsCapMs > 0 && SystemClock.uptimeMillis() - lastFrameMs < fpsCapMs) {
                Choreographer.getInstance().postFrameCallback(this);
                return;
            }
            // The idle gate: tick says whether anything can still change. While a track plays the
            // clock moves, so the panel redraws at display rate exactly as before; paused with
            // every spring at rest the loop stops posting entirely and a setter or a touch has
            // to wake it. An idle panel posts no frames - that is the point - but a finger on
            // the panel is not idle: the whole gesture keeps its frames (see fingerDown).
            boolean moved = tick(frameTimeNanos);
            if (moved || playing || fingerDown) {
                invalidate();
                Choreographer.getInstance().postFrameCallback(this);
            }
        }
    };

    LyricsSurface(Context context) {
        super(context);
        setWillNotDraw(false);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        applyTypeface();
        wipePaint.setStyle(Paint.Style.FILL);
        shadowPaint.setStyle(Paint.Style.FILL);
        glowPaint.setStyle(Paint.Style.FILL);
        dotPaint.setStyle(Paint.Style.FILL);
        skeletonPaint.setStyle(Paint.Style.FILL);
        pillPaint.setStyle(Paint.Style.FILL);
        avatarPaint.setFilterBitmap(true);
        maskPaint.setStyle(Paint.Style.FILL);
        maskPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
        setLayerType(LAYER_TYPE_HARDWARE, null);
        // The still layer (Phase 126B) is constructed only behind the API gate, the glass
        // engine's rule: the class holds every RenderNode API, so a device below 29 never loads
        // it and the soft fallback never verifies it.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            stillLayer = new StillLayer();
        }
    }

    void setHost(Host host) {
        this.host = host;
    }

    void setColors(PlayerColors colors) {
        if (colors == null) {
            return;
        }
        textColor = colors.text != 0 ? colors.text : Color.WHITE;
        onSurfaceVariant = colors.textSecondary != 0 ? colors.textSecondary : 0x99ffffff;
        accentColor = colors.accent != 0 ? colors.accent : textColor;
        scrimColor = colors.scrim();
        dotPaint.setColor(textColor);
        // The skeleton's bars and its sweep take the text colour when they are drawn, since every
        // row fades by its own amount; only the sweep's gradient colours are cached, keyed on it.
        stillGen++;
        wake();
    }

    /**
     * The Effects group's frame cap, already resolved through PlayerConfig: 0 for Display, else
     * 1000/fps. A cap changes scheduling only, so nothing remeasures.
     */
    void setFpsCap(int capMs) {
        fpsCapMs = capMs;
    }

    /**
     * The Lyrics Font setting: {@code 0} the Default face, {@code 1} the phone's own.
     *
     * <p>Default is the plugin's own faces - the ones the reference app ships for its lyrics (its
     * {@code lyrics_regular} / {@code lyrics_bold}, a Blink system face), carried inside the
     * plugin and written to the app's files dir at load. A font asked for out of {@code
     * /system/fonts} cannot serve here: whether Roboto is even there is the OEM's call, and when
     * it is not, Default fell back to the very face System names and the row changed nothing.
     * System is the family the phone draws everything else in.
     */
    void setLyricsFont(int style) {
        int value = style == FONT_SYSTEM ? FONT_SYSTEM : FONT_DEFAULT;
        if (fontStyle == value) {
            return;
        }
        fontStyle = value;
        applyTypeface();
        // Every width in the layout came from the old face: the wrap and the letter offsets have
        // to be measured again, or the lyrics breathe into new spacing.
        if (layout != null) {
            remeasure();
        }
        wake();
    }

    /**
     * Python's push of the shipped faces. Arrives after the surface is built, and again whenever
     * the plugin reloads - re-resolve only when a path actually changed, so the routine settings
     * re-apply does not remeasure for nothing.
     */
    void setLyricsFontFiles(String regularPath, String boldPath) {
        boolean changed = !TextUtils.equals(regularPath, fontRegularPath)
                || !TextUtils.equals(boldPath, fontBoldPath);
        fontRegularPath = regularPath;
        fontBoldPath = boldPath;
        if (fontStyle == FONT_DEFAULT && changed) {
            applyTypeface();
            if (layout != null) {
                remeasure();
            }
            wake();
        }
    }

    private void applyTypeface() {
        if (fontStyle == FONT_SYSTEM) {
            textPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.NORMAL));
            boldPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            return;
        }
        textPaint.setTypeface(fontFile(fontRegularPath, Typeface.DEFAULT));
        boldPaint.setTypeface(fontFile(fontBoldPath, Typeface.DEFAULT_BOLD));
    }

    /**
     * The face at {@code path}, or {@code fallback} while the shipped files have not landed (the
     * push comes a moment after the surface is built) or cannot be read. The fallback is the
     * phone's own sans, which is also what System draws - so the row is merely late, never wrong
     * twice.
     */
    private static Typeface fontFile(String path, Typeface fallback) {
        if (path == null) {
            return fallback;
        }
        try {
            Typeface face = Typeface.createFromFile(path);
            return face != null ? face : fallback;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    /** The app's "Glow": a sung word's halo, and the whole-line glow under the glyphs. */
    void setWordGlow(boolean glow) {
        if (wordGlow == glow) {
            return;
        }
        wordGlow = glow;
        stillGen++;
        wake();
    }

    /** The app's "Blur distant lines": lines away from the active one soften with distance. */
    void setDistanceBlur(boolean blur) {
        if (distanceBlur == blur) {
            return;
        }
        distanceBlur = blur;
        if (!blur && blurTweens != null) {
            // Clearing the switch is a snap, the same way a touch scroll clears the blur at once.
            for (LyricsMotion.Tween tween : blurTweens) {
                tween.resetTo(0f);
            }
        }
        stillGen++;
        wake();
    }

    /**
     * How much of the reference's blur the lines draw: 1 is the ported strength, 0 none. A change
     * eases through the tweens like a line moving a step, so dragging the slider in an open panel
     * reads as the blur settling rather than a snap.
     */
    void setBlurStrength(float strength) {
        strength = Math.max(0f, strength);
        if (blurStrength == strength) {
            return;
        }
        blurStrength = strength;
        if (strength <= 0f && blurTweens != null) {
            for (LyricsMotion.Tween tween : blurTweens) {
                tween.resetTo(0f);
            }
        }
        stillGen++;
        wake();
    }

    /** Whether a line the song has already passed keeps the sung look (Phase 47). */
    void setKeepFinishedWhite(boolean keep) {
        if (keepFinishedWhite == keep) {
            return;
        }
        keepFinishedWhite = keep;
        stillGen++;
        wake();
    }

    /**
     * The "Less pronounced motion" switch, handed over as the resolved float: 1.25f off (the
     * default, the phone's boosted amounts) and 1.0f on (the desktop's). The boost lives entirely
     * on the canvas transforms, so a toggle never remeasures.
     */
    void setWordMotionBoost(float boost) {
        if (boost <= 0f) {
            boost = 1f;
        }
        if (wordMotionBoost == boost) {
            return;
        }
        wordMotionBoost = boost;
        stillGen++;
        wake();
    }

    void setShowRomanization(boolean show) {
        if (config.showRomanization == show) {
            return;
        }
        config.showRomanization = show;
        if (layout != null && document != null) {
            remeasure();
        }
        wake();
    }

    void setShowTranslation(boolean show) {
        if (config.showTranslation == show) {
            return;
        }
        config.showTranslation = show;
        if (layout != null && document != null) {
            remeasure();
        }
        wake();
    }

    /** The attribution footer's switch: off re-measures so the column ends at the last lyric. */
    void setShowCredits(boolean show) {
        if (config.showCredits == show) {
            return;
        }
        config.showCredits = show;
        if (layout != null && document != null) {
            remeasure();
        }
        wake();
    }

    void setMinimalDots(boolean minimal) {
        if (config.minimalDots == minimal) {
            return;
        }
        config.minimalDots = minimal;
        if (layout != null && document != null) {
            remeasure();
        }
        wake();
    }

    void setStrings(String title, String body, String offer, String error) {
        emptyTitle = title;
        emptyBody = body;
        offerLabel = offer;
        errorLabel = error;
        wake();
    }

    void setDocument(LyricsDocument value, long position) {
        document = value;
        // Line animation states belong to the lyrics they were computed for: a replacement
        // document starts from fresh seeds exactly like a first load. swapDocument deliberately
        // never sets this - it is the same document re-rendered, and preserving the states across
        // the translation rebuild is the continuity that makes it glide (Phase 51).
        freshDocument = true;
        positionMs = Math.max(0L, position);
        // A fresh document brings a fresh position; there is no seek to remember (a source switch
        // mid-song lands here too, and that one is current playback, not a seek the reader made).
        seekMarkMs = -1L;
        staticProgress = -1f;
        activeIndex = -1;
        previousActiveIndex = -1;
        if (value != null) {
            state = LyricsView.STATE_LYRICS;
        }
        remeasure();
        scroll.reset(0f);
        // The stagger's trail dies with the document: a stale ring replaying the last song's
        // positions is the obvious first bug (Phase 128). remeasure above already cleared it;
        // this stands for the reader's clean-snap rule - a new document never replays anything.
        trail.clear();
        if (value != null) {
            followNow(true);
        }
        wake();
    }

    /**
     * The same document with translations filled in (Phase 51): nothing about the clock, the seek
     * or the reader's scroll moves — the relayout re-derives the aim for the taller rows, which is
     * exactly what keeps the sung line where it was on screen while the column reflows.
     */
    void swapDocument(LyricsDocument value) {
        if (value == null) {
            return;
        }
        if (document != null && !sameContent(document, value)) {
            // Defensive: a swap is only ever the translation engine's rebuild of the shown
            // document. Anything else goes through setDocument, which resets the panel properly.
            return;
        }
        document = value;
        remeasure();
        wake();
    }

    /** Line-for-line equality of timing and text, what a translation rebuild preserves. */
    private static boolean sameContent(LyricsDocument a, LyricsDocument b) {
        if (a.lines.size() != b.lines.size()) {
            return false;
        }
        for (int i = 0; i < a.lines.size(); i++) {
            LyricsDocument.LyricsLine first = a.lines.get(i);
            LyricsDocument.LyricsLine second = b.lines.get(i);
            if (first.startMs != second.startMs || first.endMs != second.endMs
                    || first.isBackground != second.isBackground
                    || !first.text.equals(second.text)) {
                return false;
            }
        }
        return true;
    }

    void setState(int value) {
        state = value;
        if (state != LyricsView.STATE_LYRICS) {
            document = null;
            layout = null;
        }
        // A state flip mid-press leaves no pill to hold the shape: the spring parks at rest so
        // the next state view's first press always morphs from the stadium.
        pillShape.snap(0f);
        pillShapePressed = false;
        stillGen++;
        wake();
    }

    void setPlaying(boolean value) {
        boolean was = playing;
        playing = value;
        scroll.setPlaying(value);
        if (value && !was && state == LyricsView.STATE_LYRICS && !scroll.dragging()) {
            // Deliberately more eager than the app: the reference's follower only moves when the
            // target line changes (ScrollPolicyController.decide), so a list the reader left far
            // away stays there until the song reaches a new line. Here the pause that never
            // recentres (Phase 37) is undone by play itself - the hand that paused mid-song
            // expects the list back the moment it presses play, not on the next line boundary.
            // A finger still on the list keeps it: the reader is mid-gesture, and the resume
            // cooldown will decide from there.
            scroll.takeBackControl();
            followNow(false);
        }
        if (!value && was && endPoseDue()) {
            // The pause exception to the pause-that-never-recentres: the credit block's end pose
            // is the one place the view must come back even on a pause, because nothing else
            // will - a paused panel gets no position callbacks, so the aim would sit wherever a
            // seek parked it with the credits cut off below (the walk's screenshot).
            scroll.takeBackControl();
            followNow(false);
        }
        // Pressing play is the classic wake: the loop had stopped on the paused, settled panel,
        // and the follower's re-aim above only moves if a tick runs.
        wake();
    }

    /** Whether the credit block's end pose is due: timed lyrics past the last line's end. */
    private boolean endPoseDue() {
        return state == LyricsView.STATE_LYRICS && layout != null && layout.footer != null
                && document != null && document.isTimed() && !document.isEmpty()
                && scrollTimeMs() >= document.endMs();
    }

    void setPosition(long ms) {
        // A jump bigger than a progress tick is a seek, either way: the dot and letter springs
        // would carry their popped pose across it and decay towards rest in a visible graded
        // trail (the reader's report), so they are dropped and rebuilt at rest instead. The word
        // springs (Phase 80) deliberately stay out of this: they glide across a jump - the
        // reference has no seek handling at all, and only the sung-to-not-sung rule resets a line
        // - which is the app's own behaviour over a short seek.
        boolean seek = Math.abs(ms - positionMs) > 1500L;
        if (seek) {
            if (dotSprings != null) {
                dotSpringsDirty = true;
            }
            heldSpringsDirty = true;
            // An outside seek says where the song is now, so a tap mark from before it must not
            // outlive it: left standing, the aim pin re-armed on every backward seek and the
            // view alternated interlude dots and the old line once per break until the clock
            // climbed back to the mark - the reader's 2x / seek-to-zero / repeat-one report,
            // which is what makes this clear Part 4 rather than a tidy-up (Phase 135). Behind
            // the tap-flight guard, because the tap route writes no optimistic position: the
            // flight's progress ticks push pre-tap clocks that enter this branch looking exactly
            // like this seek, and an unguarded clear there would kill the mark mid-flight and
            // fade the lines rewindTo seeded white. Cleared before the state gate, with the
            // trail: a seek while the panel shows something else must not leave stale marks
            // behind either.
            if (SystemClock.uptimeMillis() >= tapFlightUntilMs) {
                seekMarkMs = -1L;
            }
            trail.clear();
        }
        positionMs = Math.max(0L, ms);
        if (state != LyricsView.STATE_LYRICS || layout == null) {
            return;
        }
        // The seek snaps the scroll straight to the new line - the reference's own rule
        // (ScrollManager.kt:19, "jumps of over a second in the song snap straight to the line";
        // ScrollPolicyController's largeSeek): a seekbar, Bluetooth, any outside jump says
        // where the reader wants to be, and easing there - or resting behind the paused hold -
        // leaves the sung line wherever the list happened to sit, its top in the fade with no
        // previous-line tail above it (the Phase 109 side-by-side). The tap-seek never reaches
        // this branch: rewindTo pre-set the position, so the host's callback delta is small
        // and the tap keeps its ease.
        followNow(seek);
        // A seek on a paused panel changes the aim with no clock to carry it: the loop is the
        // only thing that steps the scroll there, so it has to wake.
        wake();
    }

    boolean canScrollUp() {
        return scroll.canScrollUp();
    }

    int state() {
        return state;
    }

    // --- Measurement --------------------------------------------------------------------------

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        // TEMP §BH probe (stripped at green): the whole-document re-layout's cost per flip.
        long bhT0 = android.os.SystemClock.elapsedRealtime();
        super.onSizeChanged(w, h, oldw, oldh);
        // The ceiling rides this height and the anchor - the opening rest's place - so a rotate
        // recomputes it before anything aims. In portrait it computes 0, the old hard top.
        updateRestTop();
        remeasure();
        if (layout != null && document != null) {
            // A document is usually set before the panel has a size, so the snap in setDocument had
            // nothing to measure and was skipped. Take the aim here, once, where a layout exists.
            followNow(true);
        }
        // A resize is the morph's own geometry arriving: the wake also covers a panel that came
        // back to a stopped loop with a new shape to draw.
        wake();
        PlayerSheet.bhSizeLine("lyricsSurface", w, h, bhT0);
    }

    private void remeasure() {
        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0) {
            return;
        }
        float density = getResources().getDisplayMetrics().density;
        float viewport = height;

        LyricsMeasure measured = LyricsMeasure.measure(document, width, height, density, config,
                textPaint, boldPaint);
        layout = measured;
        ensureAvatars(measured.footer);
        // The stagger's row map (Phase 128): rows are lines and dot blocks in document order,
        // both arrays already sorted by top. places is the reference's own build
        // (LyricsView.kt:364-368) - a non-background row increments first, a background vocal
        // and a break share the place of the row before them - and the +1 offset the -1 start
        // leaves cancels in the trail's subtraction. Layout-time work, never per frame.
        int lineCount = measured.lines.length;
        int dotCount = measured.dots.length;
        lineRow = new int[lineCount];
        dotsRow = new int[dotCount];
        shiftScratch = new float[lineCount + dotCount];
        publishedShifts = new float[lineCount + dotCount];
        // The still layer's scratch rides the same relayout (Phase 126B): sized to the lines,
        // reallocated with the row map, and the generation bump declares every cached look
        // stale - a new measure is a new arrangement, upstream's layouts-identity rule.
        stillCurRows = new int[lineCount];
        stillPrevRows = new int[lineCount];
        stillRecRows = new int[lineCount];
        stillPrevScale = new float[lineCount];
        stillPrevAlpha = new float[lineCount];
        stillPrevLit = new float[lineCount];
        stillPrevBlur = new float[lineCount];
        stillPrevPresence = new float[lineCount];
        stillPrevDrawTop = new float[lineCount];
        stillMask = new boolean[lineCount];
        stillDelta = new float[lineCount];
        stillGen++;
        trail.clear();
        int[] places = new int[lineCount + dotCount];
        int li = 0;
        int di = 0;
        int place = -1;
        int row = 0;
        while (li < lineCount || di < dotCount) {
            boolean takeLine = di >= dotCount
                    || (li < lineCount && measured.lines[li].top < measured.dots[di].top);
            if (takeLine) {
                lineRow[li] = row;
                if (!measured.lines[li].background) {
                    place++;
                }
                places[row] = Math.max(place, 0);
                li++;
            } else {
                dotsRow[di] = row;
                place++;
                places[row] = Math.max(place, 0);
                di++;
            }
            row++;
        }
        trail.setPlaces(places);
        int count = measured.lines.length;
        // Consumed here, after the size gate above, so a pre-layout setDocument keeps the flag
        // until the first measure that can actually build the arrays.
        boolean fresh = freshDocument;
        freshDocument = false;
        // Exactly the same size, not merely room: a shorter song used to keep the previous one's
        // springs, so its lines started at whatever brightness and scale the last document left.
        // A fresh document forces the same recreation at an equal count: these are per-document
        // states, and the first frames of a new song must never read the last one's values while
        // tick() eases them to target (upstream 4ca8075).
        if (fresh || scaleTweens == null || scaleTweens.length != count) {
            scaleTweens = new LyricsMotion.Tween[count];
            lineGlowSprings = new LyricsMotion.SpringSimulation[count];
            presenceSprings = new LyricsMotion.SpringSimulation[count];
            presenceGlideTweens = new LyricsMotion.Tween[count];
            alphaTweens = new LyricsMotion.Tween[count];
            litTweens = new LyricsMotion.Tween[count];
            blurTweens = new LyricsMotion.Tween[count];
            for (int i = 0; i < count; i++) {
                scaleTweens[i] = new LyricsMotion.Tween();
                lineGlowSprings[i] = new LyricsMotion.SpringSimulation(
                        LyricsMotion.LINE_GLOW_FREQUENCY, LyricsMotion.LINE_GLOW_DAMPING);
                // Open and fold step on the scroll's own spring (0580c6a): the rows below then
                // move once with the vocal, and the fold lands where the scroll is headed
                // (see the retirement note by LyricsMotion.PRESENCE_SETTLE). Phase 153: the
                // spring is built on the active style's constants - Smooth shares the smooth
                // scroll's 1 Hz/1.0, so the fold cannot bounce under a glide-less scroll -
                // while the glide tween beside it is built for every style and only runs
                // under SCROLL_STYLE_GLIDE.
                presenceSprings[i] = newPresenceSpring();
                // A vocal starts where the song is: open if it or its lead is singing right now.
                presenceSprings[i].resetTo(presenceOpen(measured.lines[i]) ? 1f : 0f);
                presenceGlideTweens[i] = new LyricsMotion.Tween();
                // The tween seeds from the spring's own answer, so both animators start at the
                // same place whichever style is live.
                presenceGlideTweens[i].resetTo(presenceSprings[i].value());
                // A line starts small, where the spring used to rest; the tick holds word-synced
                // lines at 1 from the first frame.
                scaleTweens[i].resetTo(LyricsMotion.INACTIVE_SCALE);
                lineGlowSprings[i].resetTo(0f);
                alphaTweens[i] = new LyricsMotion.Tween();
                alphaTweens[i].resetTo(LyricsMotion.QUIET_OPACITY);
                litTweens[i] = new LyricsMotion.Tween();
                // Nothing is lit until the clock says which line is being sung.
                litTweens[i].resetTo(0f);
                blurTweens[i] = new LyricsMotion.Tween();
                blurTweens[i].resetTo(0f);
            }
        }
        // The dot springs are laid out per break here and stepped from tick(); the count has to
        // match exactly, not merely leave room: a song with the same number of breaks as the last
        // one kept the previous song's springs, so its dots ran on the wrong clock. A fresh
        // document forces the same rebuild at an equal break count (upstream's "interlude
        // offsets", 4ca8075): the open/fade tweens are seeded from the singer's position below,
        // and reusing the last song's mid-fade values would start its breaks on the wrong clock.
        if (fresh || dotSprings == null || dotSprings.length != measured.dots.length) {
            dotSprings = new LyricsMotion.SpringSimulation[measured.dots.length][][];
            dotOpenTweens = new LyricsMotion.Tween[measured.dots.length];
            dotOpenTargets = new float[measured.dots.length];
            dotRoomTweens = new LyricsMotion.Tween[measured.dots.length];
            dotRoomPhase = new int[measured.dots.length];
            dotRoomStartMs = new long[measured.dots.length];
            dotFadeTweens = new LyricsMotion.Tween[measured.dots.length];
            dotFadeTargets = new float[measured.dots.length];
            dotCollapse = new float[measured.dots.length + 1];
            for (int i = 0; i < measured.dots.length; i++) {
                LyricsMeasure.Dots block = measured.dots[i];
                dotSprings[i] = new LyricsMotion.SpringSimulation[3][];
                for (int d = 0; d < 3; d++) {
                    dotSprings[i][d] = new LyricsMotion.SpringSimulation[]{
                            new LyricsMotion.SpringSimulation(
                                    LyricsMotion.DOT_SCALE_FREQUENCY, LyricsMotion.DOT_SCALE_DAMPING),
                            new LyricsMotion.SpringSimulation(
                                    LyricsMotion.DOT_Y_OFFSET_FREQUENCY,
                                    LyricsMotion.DOT_Y_OFFSET_DAMPING),
                            new LyricsMotion.SpringSimulation(
                                    LyricsMotion.DOT_GLOW_FREQUENCY, LyricsMotion.DOT_GLOW_DAMPING),
                            new LyricsMotion.SpringSimulation(
                                    LyricsMotion.DOT_OPACITY_FREQUENCY,
                                    LyricsMotion.DOT_OPACITY_DAMPING),
                    };
                }
                resetDotSprings(i);
                // A block starts wherever its own clock says it is: the reference creates each
                // animation at its target (Animatable(target), LyricsAnimator.kt:700), so a document
                // opened during a break shows that row already open and every other row shut.
                // Starting them all open made the whole list collapse on the first frame.
                boolean playing = positionMs >= block.startMs
                        && positionMs < block.endMs - LyricsMotion.PRE_HIDDEN_DOT_LINE_MS;
                dotOpenTweens[i] = new LyricsMotion.Tween();
                dotOpenTweens[i].resetTo(playing ? 1f : 0f);
                dotOpenTargets[i] = playing ? 1f : 0f;
                // The instrument's room tail is seeded from the same clock state, so a mode
                // picked mid-song arms from where the room actually is (the r6 twin lesson:
                // a twin seeded from the measure default started from a state that never
                // existed and jumped the rows at the collapse).
                dotRoomTweens[i] = new LyricsMotion.Tween();
                dotRoomTweens[i].resetTo(playing ? 1f : 0f);
                dotRoomPhase[i] = ROOM_MIRROR;
                dotRoomStartMs[i] = 0L;
                // The fade follows the singer rather than the scroll, and is built at its target
                // the same way, so a document opened mid-break does not fade in from black.
                boolean lit = positionMs >= block.startMs && positionMs < block.endMs;
                dotFadeTweens[i] = new LyricsMotion.Tween();
                dotFadeTweens[i].resetTo(lit ? 1f : 0f);
                dotFadeTargets[i] = lit ? 1f : 0f;
            }
            lastContentHeight = -1f;
            lastAimHeight = -1f;
        }
        // A relayout drops the springs whatever the count did: a new measure is a new arrangement
        // (the reference clears every spring map when the lines list itself changes,
        // LyricsAnimator.kt:262-270), and reusing springs laid out for the old one starts them
        // from poses the new clock never produced.
        if (dotSpringsLayout != measured) {
            dotSpringsLayout = measured;
            if (dotSprings != null) {
                for (int i = 0; i < dotSprings.length; i++) {
                    resetDotSprings(i);
                }
            }
        }

        // The held-word letter springs are rebuilt for every measure rather than kept by count: a
        // song's long words and their letters differ from the last one's, and the reference clears
        // every spring map when the lines list itself changes (LyricsAnimator.kt:262-270). After
        // the build each spring is pinned to the pose the singer's position dictates, so a
        // document opened mid-word shows that word's moment rather than a rise replayed from rest
        // (the reference's Animatable(target) lazy init, :700).
        int heldCount = 0;
        for (LyricsMeasure.Line line : measured.lines) {
            for (int w = 0; w < line.words.length; w++) {
                if (line.words[w].emphasized && line.words[w].letterX != null) {
                    heldCount++;
                }
            }
        }
        heldSprings = new LyricsMotion.SpringSimulation[heldCount][];
        heldWords = new LyricsMeasure.Word[heldCount];
        int held = 0;
        for (LyricsMeasure.Line line : measured.lines) {
            for (int w = 0; w < line.words.length; w++) {
                LyricsMeasure.Word word = line.words[w];
                if (!word.emphasized || word.letterX == null) {
                    continue;
                }
                word.springIndex = held;
                heldWords[held] = word;
                int letters = word.letterX.length;
                LyricsMotion.SpringSimulation[] springs =
                        new LyricsMotion.SpringSimulation[letters * 3];
                for (int k = 0; k < letters; k++) {
                    springs[3 * k] = new LyricsMotion.SpringSimulation(SCALE_FREQUENCY,
                            LyricsMotion.LETTER_SCALE_DAMPING);
                    springs[3 * k + 1] = new LyricsMotion.SpringSimulation(LIFT_FREQUENCY,
                            LyricsMotion.LETTER_Y_OFFSET_DAMPING);
                    // The halo's spring is the word glow's own pair: it carries a letter's level
                    // and its tail away once the word has ended.
                    springs[3 * k + 2] = new LyricsMotion.SpringSimulation(
                            LyricsMotion.WORD_GLOW_FREQUENCY, LyricsMotion.WORD_GLOW_DAMPING);
                }
                heldSprings[held] = springs;
                held++;
            }
        }
        heldSpringsDirty = false;
        stepHeldWordSprings(0f, true);

        // The per-word springs are rebuilt for every measure like the letters': three per word of
        // every line - scale, lift, glow - each snapped to its spline's resting value (the
        // reference's WordSprings lazy init, LyricsAnimator.kt:177-182). An untouched line holds
        // that rest, which is exactly the pose the clock read used to draw; only the active and
        // still-finalising lines step from tick(), so a document opened mid-song settles in from
        // rest the way the app's springs do on their first frames.
        wordSprings = new LyricsMotion.SpringSimulation[measured.lines.length][];
        wordSpringsLive = new boolean[measured.lines.length];
        for (int i = 0; i < measured.lines.length; i++) {
            LyricsMeasure.Line line = measured.lines[i];
            LyricsMotion.SpringSimulation[] springs =
                    new LyricsMotion.SpringSimulation[line.words.length * 3];
            for (int w = 0; w < line.words.length; w++) {
                springs[w * 3] = new LyricsMotion.SpringSimulation(SCALE_FREQUENCY, SCALE_DAMPING);
                springs[w * 3].resetTo(LyricsMotion.WORD_SCALE.at(0f));
                springs[w * 3 + 1] = new LyricsMotion.SpringSimulation(LIFT_FREQUENCY,
                        LyricsMotion.WORD_Y_OFFSET_DAMPING);
                springs[w * 3 + 1].resetTo(LyricsMotion.WORD_Y_OFFSET.at(0f));
                springs[w * 3 + 2] = new LyricsMotion.SpringSimulation(
                        LyricsMotion.WORD_GLOW_FREQUENCY, LyricsMotion.WORD_GLOW_DAMPING);
                springs[w * 3 + 2].resetTo(LyricsMotion.WORD_GLOW.at(0f));
            }
            wordSprings[i] = springs;
        }

        if (document != null) {
            // Every line may have moved (romanization, translation, a new size), so the next aim
            // jumps to the new place and the sung line stays where it was on screen.
            scroll.onRelayout();
        }
        scroll.setBounds(scrollBound(measured.contentHeight));
        // The glide's duration is measured in reference CSS pixels, not device ones: the app
        // scales by the lyric face against its 56 px desktop size (LyricsView.kt:218).
        float perReferencePx = measured.baseFontPx / LyricsMotion.REFERENCE_LYRIC_SIZE_CSS_PX;
        scroll.setPxPerReferencePx(perReferencePx);
        // The presence glide measures its durations in the same unit (Phase 153), gated like the
        // scroll's own setter so a degenerate face size can never divide a duration by ~0.
        if (perReferencePx > 0.01f) {
            pxPerReferencePx = perReferencePx;
        }
    }

    // --- Lifecycle ----------------------------------------------------------------------------

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        lastFrameMs = SystemClock.uptimeMillis();
        // wake() instead of a bare post: a GONE panel (the cover side's collapsed lyrics) is
        // attached but aggregated-invisible, and the aggregated callback lands right after this
        // one and stops the loop again. Posting unconditionally here burned a frame per attach.
        wake();
    }

    @Override
    protected void onDetachedFromWindow() {
        attached = false;
        Choreographer.getInstance().removeFrameCallback(frameCallback);
        super.onDetachedFromWindow();
    }

    @Override
    public void onVisibilityAggregated(boolean isVisible) {
        super.onVisibilityAggregated(isVisible);
        visible = isVisible;
        if (isVisible) {
            // Back on screen. The loop may have been stopped while nothing could see the panel -
            // the sheet survives minimize/screen-off by design (PlayerSheet's dismissal guard) -
            // so re-arm it: the clamped dt swallows the gap, and a playing clock or an unfinished
            // settle resumes from there. Same pattern as LyricsBackgroundView.
            wake();
        } else {
            Choreographer.getInstance().removeFrameCallback(frameCallback);
        }
    }

    /**
     * Redraws and re-arms the frame loop if it had gone to sleep. An idle panel - paused, every
     * spring at rest - stops posting (see the callback), so anything that can change what it
     * shows, a setter, a touch or a size change, must come through here: {@code invalidate()}
     * alone would draw once and leave the next motion one tick behind, or never start at all.
     */
    private void wake() {
        invalidate();
        if (attached && visible) {
            Choreographer.getInstance().removeFrameCallback(frameCallback);
            Choreographer.getInstance().postFrameCallback(frameCallback);
        }
    }

    // --- Clock --------------------------------------------------------------------------------

    /**
     * Advances the springs and the scroll for the time since the last frame. The playback clock is
     * pushed in by the player; this only smooths what the layout does between those pushes.
     *
     * <p>Returns whether anything can still change: a spring or tween mid-flight, a scroll still
     * chasing its aim, an active line that just changed. The frame callback stops the loop when
     * this comes back false with playback paused, so the answer has to be conservative - every
     * check below asks <em>before</em> stepping, so the frame a settle finishes still counts as
     * moved and its final state is the one that gets drawn.
     */
    private boolean tick(long frameNanos) {
        long now = SystemClock.uptimeMillis();
        long elapsed = now - lastFrameMs;
        if (elapsed <= 0L) {
            return false;
        }
        if (elapsed > MAX_FRAME_MS) {
            elapsed = MAX_FRAME_MS;
        }
        lastFrameMs = now;
        float dt = elapsed / 1000f;

        // The state pill's shape spring steps ahead of the lyrics gate: a state view has no
        // document and would early-return below every frame, and the pill is exactly what a
        // state view shows. Its own settle ends the loop again (the Phase 65A rest rule).
        boolean moved = pillShape.step(dt);
        if (state != LyricsView.STATE_LYRICS || layout == null) {
            return moved;
        }

        int active = activeLineIndex();
        if (active != activeIndex) {
            previousActiveIndex = activeIndex;
            activeIndex = active;
            moved = true;
        }
        moved |= stepPresence(dt, now);
        // The Refined footer's dim eases while the loop is alive; reaching its target lets the
        // loop die again like every other stepper here.
        moved |= stepFooterDim(dt);
        // The end pose's crossing hook: a play-through crosses the last line's end between
        // position callbacks, so the tick takes the one-shot re-aim the moment the gate opens
        // (the pause path has its own hook in setPlaying).
        if (endPoseDue()) {
            if (!endPoseFired) {
                endPoseFired = true;
                followNow(false);
            }
        } else {
            endPoseFired = false;
        }
        // The return covers every dot tween - glyphs, shift twin and fade - and only feeds the
        // loop keep: since walk r5 the peel no longer gates on the transition at all (the shift
        // twin's smooth landing made the history safe to sample straight through).
        moved |= updateInterludes(now);
        moved |= stepDotSprings(dt);
        // A seek re-pins the letter springs to the pose the new position dictates before they
        // step, so nothing unwinds a pose from the future across the jump.
        boolean snapLetters = heldSpringsDirty;
        heldSpringsDirty = false;
        boolean heldMoved = stepHeldWordSprings(snapLetters ? 0f : dt, snapLetters);
        moved |= heldMoved;
        // The still layer's belt (Phase 126B): held letters ride no compared array, so a held
        // motion busts the whole cache for this frame; the next frame re-judges from scratch.
        stillHeldMoved = heldMoved;

        LyricsMeasure.Line[] lines = layout.lines;
        boolean lineMode = isLineMode();
        // While an instrumental break plays, its dots stand in for the line being sung: nothing is
        // active, so nothing is enlarged and the lyrics behind the dots sit back at their own size.
        boolean interlude = inDotsBlock();
        for (int i = 0; i < lines.length; i++) {
            LyricsMeasure.Line line = lines[i];
            int distance = distanceOfIndex(line.index);
            // Active is each line's own window, not only the aim's: while two leads sing at once
            // both carry the active treatment (the reference's active set, not its anchor), while
            // the distance blur and the dim below keep measuring from the aim alone.
            boolean isActive = !interlude && lineCoversClock(line);
            // Only a line-synced song enlarges a whole line (LyricsAnimator's Line branch:
            // ACTIVE_LINE_SCALE while active, 1f otherwise). A word-synced song keeps every line at
            // its own size and lets the word being sung do the growing, which is that file's
            // syllable branch: 1f while active, INACTIVE_SCALE for the rest. Applying the line
            // factor to both made a syllable song's active line swell as well, which the app never
            // does; the reader spotted the missing line growth and this is the pair of rules.
            float targetScale = lineMode
                    ? (isActive ? LyricsMotion.ACTIVE_LINE_SCALE : 1f)
                    : (isActive ? 1f : LyricsMotion.INACTIVE_SCALE);
            if (lineMode) {
                // The reference tweens the active line to 1.05 over 200 ms with SCALE_EASING and
                // lifts nothing (animateTweenScale, LyricsAnimator.kt:806-815, target :334-335);
                // the spring chase on the word tuning and the invented -0.012 em lift are gone
                // with Phase 80 - the reference has no line lift to port.
                scaleTweens[i].retarget(targetScale, LyricsMotion.LINE_TRANSITION_MS, now);
                moved |= scaleTweens[i].moving();
                scaleTweens[i].step(now, LyricsMotion.SCALE_EASING);
            } else {
                // A word-synced song moves nothing but the word being sung: the reference's own
                // syllable branch shrinks the other lines to INACTIVE_SCALE, which on a phone reads
                // as the whole line swelling and settling every time the singer reaches it. Held at
                // 1 and level, so the line is a fixed frame and only the words move inside it.
                scaleTweens[i].resetTo(1f);
            }

            if (lineMode && lineGlowSprings != null) {
                // Line mode blooms on its own spring and peaks mid-line; the word glow above is
                // word-synced territory and keeps its own frequency.
                float lineProgress = LyricsMotion.progress(line.startMs, line.endMs,
                        sungClockMs());
                lineGlowSprings[i].setGoal(isActive
                        ? LyricsMotion.lineGlowSpline(lineProgress) : 0f, false);
                moved |= !lineGlowSprings[i].settled();
                lineGlowSprings[i].step(dt);
            }

            // The words' own springs (Phase 80): an active line's words chase their per-word
            // targets, a sung line keeps stepping toward its final pose while its next line is not
            // sung yet or any word has not settled, and a line the song has backed out of drops to
            // rest - the reference's animateWord / finalizeWord / forgetLine scope
            // (LyricsAnimator.kt:848-908, :1076-1116, :1206-1215). A not-sung line is never
            // touched, and its springs hold the rest the clock read used to draw.
            moved |= stepLineWordSprings(i, line, interlude, dt);

            // A line lights as it becomes the one being sung, easing up over the app's
            // LINE_TRANSITION_MS instead of snapping - the soft rise a reached line's translation
            // and every other lit share come in on (Phase 87). What a line does once the song has
            // passed it is the reader's choice (Phase 47): by default it stays lit, because a line
            // he has already heard should still read as sung when he scrolls back, while the
            // reference eases it back to the unlit colour over LINE_SETTLE_MS. With that switch
            // off the reference's own rule runs instead: only the line being sung stays lit, and a
            // heard line settles to grey like the ones still ahead.
            //
            // After a seek the position sits exactly on the tapped line's start, which the plain
            // rule reads as "already sung" and lights it the moment the seek lands. The mark says
            // where playback is headed instead, so that line and everything after it stay grey
            // until the song actually runs past them (LyricsSurface.rewindTo).
            boolean seeked = seekMarkMs >= 0L && positionMs <= seekMarkMs;
            boolean sung = seeked
                    ? line.startMs < positionMs
                    : (isActive || (positionMs > 0 && line.startMs <= positionMs));
            boolean white = keepFinishedWhite ? sung : isActive;
            if (white && seeked && isActive) {
                // A tap-seek re-aims instantly: rewindTo greyed this line, and the retarget below
                // would now fade it up, which is new motion on a scrub (Phase 87's checkpoint).
                // Pin the way the old resetTo did; once the mark clears, the ordinary rule - and
                // the ordinary rise - take over.
                litTweens[i].resetTo(1f);
            } else if (white) {
                // The rise is the app's `.line` transition, not a snap (LyricsAnimator.kt:147):
                // everything the lit tween feeds - the word-line supplement's DIM/BRIGHT share
                // (drawWordLine), the sung word's lit stop (drawWord) and a line-synced row's
                // UNLIT share (drawTextRows) - eases up on it, which is the soft fade the app's
                // translation makes when its line is reached, its alpha riding the line's
                // animated opacity in every state
                // (TranslationRenderer.drawTranslationText:20-28). Snapping here was the jump.
                // The retarget no-ops once 1 is held, so a steady white line costs what resetTo
                // cost.
                litTweens[i].retarget(1f, LyricsMotion.LINE_TRANSITION_MS, now);
                moved |= litTweens[i].moving();
                litTweens[i].step(now, LyricsMotion.CSS_EASE);
            } else {
                litTweens[i].retarget(0f, LyricsMotion.LINE_SETTLE_MS, now);
                moved |= litTweens[i].moving();
                litTweens[i].step(now, LyricsMotion.CSS_EASE);
            }

            // Distance blur: a touch scroll clears it at once, otherwise a line softens and
            // sharpens over BLUR_FADE_MS as the singer moves past it (AppleMusicMotion.BLUR_FADE_MS,
            // and the reference snaps while the reader is dragging).
            // A lit line is sharp as well as white: softening it back is what made a line the
            // reader had just heard look like the ones he had not reached yet. With finished lines
            // unlit (Phase 47) the distance rule reaches them like any other line.
            //
            // The ladder is the app's own Spicy one (Phase 67): the active line and the anchor are
            // sharp and every other line is linear in its distance, so a line that keeps the aim
            // without singing - through a gap between lines or an interlude's dots - stays sharp,
            // exactly what applyBlur does. The old Apple remap that read the anchor's 0 as a heard
            // line is gone with that ladder. The song's opening anchors the same ladder one slot
            // before the first lead - the slot the app's synthesized leading interlude line takes
            // (distanceOfIndex) - so the first line sits at distance 1 instead of the flat far
            // blur the no-active fallback used to answer.
            boolean noBlur;
            float blurTarget;
            if (!distanceBlur || scroll.holding() || blurStrength <= 0f) {
                blurTarget = 0f;
            } else if (line.background && foldBackground) {
                // A background vocal is sharp while it is being sung - its own window or its
                // lead's - and takes the full ladder otherwise: the reference's sharp gate reads
                // the sung state, not the openness (0580c6a), so a vocal held open past its line
                // blurs like the heard line it is. The generic path has no background share.
                blurTarget = lineCoversClock(line)
                        ? 0f : LyricsMotion.spicyBlurPx(distance) * blurStrength;
            } else {
                blurTarget = white ? 0f : LyricsMotion.spicyBlurPx(distance) * blurStrength;
            }
            noBlur = blurTarget <= 0f;
            if (noBlur) {
                blurTweens[i].resetTo(blurTarget);
            } else {
                blurTweens[i].retarget(blurTarget, LyricsMotion.BLUR_FADE_MS, now);
                moved |= blurTweens[i].moving();
                blurTweens[i].step(now, LyricsMotion.CSS_EASE);
            }

            // The switch decides exactly one thing: whether a heard line keeps the lit level. The
            // unread level is the same flat 0.51 in both switch states (Phase 83) - the distance
            // ladder the switch used to run under itself mixed the app's two style families and
            // shifted the whole panel on a flip, so it is gone. A drag still lifts the panel for
            // reading, but only under the switch: with it off the app's own rule holds, the line's
            // state alone decides and a drag lifts nothing.
            float targetAlpha = white ? LyricsMotion.READ_OPACITY : LyricsMotion.QUIET_OPACITY;
            if (keepFinishedWhite && scroll.holding()) {
                targetAlpha = LyricsMotion.readingOpacity(distance);
            }
            // The Spicy style's line transition (Phase 80): a tween over LINE_TRANSITION_MS with
            // OPACITY_EASING, where the Apple style's exponential approach over its 700 ms
            // OPACITY_MS used to run. The reference's Line branch swaps the easing for
            // SCALE_EASING (LyricsAnimator.kt:767); this keeps OPACITY_EASING for both modes on
            // purpose - the plan's audit read the word-synced branch (:768) - and the nuance waits
            // for a line-synced side-by-side.
            alphaTweens[i].retarget(targetAlpha, LyricsMotion.LINE_TRANSITION_MS, now);
            moved |= alphaTweens[i].moving();
            alphaTweens[i].step(now, LyricsMotion.OPACITY_EASING);
        }

        // The follower's cooldown is a per-frame duty like the step itself: it counts from the
        // reader's last motion and needs the aim's visibility, which follow() stored.
        scroll.resumeTick();
        moved |= !scroll.settled();
        // While the reader owns the list the idle loop may not stop: the resume that ends the
        // ownership re-lights the distance blur and the resting alphas, and a paused loop that
        // died the frame the throw ended would never run it - the panel froze in the reading
        // look until the next touch.
        moved |= scroll.holding();
        if (fingerDown && !scroll.dragging()) {
            // A finger on the list catches it where it is (Phase 97, the held branch 1.12.122's
            // lift): a fling whose loop died mid-flight would otherwise resume under the still
            // finger and run the list to an end - the reader's "hold and it scrolls all the way
            // away".
            scroll.catchList();
        } else {
            scroll.step(dt);
        }
        // The stagger's trail records the frame AFTER the scroll has stepped, so it holds the
        // offset this frame actually drew at (the reference records animScrollY after its own
        // updateScroll, LyricsView.kt:591). The reference row is the aim - the line the list is
        // scrolled to, Early Scroll included - not the sung line: upstream feeds its targetIndex
        // (LyricsView.kt:590), and a position-based index would lag the scroll by the lead and
        // snap the peel when the song catches up. Recording uses the Choreographer's own frame
        // nanos, the reference's timebase. The trail is state, never drawn from here: recording
        // inside onDraw would double-record on coverage frames.
        //
        // The hand rule lives on the SAMPLER, upstream's own shape: the reference checks its
        // hand flag directly on the sample (LyricsView.kt:592 - !hideLineBlur && catchingUp),
        // so from the frame the finger lands no row samples and every row draws at the present
        // scroll - the "very smooth and unnoticeable" handover the reader sees in the app. The
        // first cut carried the gate onto the peel target below instead, and the ~375 ms ease
        // window kept the stagger alive under the hand: the first drag movement sampled with a
        // shrinking delay (read as a "line recenter" the list then undid) and the shrinking
        // delay glided the late rows forward on their own - the reported snap (Phase 129).
        // hideBlur is set and cleared at the same two moments as upstream's hideLineBlur
        // (beginDrag/takeBackControl vs ScrollManager.kt:216/:309), so the gate is the same
        // shape.
        //
        // The peel amount survives for one job only - the release re-arm: at release it eases
        // 0->1 and the take-back glide re-peels on the warm history the hold recorded (walk
        // r2's accepted shape - a hard cut while the list is moving jumps the late rows by the
        // movement the peel was lagging them by). Under the hand it is dead state, eased
        // toward 0 and never sampled. The r8 transition dissolve is gone - it hid the cascade
        // instead of fixing the clip, whose real cause was the trail's reference staying at
        // the last sung line through the break (aimRow below).
        boolean peelWanted = !scroll.holding();
        peelAmount += ((peelWanted ? 1f : 0f) - peelAmount)
                * Math.min(1f, dt * LyricsMotion.TRAIL_PEEL_RATE);
        if (staggeredScroll && document != null && document.isTimed()) {
            int aimRow = aimRow();
            if (aimRow >= 0) {
                trail.setReference(aimRow);
            }
            trail.record(frameNanos, scroll.offset(), publishedShifts);
            if (peelAmount > 0.01f && !scroll.holding() && trail.catchingUp(frameNanos)) {
                trailTimeNanos = frameNanos;
                // A row still behind the view keeps the loop alive even once the scroll spring
                // has settled: stopping here would freeze the peel mid-way until something
                // else moved - the reference keeps its frames while trailNow != 0 too
                // (LyricsView.kt:599).
                moved = true;
            } else {
                trailTimeNanos = 0;
            }
        } else {
            trailTimeNanos = 0;
        }
        // The field's presence belongs to the panel, not to the reader's fingers: pushing 0 while
        // they were holding the list is what made the background dim after a touch and sit dim
        // until the next document arrived (the reference only hides the *line* blur).
        return moved;
    }

    // --- Following ----------------------------------------------------------------------------

    /**
     * Opens and closes the interlude rows for this frame.
     *
     * <p>A break is a real row while it is current and collapses to nothing otherwise: the reference
     * animates the row's height (its scroll is handed a heights array each frame) rather than
     * reserving the space, which is why a long intro opens room for its dots as they arrive instead
     * of leaving a hole in the list. It starts closing {@code PRE_HIDDEN_DOT_LINE_MS} before the
     * singing returns, and every row below it moves up by however far it is closed.
     *
     * <p>Returns whether any break's open or fade tween is still running; {@code stepDot} checks
     * each tween between its retarget and its step, so the frame a collapse snaps shut still
     * counts as moved (the overshoot stops make that last snap a visible one).
     */
    private boolean updateInterludes(long now) {
        LyricsMeasure.Dots[] dots = layout.dots;
        LyricsMeasure.Line[] lines = layout.lines;
        float collapsed = 0f;
        float folded = 0f;
        // The same total with every running break already at its target. That is where the rows
        // are headed, and the scroll aims there: chasing the animated total pulled the list
        // down with a closing gap and then pushed it back up for the line taking the room
        // (LyricsView.kt:345-346, "the scroll aims here so it doesn't chase a gap").
        float settled = 0f;
        // The fold the rows will rest at, every vocal judged at its presence goal rather than the
        // value it is still animating through (0580c6a, "where they're headed, not how far
        // they've got"): the scroll moves once, with the fold. The drawn rows below keep the
        // stepped presence, and with presence on the scroll's own spring (stepPresence) the two
        // land together.
        float foldedAim = 0f;
        boolean moved = false;
        dotMovedOut[0] = false;
        dotCollapse[0] = 0f;
        int next = 0;
        for (int i = 0; i < lines.length; i++) {
            LyricsMeasure.Line line = lines[i];
            // The rows above a line decide where it sits, and a break is one of those rows: it has
            // to move with the folds above it as well as with its own opening tween. A break that
            // kept the place it was measured at while the rows moved drew its dots across the line
            // below - which is what an interlude under a folded background vocal looked like.
            while (next < dots.length && dots[next].top < line.top) {
                settled = stepDotAim(dots[next], settled, foldedAim);
                collapsed = stepDot(dots[next], next, now, collapsed, folded, dotMovedOut);
                next++;
            }
            // A folded background vocal gives its room back, and tucks itself up under the line it
            // belongs to while it does (LyricsView.kt:397-401: the shift is BACKGROUND_FOLDED_SHIFT
            // of its own row, the room is the whole slot). The aim judges the same fold and tuck
            // at the goal.
            float fold = line.background ? 1f - presence(i) : 0f;
            float foldAim = line.background ? 1f - presenceGoal(i) : 0f;
            float tuck = fold * line.slot * LyricsMotion.BACKGROUND_FOLDED_SHIFT;
            float tuckAim = foldAim * line.slot * LyricsMotion.BACKGROUND_FOLDED_SHIFT;
            line.drawTop = line.top - collapsed - folded - tuck;
            line.aimTop = line.top - settled - foldedAim - tuckAim;
            folded += fold * line.slot;
            foldedAim += foldAim * line.slot;
        }
        // A break after the last line (an outro) still follows the rows above it.
        for (; next < dots.length; next++) {
            settled = stepDotAim(dots[next], settled, foldedAim);
            collapsed = stepDot(dots[next], next, now, collapsed, folded, dotMovedOut);
        }
        // Publish the drawn shifts for the stagger's trail (Phase 128): row r's shift is the room
        // everything above it has given up - its top less where it is drawn now. Only a content
        // change clones the scratch into the published array; the trail's identity check reads
        // that change as "a fold moved", which keeps the late rows catching up with the scroll
        // standing still (b4d37cd - a fold above moves every row below before the scroll catches
        // up). The aim columns above stay out of it: the trail samples what is drawn.
        for (int i = 0; i < lines.length; i++) {
            shiftScratch[lineRow[i]] = lines[i].top - lines[i].drawTop;
        }
        for (int i = 0; i < dots.length; i++) {
            shiftScratch[dotsRow[i]] = dots[i].top - dots[i].drawTop;
        }
        if (!Arrays.equals(shiftScratch, publishedShifts)) {
            publishedShifts = shiftScratch.clone();
        }
        moved |= dotMovedOut[0];
        float drawnHeight = layout.contentHeight - collapsed - folded;
        float aimVisible = layout.contentHeight - settled - foldedAim;
        if (Math.abs(drawnHeight - lastContentHeight) > 0.5f
                || Math.abs(aimVisible - lastAimHeight) > 0.5f) {
            lastContentHeight = drawnHeight;
            lastAimHeight = aimVisible;
            // The scroll bound stops the content's bottom just past the bottom fade instead of
            // a whole viewport below it: the old max offset (the drawn height alone) let the
            // reader scroll the credits off the top and keep going through empty space (the
            // walk's "more than a whole page past the credits"). The fade depth is the "a
            // little" allowance - at max scroll the block's tail dissolves, its rows readable.
            scroll.setBounds(scrollBound(drawnHeight));
            // The rows above the sung line are moving this frame, so the aim has to move with them;
            // otherwise the list stays put and the lyrics slide out from under the reader while a
            // break opens or closes.
            followNow(false);
        }
        return moved;
    }

    /**
     * Places a break's row where it will come to rest and returns the collapse total as it will
     * be once every row has finished moving, which is what the aim is built from.
     */
    private float stepDotAim(LyricsMeasure.Dots block, float settled, float folded) {
        float open = dotsOpenTarget(block);
        // The row is drawn at top - collapsed - folded, so the aim must carry the same folds:
        // once the follower arrives (settled == collapsed) aim and draw of the same row differ by
        // nothing, exactly as a line's aimTop and drawTop do. Dots are not a background line, so
        // no tuck applies. The return stays breaks-only: aimVisible adds folded separately and
        // must not double-count it (Phase 63 - without this the dots sat above the anchor, past
        // the top edge when the folded echo rows gave back more than a quarter viewport).
        block.aimCentre = block.top - settled - folded + block.centreFromTop * open;
        return settled + block.height * (1f - open);
    }

    /**
     * How open a break's row should be at the scroll time: 1 while it runs, 0 once it is
     * pre-hidden. It is the same rule the opening tween follows, so the aim and the drawing
     * agree on where the row ends up.
     */
    private float dotsOpenTarget(LyricsMeasure.Dots block) {
        long at = scrollTimeMs();
        return at >= block.startMs && at < block.endMs - LyricsMotion.PRE_HIDDEN_DOT_LINE_MS
                ? 1f : 0f;
    }

    /**
     * Pins one break's springs to the resting pose: a quarter small, on the baseline, dark, at
     * 35% fill. Called when the layout is built and whenever the position sits before the break,
     * which is the reference's forgetLine - a seek back into a break replays the dots from rest
     * instead of unwinding a pose from the future (LyricsAnimator.kt:386-390).
     */
    private void resetDotSprings(int index) {
        for (int d = 0; d < 3; d++) {
            LyricsMotion.SpringSimulation[] s = dotSprings[index][d];
            s[0].resetTo(LyricsMotion.DOT_SCALE.at(0f));
            s[1].resetTo(LyricsMotion.DOT_Y_OFFSET.at(0f));
            s[2].resetTo(LyricsMotion.DOT_GLOW.at(0f));
            s[3].resetTo(LyricsMotion.DOT_OPACITY.at(0f));
        }
    }

    /**
     * Steps every break's dot springs toward the pose the singer's position dictates. Each dot's
     * window is a third of the break less {@code DOT_TIME_PADDING_MS}, so the three pop in turn,
     * and the four springs chase the splines at that dot's own progress
     * (LyricsAnimator.animateInterludeDots, :1007-1052). Before a break the springs stay pinned
     * to rest; past it they settle to the final pose, unseen behind the collapsed row.
     */
    private boolean stepDotSprings(float dt) {
        if (dotSprings == null) {
            return false;
        }
        if (dotSpringsDirty) {
            dotSpringsDirty = false;
            for (int i = 0; i < layout.dots.length; i++) {
                resetDotSprings(i);
            }
        }
        boolean moved = false;
        LyricsMeasure.Dots[] blocks = layout.dots;
        for (int i = 0; i < blocks.length; i++) {
            LyricsMeasure.Dots block = blocks[i];
            if (positionMs < block.startMs) {
                resetDotSprings(i);
                continue;
            }
            long spanTotal = Math.max(
                    block.endMs - block.startMs - LyricsMotion.DOT_TIME_PADDING_MS, 90L);
            float span = spanTotal / 3f;
            for (int d = 0; d < 3; d++) {
                long dotStart = block.startMs + (long) (d * span);
                long dotEnd = block.startMs + (long) ((d + 1) * span);
                // The spline input: rest before the dot's window, its own progress inside it,
                // and 1 after - the reference's sample() (:1030-1034).
                float t = positionMs < dotStart ? 0f
                        : (positionMs >= dotEnd ? 1f
                        : LyricsMotion.progress(dotStart, dotEnd, positionMs));
                LyricsMotion.SpringSimulation[] s = dotSprings[i][d];
                s[0].setGoal(LyricsMotion.DOT_SCALE.at(t), false);
                s[1].setGoal(LyricsMotion.DOT_Y_OFFSET.at(t), false);
                s[2].setGoal(LyricsMotion.DOT_GLOW.at(t), false);
                s[3].setGoal(LyricsMotion.DOT_OPACITY.at(t), false);
                for (int k = 0; k < 4; k++) {
                    moved |= !s[k].settled();
                    s[k].step(dt);
                }
            }
        }
        return moved;
    }

    /**
     * Steps - or, when {@code snap} is set, pins - every held word's letter springs toward the
     * targets the singer's position dictates.
     *
     * <p>The targets follow each letter's own timing (LyricsAnimator.animateLetters at v0.20.1,
     * upstream 0742e0c): scale and lift are the letter splines at the letter's own progress
     * ({@code LyricsMotion.letterPoseAt}) and the halo comes up over the first part of the
     * letter and fades over its span to the word's end
     * ({@code LyricsMotion.letterGlowTarget}). Each letter chases them on its own springs -
     * scale at 0.88 Hz / 0.8, lift at 1.45 Hz / 0.75, glow at 1.18 Hz / 0.56 - so a letter
     * swells as it is sung and the letters around it do not rise and fall with it. Before, the
     * targets were sampled at the letter being sung and spread by distance, one rise travelling
     * along the word; that model stays for the settings header's title
     * ({@code LyricsMotion.letterPose}).
     *
     * <p>A word ahead of the singer keeps its letters pinned at rest, the reference's untouched
     * spring. Once a letter is sung its targets are the splines' final values and a halo of 0,
     * and it keeps chasing until it settles - the reference's finalizeWord (:1085) with no
     * timed window.
     *
     * <p>Phase 135: the held letters judge the sung clock - at the mark the previous line's held
     * word reads settled, so the pose glides to rest instead of swinging back to the mid-word
     * letter the raw clock still sat inside.
     */
    private boolean stepHeldWordSprings(float dt, boolean snap) {
        if (heldSprings == null) {
            return false;
        }
        final long sung = sungClockMs();
        boolean moved = false;
        for (int h = 0; h < heldSprings.length; h++) {
            LyricsMeasure.Word word = heldWords[h];
            LyricsMotion.SpringSimulation[] springs = heldSprings[h];
            int count = word.letterX.length;
            if (sung < word.startMs) {
                for (int k = 0; k < count; k++) {
                    springs[3 * k].resetTo(LyricsMotion.LETTER_SCALE.at(0f));
                    springs[3 * k + 1].resetTo(LyricsMotion.LETTER_Y_OFFSET.at(0f));
                    springs[3 * k + 2].resetTo(0f);
                }
                continue;
            }
            for (int k = 0; k < count; k++) {
                float ownProgress = LyricsMotion.progress(word.letterStartMs[k],
                        word.letterEndMs[k], sung);
                float spanProgress = LyricsMotion.progress(word.letterStartMs[k], word.endMs, sung);
                LyricsMotion.letterPoseAt(ownProgress, letterTarget);
                float targetGlow = LyricsMotion.letterGlowTarget(ownProgress, spanProgress);
                if (snap) {
                    springs[3 * k].resetTo(letterTarget[0]);
                    springs[3 * k + 1].resetTo(letterTarget[1]);
                    springs[3 * k + 2].resetTo(targetGlow);
                } else {
                    springs[3 * k].setGoal(letterTarget[0], false);
                    springs[3 * k + 1].setGoal(letterTarget[1], false);
                    springs[3 * k + 2].setGoal(targetGlow, false);
                    moved |= !springs[3 * k].settled() || !springs[3 * k + 1].settled()
                            || !springs[3 * k + 2].settled();
                    springs[3 * k].step(dt);
                    springs[3 * k + 1].step(dt);
                    springs[3 * k + 2].step(dt);
                }
            }
        }
        return moved;
    }

    /** The letter springs of one held word, or null when they have not been built for it. */
    private LyricsMotion.SpringSimulation[] heldWordSprings(LyricsMeasure.Word word) {
        if (heldSprings == null || word.springIndex < 0 || word.springIndex >= heldSprings.length) {
            return null;
        }
        return heldSprings[word.springIndex];
    }

    /**
     * Steps one line's per-word springs (Phase 80). An active line's words chase their per-word
     * targets - the same clamped progress the draw used to read, which lands on the reference's
     * three spline regions (animateWord, LyricsAnimator.kt:865-884) - and a sung line keeps
     * stepping toward its final targets while its next line is not sung yet or any word has not
     * settled (shouldFinalize :826-830, isSettled :838-844), then freezes.
     *
     * <p>Goals are set, never snapped - velocity carries across a retarget (SpringSimulation.kt
     * :26-31) - and outside seeks still glide: no seek re-pin for a scrubber or Bluetooth jump, a
     * word spring gliding over a jump is what the app shows (the letters' {@code
     * heldSpringsDirty} re-pin predates this phase and stays). Phase 135 revises the rest of the
     * old "no seek mark" decision on purpose - its rationale predates the tap-seek mark: during
     * a tap's window the gates AND the targets judge the sung clock (the raw clock is not
     * trusted there - a bounce through the plain gates would re-pop the pose), so the pose
     * follows where the song is <i>headed</i>, the same principle the active state's guard
     * states, instead of swinging back to the mid-sung pose the raw clock still sat inside.
     *
     * @param interlude whether an instrumental break holds the stage (the loop's {@code interlude})
     */
    private boolean stepLineWordSprings(int slot, LyricsMeasure.Line line, boolean interlude,
                                        float dt) {
        LyricsMotion.SpringSimulation[] springs = wordSprings == null
                || slot >= wordSprings.length ? null : wordSprings[slot];
        if (springs == null || springs.length == 0) {
            return false;
        }
        // Phase 135: every gate and target below judges the sung clock, not the raw field.
        final long sung = sungClockMs();
        if (sung < line.startMs) {
            // Backed out - or never reached. Only a line that had been animated resets, the
            // reference's forgetLine (:1206-1215), so an untouched line costs one comparison.
            if (wordSpringsLive[slot]) {
                for (int w = 0; w * 3 + 2 < springs.length; w++) {
                    springs[w * 3].resetTo(LyricsMotion.WORD_SCALE.at(0f));
                    springs[w * 3 + 1].resetTo(LyricsMotion.WORD_Y_OFFSET.at(0f));
                    springs[w * 3 + 2].resetTo(LyricsMotion.WORD_GLOW.at(0f));
                }
                wordSpringsLive[slot] = false;
                return true;
            }
            return false;
        }
        // A background vocal sings with its lead (the same pair of windows presenceOpen opens a
        // vocal on), and a break empties the active set, so the line whose span the clock sits in
        // freezes there - exactly as the reference's loop skips it.
        boolean leadSinging = false;
        if (line.background) {
            LyricsMeasure.Line lead = leadOf(line);
            leadSinging = lead != null && sung >= lead.startMs && sung <= lead.endMs;
        }
        boolean singing = !interlude && (sung <= line.endMs || leadSinging);
        if (!singing) {
            if (sung > line.endMs) {
                // Sung: keep stepping toward the final pose while the next line is not sung yet,
                // or while any word has not settled - the reference's finalize scope, whose
                // isSettled note is why the settled test runs when the adjacency check fails.
                LyricsMeasure.Line[] lines = layout.lines;
                boolean finalize = slot + 1 >= lines.length
                        || sung <= lines[slot + 1].endMs;
                if (!finalize && wordSpringsSettled(springs, line)) {
                    return false;
                }
            } else {
                return false;
            }
        }
        wordSpringsLive[slot] = true;
        boolean moved = false;
        for (int w = 0; w * 3 + 2 < springs.length; w++) {
            LyricsMeasure.Word word = line.words[w];
            float p = LyricsMotion.progress(word.startMs, word.endMs, sung);
            springs[w * 3].setGoal(LyricsMotion.wordScale(p), false);
            springs[w * 3 + 1].setGoal(LyricsMotion.wordYOffset(p), false);
            springs[w * 3 + 2].setGoal(LyricsMotion.wordGlow(p), false);
            for (int k = w * 3; k <= w * 3 + 2; k++) {
                moved |= !springs[k].settled();
                springs[k].step(dt);
            }
        }
        return moved;
    }

    /**
     * The reference's own settle test (isSettled, LyricsAnimator.kt:838-844): every word's springs
     * at goal and its glow below 0.02 - a sung line whose glow has not finished decaying keeps
     * stepping even after its next line has started singing.
     */
    private boolean wordSpringsSettled(LyricsMotion.SpringSimulation[] springs,
                                       LyricsMeasure.Line line) {
        for (int w = 0; w * 3 + 2 < springs.length && w < line.words.length; w++) {
            for (int k = 0; k < 3; k++) {
                if (!springs[w * 3 + k].settled()) {
                    return false;
                }
            }
            if (springs[w * 3 + 2].value() >= 0.02f) {
                return false;
            }
        }
        return true;
    }

    /**
     * True when a word's fill is still its flat dim stop at identity pose: the clock has not
     * reached it and its springs hold rest. That is the whole entry condition for the waiting
     * tail's one-pass layer (Phase 59) - an unsung word's fill does not depend on the line's lit
     * share at all, and at rest there is no halo to skip, so the layer renders exactly what the
     * ordinary path would and the flip between the two happens at zero visual difference. The
     * glow threshold is the halo draw's own 0.02, so a word that still glows never takes the
     * layer and nothing pops.
     */
    private boolean wordWaits(int slot, int index, LyricsMeasure.Word word) {
        if (LyricsMotion.progress(word.startMs, word.endMs, positionMs) > 0f) {
            return false;
        }
        if (wordSprings == null || slot < 0 || slot >= wordSprings.length
                || wordSprings[slot] == null || (index + 1) * 3 > wordSprings[slot].length) {
            return true;    // the spline fallback reads rest at progress 0
        }
        if (!wordSpringsLive[slot]) {
            return true;    // forgetLine reset the springs to exact rest
        }
        LyricsMotion.SpringSimulation[] springs = wordSprings[slot];
        for (int k = index * 3; k <= index * 3 + 2; k++) {
            if (!springs[k].settled()) {
                return false;
            }
        }
        return springs[index * 3 + 2].value() < 0.02f;
    }

    /**
     * One spring triple per word of every line - scale, lift, glow - built with the layout and
     * dropped on every relayout, the heldSprings pattern (the reference clears every spring map
     * when the lines list itself changes, LyricsAnimator.kt:262-270). Indexed
     * {@code [line][word * 3 + kind]}, kind 0 the scale, 1 the lift in em, 2 the glow. Each starts
     * snapped to its spline's resting value, the reference's lazy init (WordSprings, :177-182), so
     * an untouched line draws at rest exactly as the old clock read did, and a document opened
     * mid-song settles in from rest on its first frames the way the app's do.
     */
    private LyricsMotion.SpringSimulation[][] wordSprings;
    /**
     * Whether each line's word springs have been animated since their last reset - the other half
     * of the sung-to-not-sung rule: a line the song has backed out of drops its springs to rest
     * (the reference's forgetLine, :1206-1215). A seek sets no dirty flag here on purpose - word
     * springs glide across a jump the way the app's do, where the letters' re-pin predates this
     * phase and stays.
     */
    private boolean[] wordSpringsLive;

    // --- The interlude close (Phase 156): the room follows the scroll style --------------------

    /**
     * The room's own tail tween, per break — armed at the collapse's release. Through the swell
     * the room mirrors the glyphs' tween byte for byte (the r10 lockstep); at the release it
     * leaves them and glides shut on its own curve, so the rows after the interlude glide into
     * place instead of yanking with the dots' snap (the reader's 2026-11-20 report; the Phase
     * 128 r10 trade he rejected, tuned live through the A/B dial's three walk rounds).
     */
    private LyricsMotion.Tween[] dotRoomTweens;
    /** ROOM_MIRROR = the room rides the glyphs' tween (through the swell); ROOM_TAIL = gliding. */
    private int[] dotRoomPhase;
    /** The uptime ms the break's collapse started, so the release is judged from the flip. */
    private long[] dotRoomStartMs;
    private static final int ROOM_MIRROR = 0;
    private static final int ROOM_TAIL = 1;
    /**
     * Where the glyphs' stops curve crosses zero upward — the swell ends and the snap begins —
     * as a fraction of DOT_GROUP_COLLAPSE_MS, derived from the shipped stops so the room's
     * lockstep holds exactly to the same frame the curve changes character. The crossing sits
     * between the (0.723, -0.074) and (0.767, 0.006) stops: 305 ms of the 400.
     */
    private static final int INTERLUDE_ROOM_RELEASE_MS = deriveRoomReleaseMs();
    /**
     * The room's fixed closing tail for the non-glide styles, after the release — the dial's
     * winner for smooth ("2 is still better rn"); glide paces the tail on the scroll's own
     * formula instead (the reader's "the same stagger as the scroll anim"), and apple never
     * arms a tail at all (byte-today: the reference's yank and the r10 trade stand there).
     */
    private static final int INTERLUDE_ROOM_TAIL_MS = 300;

    private static int deriveRoomReleaseMs() {
        float[] stops = LyricsMotion.DOT_COLLAPSE_STOPS;
        for (int i = 0; i + 3 < stops.length; i += 2) {
            if (stops[i + 1] < 0f && stops[i + 3] >= 0f) {
                float f = (0f - stops[i + 1]) / (stops[i + 3] - stops[i + 1]);
                return Math.round((stops[i] + (stops[i + 2] - stops[i]) * f)
                        * LyricsMotion.DOT_GROUP_COLLAPSE_MS);
            }
        }
        return LyricsMotion.DOT_GROUP_COLLAPSE_MS;
    }

    /**
     * Advances one break's opening tween and places its row, returning the new collapse total. The
     * row's own top moves with the folds above it, which is what keeps the dots in the space the
     * break actually opens.
     */
    private float stepDot(LyricsMeasure.Dots block, int index, long now, float collapsed,
                          float folded, boolean[] movedOut) {
        // The row's own timing follows the scroll's, early scroll included: the reference opens it
        // from scrollTime, not from the singer's position (LyricsView.kt:377-378).
        float target = dotsOpenTarget(block);
        LyricsMotion.Tween tween = dotOpenTweens[index];
        // Only a change of target may start a tween: retargeting the same goal every frame would
        // restart it from the value on screen and the row would never finish opening. The shift
        // twin retargets with the raw one, on the same change.
        boolean retarget = dotOpenTargets[index] != target;
        if (retarget) {
            dotOpenTargets[index] = target;
            tween.retarget(target, target > 0f ? LyricsMotion.DOT_GROUP_EXPANSION_MS
                    : LyricsMotion.DOT_GROUP_COLLAPSE_MS, now);
        }
        // A running tween must report itself before its step, not after: the frame it finishes on
        // lands on its exact end value, and the loop must draw that frame before it stops. The
        // fade beside it only dims the dots' fill and moves no row.
        movedOut[0] |= tween.moving();
        // The glyphs take the reference's own curves: opening on the line transition's, closing
        // on the dip-then-overshoot stops, so the group swells past its size before it snaps
        // shut (LyricsAnimator.kt:704-710). The Apple branch's CSS_EASE both ways went with it.
        if (target > 0f) {
            tween.step(now, LyricsMotion.SCALE_EASING);
        } else {
            tween.stepStops(now, LyricsMotion.DOT_COLLAPSE_STOPS);
        }
        block.open = tween.value();
        // The fade is the singer's, not the scroll's: the break's line lights over
        // DOT_LINE_FADE_MS once the position is inside it and dims the same way after
        // (animateLineOpacity, LyricsAnimator.kt:676), and every dot's fill and halo ride on it.
        float fadeTarget = positionMs >= block.startMs && positionMs < block.endMs ? 1f : 0f;
        if (dotFadeTargets[index] != fadeTarget) {
            dotFadeTargets[index] = fadeTarget;
            dotFadeTweens[index].retarget(fadeTarget, LyricsMotion.DOT_LINE_FADE_MS, now);
        }
        movedOut[0] |= dotFadeTweens[index].moving();
        dotFadeTweens[index].step(now, LyricsMotion.OPACITY_EASING);
        block.drawTop = block.top - collapsed - folded;
        // The room is the SAME value the glyphs ride (walk r10 reunified r5's twin away): the gap
        // between the dots and the next line is this tween's own extent, so a room on a different
        // curve closes while the glyphs are still in the overshoot swell and the rising next line
        // clips through the dots (the r10 sim measured the twin's ink overlap at ~0.4 rows for
        // ~170 ms; one value never overlaps). In lockstep the swell re-expands the room and
        // pushes the rows below out of the way - the pre-r5 timing - and the trail's history
        // replays the snap on the delayed rows below the taking line, gliding, which is the
        // cascade's own look through a transition. Phase 155's dial branches here: mode 1 lets
        // the room leave the glyphs at the release (after the swell, once they shrink for good)
        // and glide shut on its own tail; mode 2 keeps the draw byte-exact and hands the smooth
        // room to the trail alone. Both keep the lockstep through the swell - the r10 clip
        // constraint lives in the swell, where the glyphs still hold ink.
        // The room follows the scroll style (Phase 156): through the swell it mirrors the
        // glyphs byte for byte (the r10 lockstep), and under every style but apple it leaves
        // them at the release and glides shut on its own tail - the draw takes the machine's
        // room, so the rows after the interlude glide into place instead of yanking with the
        // dots' snap. Under apple the machine returns the glyphs' value throughout: byte-today,
        // the reference's yank and the r10 trade stand there.
        float roomOpen = stepRoom(index, target, retarget, now, block.height, movedOut);
        collapsed += block.height * (1f - roomOpen);
        dotCollapse[index + 1] = collapsed;
        return collapsed;
    }

    /**
     * The instrument's room state machine, per break: through the swell the room mirrors the
     * glyphs' tween byte for byte (the r10 lockstep - the swell's push-down is part of the look
     * the reader kept); at the release (INTERLUDE_ROOM_RELEASE_MS, where the stops curve crosses
     * zero upward and the glyphs start shrinking for good) the room leaves their tween and glides
     * shut on its own tail from exactly the value on screen - resetTo first, then retarget, the
     * Phase 153 migration rule (a bare retarget early-returns when its {@code to} already equals
     * the goal and would keep a stale clock). The tail only opens the room slower than the yank
     * it replaces, so the clearance the r10 sim measured only grows: the glyphs finish vanishing
     * ~95 ms into a 300 ms tail. Reports the tail's running state before its step (the dot rule).
     *
     * <p>The tail paces by the scroll style - the reader's "the same stagger as the scroll
     * anim": glide arms the tween on the scroll's own glide formula and easing for the room's
     * distance, smooth falls back to the fixed 300 ms curve (the dial's smooth round rejected
     * the 1 Hz spring outright - "far too slow": the room's move is much bigger than a line
     * move, so the scroll's own ~1 s settle reads glacial there), and apple keeps today's look
     * byte-exact (the room never leaves the glyphs - the reference's yank and the r10 trade
     * stand there). A style flip mid-tail re-mirrors through the machine's own stand-down in
     * {@link #setScrollStyle}.
     */
    private float stepRoom(int index, float target, boolean retarget, long now,
                           float blockHeight, boolean[] movedOut) {
        LyricsMotion.Tween glyphs = dotOpenTweens[index];
        LyricsMotion.Tween room = dotRoomTweens[index];
        boolean glidePaced = scrollStyle == LyricsMotion.SCROLL_STYLE_GLIDE;
        if (target > 0f) {
            // Expanding (or idle): the room rides the glyphs and the tail stands down.
            dotRoomPhase[index] = ROOM_MIRROR;
            return glyphs.value();
        }
        if (retarget) {
            // The collapse starts: hold the glyphs' curve through the swell, judge the release
            // from this flip.
            dotRoomPhase[index] = ROOM_MIRROR;
            dotRoomStartMs[index] = now;
        }
        if (dotRoomPhase[index] == ROOM_MIRROR) {
            // Apple never arms a tail: byte-today, the reference's yank and the r10 trade stand
            // there (the dial's apple verdict). Glide and smooth arm at the release - glide on
            // the scroll's own formula and easing, smooth on the fixed curve the dial picked.
            if (scrollStyle == LyricsMotion.SCROLL_STYLE_APPLE) {
                return glyphs.value();
            }
            if (now - dotRoomStartMs[index] < INTERLUDE_ROOM_RELEASE_MS) {
                return glyphs.value();
            }
            // The release: glide arms on the scroll's own formula for the break's height, the
            // other styles on the fixed curve the dial picked. The arm frame hands back the
            // glyphs' exact value and only reports: the tail steps from the next frame,
            // matching the tween's fraction-0 behavior.
            dotRoomPhase[index] = ROOM_TAIL;
            room.resetTo(glyphs.value());
            room.retarget(0f, glidePaced ? presenceGlideMs(blockHeight)
                    : INTERLUDE_ROOM_TAIL_MS, now);
            movedOut[0] |= room.moving();
            return glyphs.value();
        }
        movedOut[0] |= room.moving();
        room.step(now, glidePaced ? LyricsMotion.GLIDE_EASING : LyricsMotion.SCALE_EASING);
        return room.value();
    }

    /** How open the background vocal at {@code slot} is, 0 to 1. A lead line is always open. */
    private float presence(int slot) {
        if (!foldBackground) {
            // Folding turned off: every vocal behaves as if it were open, so nothing is hidden and
            // no row gives its room back.
            return 1f;
        }
        if (presenceSprings == null || slot < 0 || slot >= presenceSprings.length) {
            return 1f;
        }
        if (scrollStyle == LyricsMotion.SCROLL_STYLE_GLIDE) {
            // The tween's value is inside [0, 1] by construction (GLIDE_EASING never leaves it),
            // so the clamp is free there - kept for the shared shape.
            return LyricsMotion.clamp01(presenceGlideTweens[slot].value());
        }
        return LyricsMotion.clamp01(presenceSprings[slot].value());
    }

    /**
     * Where the vocal at {@code slot} is headed, 0 or 1: the scroll aims at the layout that
     * leaves, so the aim column judges the goal while the drawn rows ride the stepped presence
     * (0580c6a reads presenceGoal for its aim column the same way). The glide reads the tween's
     * target - the aim contract is the goal, never the value it is still animating through.
     */
    private float presenceGoal(int slot) {
        if (!foldBackground) {
            return 1f;
        }
        if (presenceSprings == null || slot < 0 || slot >= presenceSprings.length) {
            return 1f;
        }
        if (scrollStyle == LyricsMotion.SCROLL_STYLE_GLIDE) {
            return LyricsMotion.clamp01(presenceGlideTweens[slot].target());
        }
        return LyricsMotion.clamp01(presenceSprings[slot].goal());
    }

    /**
     * The active animator's raw value, no clamp: the still gate compares it against its
     * snapshot exactly as the springs always ran, whatever the style - under glide the tween's
     * value never leaves [0, 1] (GLIDE_EASING is flat 0 at both ends), so the raw read is
     * byte-equal there too. The direct spring read at the old gate bypassed the accessors,
     * which would have stopped tracking the fold under glide.
     */
    private float presenceRaw(int slot) {
        if (presenceSprings == null || slot < 0 || slot >= presenceSprings.length) {
            return 1f;
        }
        if (scrollStyle == LyricsMotion.SCROLL_STYLE_GLIDE) {
            return presenceGlideTweens[slot].value();
        }
        return presenceSprings[slot].value();
    }

    /** The reader's "Early scroll" choice: 0 turns it off. */
    void setScrollLead(int ms) {
        scrollLeadMs = Math.max(0, Math.min(800, ms));
    }

    /** The reader's scroll style: the app's glide, its smooth spring, or the Apple one. */
    void setScrollStyle(int value) {
        boolean changed = value != scrollStyle;
        int previous = scrollStyle;
        scrollStyle = value;
        if (changed) {
            // The fold follows the style (Phase 153): the animators migrate value and goal
            // before the scroll is re-styled, so a fold mid-flight carries on instead of
            // snapping. The bind path re-applies the stored style on every look pass, so the
            // guard is load-bearing - an unconditional retune would rebuild springs on every
            // bind.
            retunePresence(previous);
            if (dotRoomPhase != null) {
                // The room tail arms per style (glide's formula, the others the fixed curve, and
                // apple never arms), so a flip stands the room machine down to mirroring - the
                // current transition degrades to the glyphs' curve, the next runs paced.
                long nowMs = SystemClock.uptimeMillis();
                for (int i = 0; i < dotRoomPhase.length; i++) {
                    dotRoomPhase[i] = ROOM_MIRROR;
                    dotRoomStartMs[i] = nowMs;
                }
            }
        }
        scroll.setStyle(value);
        stillGen++;
        // The style decides how the follower chases, so a stopped loop must run again to move.
        wake();
    }

    /**
     * Rebuilds the presence animators for the style {@link #setScrollStyle} just stored, from
     * the previous style {@code from}: value and goal cross, so a fold mid-flight carries on
     * from where it is (the scroll's own setStyle swap rule). Before the first measure there
     * is nothing to migrate - the animators are born on the stored style at the next remeasure.
     */
    private void retunePresence(int from) {
        if (presenceSprings == null) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        boolean wasGlide = from == LyricsMotion.SCROLL_STYLE_GLIDE;
        boolean glide = scrollStyle == LyricsMotion.SCROLL_STYLE_GLIDE;
        for (int i = 0; i < presenceSprings.length; i++) {
            float value = wasGlide ? presenceGlideTweens[i].value() : presenceSprings[i].value();
            float goal = wasGlide ? presenceGlideTweens[i].target() : presenceSprings[i].goal();
            if (glide) {
                // Spring into the tween: resetTo FIRST, then retarget - a bare retarget
                // early-returns when its `to` already equals the goal and would keep the
                // tween's own stale clock instead of carrying the spring's value across.
                presenceGlideTweens[i].resetTo(value);
                presenceGlideTweens[i].retarget(goal,
                        presenceGlideMs(Math.abs(goal - value) * layout.lines[i].slot), now);
            } else {
                // Into a spring (Apple/Smooth, whichever the new style is): a fresh spring on
                // the new constants carrying value and goal - the swap pattern the scroll's
                // setStyle runs. The velocity drops, which the scroll already accepts.
                LyricsMotion.SpringSimulation fresh = newPresenceSpring();
                fresh.resetTo(value);
                fresh.setGoal(goal, false);
                presenceSprings[i] = fresh;
            }
        }
    }

    /**
     * The presence spring on the active style's constants, mirroring {@code LyricsScroll
     * .newSpring} one-to-one: Smooth shares the smooth scroll's 1 Hz critically damped spring
     * (fold and scroll one motion, Phase 127's own invariant), every other style keeps
     * 0580c6a's Apple scroll spring - byte-identical there. The glide style never runs springs
     * (stepPresence branches to the tween); the Apple constants stand in so a transient spring
     * built under glide still moves like the fold always has.
     */
    private LyricsMotion.SpringSimulation newPresenceSpring() {
        return scrollStyle == LyricsMotion.SCROLL_STYLE_SMOOTH
                ? new LyricsMotion.SpringSimulation(LyricsMotion.SMOOTH_SCROLL_FREQUENCY,
                        LyricsMotion.SMOOTH_SCROLL_DAMPING)
                : new LyricsMotion.SpringSimulation(LyricsMotion.SCROLL_FREQUENCY_HZ,
                        LyricsMotion.SCROLL_DAMPING);
    }

    /**
     * The presence glide's duration for a move of {@code distancePx} device px, the scroll's
     * own formula one-to-one (LyricsScroll.glide): the square root of the distance in reference
     * pixels, capped at MAX_GLIDE_FRAMES, at 60 frames a second. A lyric slot lands at roughly
     * 130-160 ms - quicker than the scroll's typical move, which is the formula's own
     * distance-scaling, exactly how the scroll's short moves are quick.
     */
    private int presenceGlideMs(float distancePx) {
        float referencePx = Math.abs(distancePx) / Math.max(0.01f, pxPerReferencePx);
        return Math.round(Math.min((float) Math.sqrt(referencePx), LyricsMotion.MAX_GLIDE_FRAMES)
                * 1000f / 60f);
    }

    /**
     * The reader's "Staggered scroll" switch (Phase 128): rows past the sung one follow the
     * scroll a step late, on the reference's trail. Off draws exactly as before this phase -
     * the trail stops recording and never samples - and the cleared ring makes turning it back
     * on start from the current scroll instead of replaying whatever it held.
     */
    void setStaggeredScroll(boolean value) {
        if (staggeredScroll == value) {
            return;
        }
        staggeredScroll = value;
        trailTimeNanos = 0L;
        trail.clear();
        stillGen++;
        wake();
    }

    /** The reader's "Auto-scroll unsynced lyrics" switch. */
    void setStaticAutoScroll(boolean value) {
        if (staticAutoScroll != value) {
            staticAutoScroll = value;
            wake();
        }
    }

    /** How far through the song the player is, 0..1, reported with the playback position. */
    void setStaticProgress(float value) {
        if (document != null && document.isTimed()) {
            // Only followNow's unsynced branch reads this: a timed document ignores the value,
            // so a paused notification's push must not buy the panel a frame (Phase 126C).
            return;
        }
        if (value == staticProgress) {
            // The same fraction again - a paused notification re-reads the player and pushes
            // what it already was; the rest-stop keeps the frame it would have bought.
            return;
        }
        staticProgress = value;
        // Unsynchronized mode draws this itself and tick has nothing to step there, so without a
        // wake a seek while paused would leave the progress frozen until the next push.
        wake();
    }

    /** The reader's "Fold background vocals" switch. */
    void setFoldBackground(boolean value) {
        if (foldBackground == value) {
            return;
        }
        foldBackground = value;
        lastContentHeight = -1f;
        lastAimHeight = -1f;
        stillGen++;
        wake();
    }

    /**
     * Whether a vocal should be open now: its own words are being sung, or the line it belongs to
     * is singing (LyricsAnimator.kt:503-507). A lead line is always open.
     */
    private boolean presenceOpen(LyricsMeasure.Line line) {
        if (!line.background) {
            return true;
        }
        if (windowCoversClock(line)) {
            return true;
        }
        LyricsMeasure.Line lead = leadOf(line);
        return lead != null && windowCoversClock(lead);
    }

    /**
     * Whether the line's own window covers the plain playback clock - the upstream half-open
     * [start, end) a line is Active in (elementState, AnimationStates.kt:63), whose complement
     * at {@code positionMs >= endMs} is exactly upstream's Sung. The whole presence machinery
     * runs on this one clock; {@link #lineCoversClock} is the seek-marked variant the drawn
     * active state uses.
     */
    private boolean windowCoversClock(LyricsMeasure.Line line) {
        return positionMs >= line.startMs && positionMs < line.endMs;
    }

    /** The lead line a background vocal belongs to, or null when the document had no link. */
    private LyricsMeasure.Line leadOf(LyricsMeasure.Line line) {
        if (layout == null || line.leadSlot < 0 || line.leadSlot >= layout.lines.length) {
            return null;
        }
        return layout.lines[line.leadSlot];
    }

    /**
     * Whether this line is being sung right now by its own clock: a lead while its window covers
     * the position, a background vocal while either its own or its lead's does (the same pair of
     * windows {@link #presenceOpen} opens a vocal on). Phase 44: this, not the aim alone, decides
     * the active scale, lift, glow and sweep, so two leads sung at once are both lit - the aim
     * still decides where the list sits and what the distance blur measures from.
     */
    private boolean lineCoversClock(LyricsMeasure.Line line) {
        // While a tap's seek mark is live - from the tap until playback crosses it - the window
        // judges at the mark, wherever the raw clock sits: the mark is where playback is headed,
        // and the raw clock is inside the line above for the whole window. That guard fought
        // this bug once already ("the reader saw the previous line go white on the way back");
        // Phase 135 completed it - the equality frame judges at the mark too (the old strict
        // read handed that frame to the plain clock, whose inclusive test kept the line above
        // active for the whole window: the tap flashed it), and the judged window now cuts the
        // handoff line via {@link #coversWindow}. One rule covers both records: until playback
        // crosses the mark, the tapped line is the only line being sung.
        boolean atMark = markLive();
        long at = atMark ? seekMarkMs : positionMs;
        if (coversWindow(line, at, atMark)) {
            return true;
        }
        if (line.background) {
            LyricsMeasure.Line lead = leadOf(line);
            return lead != null && coversWindow(lead, at, atMark);
        }
        return false;
    }

    /** Whether a tap's seek mark still governs the sung state: live from the tap until playback
     * crosses it, the equality frame included - that frame is exactly where the Phase 135 flash
     * lived (rewindTo parks the clock on the mark, and the plain inclusive test kept the line
     * above active there). */
    private boolean markLive() {
        return seekMarkMs >= 0L && positionMs <= seekMarkMs;
    }

    /**
     * One window cover test for {@link #lineCoversClock}, the inclusive [start, end] span the
     * parsers hand out, with Phase 135's boundary rule: while judging at the mark, a line that
     * ENDS at the mark but started before it is not being sung - the tapped line is. The parsers
     * end every line at the next line's start when the provider gave no end, so without the cut
     * the line above the tapped one stayed in the active set for the whole tap window (the
     * flash: line-synced the whole line, word-synced the last word's wipe replay). The
     * subtraction shape, not a blanket half-open end: a zero-span line at the mark survives
     * (its startMs == at defeats the startMs &lt; at conjunct), and a genuinely overlapping
     * line - its window running PAST the mark - stays active, the app's own active-set
     * semantics ("a second voice starting while the first still sings does not take the view").
     * Judged plain - no mark, or the clock crossed - the test is the inclusive one it always
     * was: normal playback's handoff frame, two lines active at the boundary instant, is
     * untouched byte-for-byte.
     */
    private boolean coversWindow(LyricsMeasure.Line line, long at, boolean atMark) {
        if (at < line.startMs || at > line.endMs) {
            return false;
        }
        return !(atMark && line.endMs == at && line.startMs < at);
    }

    /**
     * The clock every sung-state read judges by: the raw playback position, except while a tap's
     * seek mark is live, when it judges at the mark instead. Phase 135 Part 3: the raw clock
     * cannot be trusted inside the window - rewindTo froze it at the mark and the async seek's
     * flight pushes pre-tap values - and every reader that stayed on it re-lit the line above
     * the tapped one (the word wipes, the spring poses, the letters, the sweep, the glow). The
     * active state's mark guard already stated the principle; this extends it. Reads that do
     * not describe sung state stay on the raw field: the presence fold's timing, the interlude
     * dots and the wordWaits render-path gate (walk-judged; a blip there extends this clock in
     * a follow-up).
     */
    private long sungClockMs() {
        return markLive() ? seekMarkMs : positionMs;
    }

    /**
     * Whether a vocal whose own and lead windows have both ended stays open anyway: upstream
     * keeps a sung vocal's room until a later line starts (LyricsAnimator.kt:598-606), so the
     * last vocal folds as the next opens - one move with the scroll - instead of folding the
     * instant its own window ends and trailing the list that has already moved. Requires it was
     * open (the caller checks the spring's goal), its line and its lead read as sung, and the
     * song has not moved on past its group.
     */
    private boolean presenceHeldOpen(LyricsMeasure.Line line, int slot) {
        // Sung, upstream's ElementState: the half-open Active window has been left behind. A
        // line the song has not reached yet is not sung either, so a vocal that only ever was
        // open because of a seek back folds here like upstream's.
        if (positionMs < line.endMs) {
            return false;
        }
        LyricsMeasure.Line lead = leadOf(line);
        if (lead != null && positionMs < lead.endMs) {
            return false;
        }
        return !presenceMovedOn(line, slot);
    }

    /**
     * Whether a line after this vocal's group is being sung, so the list has scrolled on past it
     * (upstream's movedOn, LyricsAnimator.kt:498-506). Our Line carries {@code leadSlot} where
     * upstream carries a groupId, so the group is the vocal, its lead and any sibling echo
     * sharing that lead: an active sibling does not move the song on, an active line from any
     * other group does. The lead itself sits before its vocals, so the scan after the slot never
     * reaches it.
     */
    private boolean presenceMovedOn(LyricsMeasure.Line line, int slot) {
        LyricsMeasure.Line[] lines = layout.lines;
        for (int j = lines.length - 1; j > slot; j--) {
            LyricsMeasure.Line other = lines[j];
            if (!windowCoversClock(other)) {
                continue;
            }
            if (other.background && line.leadSlot >= 0 && other.leadSlot == line.leadSlot) {
                continue;
            }
            return true;
        }
        return false;
    }

    /**
     * Steps every background vocal's opening animator before the row geometry is worked out, so
     * the room it gives back and the room the animator has actually given up move together. This
     * is the multi-active half of the reference's Apple Music style: a vocal and its lead can be
     * singing at the same moment, and the vocal is open for either of them. Since 0580c6a the
     * spring is the scroll's own (see the retirement note by LyricsMotion.PRESENCE_SETTLE), and
     * a sung vocal holds its room until a later line starts. Phase 153: the goal machinery is
     * style-independent and shared; the motion under it follows the scroll style - the springs
     * (Smooth retuned to 1 Hz/1.0, Apple byte-identical) or, under glide, the scroll's own
     * bezier and duration formula.
     */
    private boolean stepPresence(float dt, long now) {
        if (presenceSprings == null) {
            return false;
        }
        boolean moved = false;
        boolean glide = scrollStyle == LyricsMotion.SCROLL_STYLE_GLIDE;
        LyricsMeasure.Line[] lines = layout.lines;
        for (int i = 0; i < lines.length && i < presenceSprings.length; i++) {
            LyricsMeasure.Line line = lines[i];
            if (!line.background || !foldBackground) {
                // With folding off the animators are held open, so turning it back on folds from
                // a vocal that is fully out rather than one that was left half way. The pin
                // lands on the active animator, so a glide flip mid-off cannot come back to a
                // stale tween value.
                if (glide) {
                    if (presenceGlideTweens[i].value() != 1f) {
                        presenceGlideTweens[i].resetTo(1f);
                        moved = true;
                    }
                } else if (presenceSprings[i].value() != 1f) {
                    presenceSprings[i].resetTo(1f);
                    moved = true;
                }
                continue;
            }
            // A sung vocal stays open until a later line starts: the last one then folds as the
            // next opens, one move with the scroll, instead of folding at its own window's end
            // and trailing the list. The goal reads the active animator's aim - the tween's
            // target under glide, the spring's goal otherwise.
            boolean open = presenceOpen(line);
            boolean kept = !open
                    && presenceGoal(i) == 1f
                    && presenceHeldOpen(line, i);
            float goal = open || kept ? 1f : 0f;
            if (glide) {
                LyricsMotion.Tween tween = presenceGlideTweens[i];
                // The duration mirrors the scroll's glide restart rule one-to-one: the distance
                // is the move itself - the vocal's full slot at a fresh flip from rest, the
                // remaining slot mid-flight - so short moves stay quick. The tween's built-in
                // same-goal guard replaces the dots' target arrays: a steady goal retargets at
                // no cost, and a mid-flight flip re-arms from the value on screen over the
                // remaining distance.
                tween.retarget(goal,
                        presenceGlideMs(Math.abs(goal - tween.value()) * line.slot), now);
                // A running tween must report itself before its step (the dot rule): the frame
                // it finishes on lands on its exact end value, and the loop must draw that
                // frame before it stops.
                moved |= tween.moving();
                tween.step(now, LyricsMotion.GLIDE_EASING);
            } else {
                presenceSprings[i].setGoal(goal, false);
                float before = presenceSprings[i].value();
                presenceSprings[i].step(dt);
                // Done opening or folding once this close and this slow: snap onto the goal, so
                // the drawn row rests exactly where the aim says it will. Distance-based, so it
                // serves both spring tunings unchanged; the glide path needs none of it - the
                // tween completes exactly (step clamps at fraction >= 1).
                float value = presenceSprings[i].value();
                if (Math.abs(value - goal) < LyricsMotion.PRESENCE_SETTLE
                        && Math.abs(value - before) < LyricsMotion.PRESENCE_SETTLE) {
                    presenceSprings[i].setGoal(goal, true);
                }
                moved |= !presenceSprings[i].settled();
            }
        }
        return moved;
    }

    /**
     * The position the list is aimed at. Early scroll looks a little ahead of the singer, so the
     * line about to be sung is already in place when it starts (AppSettings.scrollLeadMs,
     * LyricsView.kt:354).
     */
    private long scrollTimeMs() {
        return positionMs + scrollLeadMs;
    }

    /** The line the list should be looking at, which early scroll moves forward. */
    private int scrolledLineIndex() {
        if (layout == null || document == null || !document.isTimed()) {
            return -1;
        }
        // After a tap, the list keeps aiming at the tapped line until playback reaches it. A
        // player reports its seek a hair before the line's own start often enough that the
        // plain rule picked the line above: the list jumped up on the tap and eased back down
        // when the time finally arrived, which is the second of the two jumps.
        if (seekMarkMs >= 0L && positionMs <= seekMarkMs) {
            int pinned = document.indexAt(seekMarkMs);
            if (pinned >= 0) {
                return pinned;
            }
        }
        return followTargetAt(scrollTimeMs());
    }

    /**
     * The line the styling calls the active one, judged on the real position rather than the
     * early-scroll clock: the distance blur and the dim measure from it, so they follow the aim
     * without running ahead of the singer.
     */
    private int activeLineIndex() {
        if (layout == null || document == null || !document.isTimed()) {
            return -1;
        }
        // Phase 135 Part 2: the same pin the scroll aim already rides ({@link
        // #scrolledLineIndex}) - while a tap's mark is live the sung anchor judges at the mark,
        // so the blur/dim ladder and the aim agree for the whole window and the tapped line
        // arrives sharp and centred instead of at distance 1 until the clock crosses. At the
        // contiguous boundary the plain sweep's first active lead is the line above (its window
        // reaches the tapped start), which leaned the whole anchor backwards.
        if (markLive()) {
            int pinned = document.indexAt(seekMarkMs);
            if (pinned >= 0) {
                return pinned;
            }
        }
        return followTargetAt(positionMs);
    }

    /**
     * The line the view keeps centred at {@code at}: the first of the lines being sung together,
     * handing over per the reference's policy ({@link LyricsDocument#selectTargetIndex}, the port
     * of ScrollPolicyController). While nothing is being sung - the gap between lines - the last
     * line that started keeps the aim, which is also where a seek into a gap lands.
     */
    private int followTargetAt(long at) {
        int selected = document.selectTargetIndex(at);
        return selected >= 0 ? selected : document.indexAt(at);
    }

    /**
     * The look's focus anchor (Phase 97, audit 3's F1): the landscape page centres the sung
     * line the way the app's does - fraction 0.5 minus a lift that rides the lyric face
     * (MainActivity.kt:1233-1240) - and the opening rest's ceiling goes with it, so the song's
     * first lines still rest at 25% of the panel (the app's 25cqh) instead of at the mid
     * anchor. This call also clears the portrait Top scroll (Phase 109): one key, the same
     * look switch both paths share.
     */
    void setLandscapeAnchor(float fraction, float liftPx) {
        anchorFraction = fraction;
        anchorLiftPx = liftPx;
        topAnchored = false;
        updateRestTop();
        stillGen++;
        // The anchor is where a resting list sits, so a change wakes a stopped loop to
        // re-anchor at once instead of on the next clock tick (the reference's own rule,
        // LyricsView.kt:197 - "wakes a resting loop to re-anchor").
        wake();
    }

    /**
     * The portrait look's Top scroll (Phase 109): the active line's top is pinned at the app's
     * compact 85·scale spot below the panel's top instead of its centre on a fraction anchor
     * (CompactHeaderMetrics.kt:70-73, MainActivity.kt:1255). The px is computed here rather than
     * pushed by the caller because it is width-dependent: a size change already re-runs
     * {@link #updateRestTop()}, so a rotate recomputes before anything aims or draws.
     */
    void setTopAnchored(boolean anchored) {
        topAnchored = anchored;
        updateRestTop();
        stillGen++;
        // The anchor is where a resting list sits (the reference's own re-anchor rule,
        // LyricsView.kt:197): a stopped loop comes back at once instead of on the next tick.
        wake();
    }

    /**
     * Recomputes the anchor and the scroll's opening-rest ceiling from this size and the look.
     * Top-anchored (Phase 109), the anchor is the app's compact spot against the face the
     * measure lays out with - {@code timedFontPx} is the same px both use, and the portrait
     * restore runs after the landscape face override is cleared (PlayerSheet's rotate-back), so
     * the override can never feed it - and the opening rest's ceiling is 0, the app's alignTop
     * rest (LyricsView.kt:202): the song's first lines rest with the first line's top at the
     * anchor. The centred look keeps the quarter formula.
     */
    private void updateRestTop() {
        if (topAnchored) {
            float density = getResources().getDisplayMetrics().density;
            topAnchorPx = LyricsMotion.topAnchorPx(
                    LyricsMeasure.timedFontPx(getWidth(), density), getWidth(), density);
            scroll.setRestTopPx(0f);
            return;
        }
        scroll.setRestTopPx(Math.min(0f, getHeight() * LyricsScroll.REST_TOP_FRACTION - anchorPx()));
    }

    /** The focus point: where the line being sung is held, in view pixels. Top-anchored
     *  (Phase 109), that is the cached 85·scale spot below the panel's top; otherwise the
     *  viewport times the look's anchor fraction, less the centred lift. */
    private float anchorPx() {
        return topAnchored ? topAnchorPx
                : getHeight() * anchorFraction - anchorLiftPx;
    }

    /**
     * How much of the aimed row is on screen right now, in pixels - the resume gate's input
     * (LyricsView.kt:435-439): the intersection of the row's box with the viewport, floored at 0.
     */
    private float visiblePxOf(float top, float height) {
        float screenTop = anchorPx() + scroll.offset() + top;
        return Math.max(0f, Math.min(screenTop + height, getHeight()) - Math.max(screenTop, 0f));
    }

    /**
     * Aims the scroll at the line being sung. {@code snap} is for a new document or a seek, where
     * easing would look like the list is catching up with the song.
     */
    private void followNow(boolean snap) {
        if (layout == null) {
            return;
        }
        if (document != null && !document.isTimed()) {
            // Unsynced lyrics have no line to aim at, so the app scrolls the page through at the
            // song's own pace instead, from the top to the bottom (AppSettings.staticAutoScroll).
            float y = 0f;
            if (staticAutoScroll && staticProgress >= 0f) {
                y = -Math.max(0f, layout.contentHeight - getHeight())
                        * LyricsMotion.clamp01(staticProgress);
            }
            // Nothing is being sung, so there is no line to keep in view: the follower may always
            // take the list back once the reader lets go. The page still follows nothing, so a
            // relayout rescales the reader's place instead of snapping it away (Phase 123,
            // upstream's targetY == null); with auto-scroll running, the next aim glides the page
            // back to the song's pace instead of jumping it there.
            scroll.follow(y, snap, -3, Float.POSITIVE_INFINITY, true);
            return;
        }
        int active = scrolledLineIndex();
        // The end-of-song pose: once the last line has been sung the aim is the last line,
        // whatever a seek or a fling parked the view on. The pose feeds the aim but never yanks:
        // the reader scrolls freely during the outro (the walk call - the takeBackControl here
        // made every let-go snap back to the credits); the scroll's own hold machinery yields
        // to a finger, and the pose is where the list rests when the reader is not holding it.
        boolean endPose = document != null && document.isTimed() && layout.footer != null
                && !document.isEmpty() && scrollTimeMs() >= document.endMs();
        if (endPose) {
            active = document.lines.size() - 1;
        }
        float y;
        int block = dotsBlockIndex(scrollTimeMs());
        if (block >= 0) {
            // A break in play is the row being followed while it runs: the reference treats an
            // interlude as the active line and anchors *its* centre (LyricsView.kt:394). The aim
            // is where that centre *settles*, so the row's own opening tween carries the dots
            // into place instead of the list chasing them.
            LyricsMeasure.Dots dots = layout.dots[block];
            LyricsMeasure.Line after = null;
            if (dotsOpenTarget(dots) <= 0f) {
                // The row is closing, so the line that takes its room is the target, exactly as
                // the reference hands over PRE_HIDDEN_DOT_LINE_MS early
                // (ScrollPolicyController.selectTargetIndex). Aiming at the line *above* the
                // break - what the position alone says - pulled the list up with the closing gap
                // and then pushed it back down for the next line: the clunky up-and-down.
                after = lineAfter(dots);
            }
            if (after != null) {
                // Top-anchored (Phase 109), the handover line is a lyric line like any other:
                // its top at the anchor, the app's alignTop half of 0 (LyricsView.kt:462).
                y = topAnchored
                        ? LyricsScroll.restTopForCentre(0f, after.aimTop)
                        : LyricsScroll.restTopY(anchorPx(), reachableBottomPx(), after.aimTop,
                                after.height, layout.lineGapPx);
            } else {
                // Top-anchored, the dots' centre rides centreFromTop below the anchor - the
                // app's -interludeCentre half (LyricsView.kt:462) - instead of sitting on it.
                y = LyricsScroll.restTopForCentre(0f,
                        topAnchored ? dots.aimCentre - dots.centreFromTop : dots.aimCentre);
            }
            // A negative index keeps the hold bookkeeping apart from the lyric lines' own, and one
            // block's index differs from the next so the hold resets at every break. A break's row
            // is a real aim, so the follower owns the view through a relayout (Phase 123).
            scroll.follow(endLift(y), snap, -2 - block, visiblePxOf(dots.drawTop, dots.height), false);
            return;
        }
        LyricsMeasure.Line line = null;
        if (active < 0) {
            y = 0f;
        } else {
            line = lineForIndex(active);
            if (line == null) {
                return;
            }
            // A lead with no words of its own is only background vocals, and they stand in for it,
            // so the list aims at their rows instead of an empty one (LyricsView.kt:417-420).
            if (line.words.length == 0) {
                LyricsMeasure.Line next = nextLine(line);
                if (next != null && next.background && leadOf(next) == line) {
                    line = next;
                }
            }
            // The aim is the line's settled place: the row's own movement carries it there.
            // Top-anchored (Phase 109), the half is 0 - the app's alignTop branch
            // (LyricsView.kt:462): the line's top goes to the anchor and its height never
            // enters, so a wrapped line's first row stays put however many rows it grows -
            // the reader's whole report.
            y = topAnchored
                    ? LyricsScroll.restTopForCentre(0f, line.aimTop)
                    : LyricsScroll.restTopY(anchorPx(), reachableBottomPx(), line.aimTop,
                            line.height, layout.lineGapPx);
        }
        // Before the first line there is no aim to keep - the reference passes a null targetY
        // there too - so a relayout rescales the reader's place instead of snapping it to the top;
        // once a line is being sung the view is the follower's and the snap rule is unchanged
        // (Phase 123). A real aim carries the end-of-song lift; the aimless pass never does.
        scroll.follow(line == null ? y : endLift(y), snap, active,
                line == null ? Float.POSITIVE_INFINITY
                        : visiblePxOf(line.drawTop, line.height), active < 0);
    }

    /**
     * The row the view is scrolled to, for the trail's reference - which through a break is NOT
     * the last sung line: the block itself while it is current, and during its pre-hidden
     * collapse the line that takes its room, exactly the aim {@link #followNow(boolean)} hands
     * the follower. Upstream gets this for free because its interludes are synthesized lines in
     * the scroll policy's domain, so its targetIndex hands over naturally; ours kept the last
     * sung line through the whole break, and that line - delay 0 - slid down into rows the
     * stale reference kept delayed: the clip at every interlude's end, and half of the first
     * landing's "kinda weird" (walk r9).
     */
    private int aimRow() {
        int block = dotsBlockIndex(scrollTimeMs());
        if (block >= 0) {
            LyricsMeasure.Dots dots = layout.dots[block];
            if (dotsOpenTarget(dots) <= 0f) {
                LyricsMeasure.Line after = lineAfter(dots);
                int slot = after == null ? -1 : slotOf(after);
                return slot >= 0 ? lineRow[slot] : dotsRow[block];
            }
            return dotsRow[block];
        }
        int aim = scrolledLineIndex();
        return aim >= 0 && aim < lineRow.length ? lineRow[aim] : -1;
    }

    /** The layout slot of {@code line}, or -1 when it is not in the current layout. */
    private int slotOf(LyricsMeasure.Line line) {
        LyricsMeasure.Line[] lines = layout.lines;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i] == line) {
                return i;
            }
        }
        return -1;
    }

    /** The first lyric line below a break's row, or null when it is the outro. */
    private LyricsMeasure.Line lineAfter(LyricsMeasure.Dots block) {
        LyricsMeasure.Line[] lines = layout.lines;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].top >= block.top + block.height) {
                return lines[i];
            }
        }
        return null;
    }

    /** The layout line after {@code line}, or null at the end of the document. */
    private LyricsMeasure.Line nextLine(LyricsMeasure.Line line) {
        LyricsMeasure.Line[] lines = layout.lines;
        for (int i = 0; i < lines.length - 1; i++) {
            if (lines[i] == line) {
                return lines[i + 1];
            }
        }
        return null;
    }

    private LyricsMeasure.Line lineForIndex(int documentIndex) {
        if (layout == null) {
            return null;
        }
        for (int i = 0; i < layout.lines.length; i++) {
            if (layout.lines[i].index == documentIndex) {
                return layout.lines[i];
            }
        }
        return null;
    }

    // --- Drawing ------------------------------------------------------------------------------

    @Override
    protected void onDraw(Canvas canvas) {
        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0) {
            return;
        }

        if (state != LyricsView.STATE_LYRICS) {
            drawState(canvas, width, height);
            return;
        }
        if (layout == null || layout.lines.length == 0) {
            // A document can land before the panel's first landscape layout: remeasure had
            // nothing to measure and left exactly this state, which used to draw nothing at
            // all — the reader's blank right side (the audit's Q4-C). The skeleton is what
            // the reader should see until the size arrives; a genuinely empty document shows
            // STATE_NOT_FOUND through setLyrics' guard instead.
            drawSkeleton(canvas, width, height);
            return;
        }

        // The list is drawn from the focus anchor, not from the top edge: content 0 is the
        // anchor, and the scroll offset moves it (0 = the first line at the anchor, negative =
        // scrolled down), which is the reference's own model (ScrollManager.animScrollY).
        float shift = anchorPx() + scroll.offset();

        LyricsMeasure.Line[] lines = layout.lines;
        boolean peel = trailTimeNanos != 0L;
        // The still layer (Phase 126B): rows whose drawn inputs repeated from last frame ride a
        // display list recorded once and replayed while they hold (upstream 6d82599's
        // StaticLines). The holder is null below API 29 and the pass needs a hardware canvas,
        // so every other path keeps today's full draw byte for byte.
        boolean holding = scroll.holding();
        int plan = PLAN_DIRECT;
        boolean canStill = stillLayer != null && canvas.isHardwareAccelerated()
                && stillDelta.length >= lines.length;
        if (canStill) {
            boolean heldBust = stillHeldMoved;
            stillHeldMoved = false;
            plan = planStillLayer(lines, shift, holding, peel, height, heldBust);
        }

        // The pass draws into its own layer so the mask below can multiply the glyphs' alpha
        // instead of covering it - the reference's CompositingStrategy.Offscreen (LyricsView.kt:586).
        int layer = canvas.saveLayer(0f, 0f, width, height, null);
        if (plan == PLAN_RECORD) {
            // The record frame draws the still rows once into the node, at screen coordinates
            // under the very shift the replay will show - upstream records inside its own draw
            // pass the same way (LyricsView.kt:752-757). The node's bounds equal the offscreen
            // layer's, so a row clips exactly where it would have anyway; the replay composites
            // the node before the moving rows draw over it.
            Canvas nodeCanvas = stillLayer.begin(width, height);
            nodeCanvas.translate(0f, shift);
            for (int k = 0; k < stillCurCount; k++) {
                int i = stillCurRows[k];
                drawLine(nodeCanvas, lines[i], i, width);
            }
            stillLayer.end();
            System.arraycopy(stillCurRows, 0, stillRecRows, 0, stillCurCount);
            stillRecCount = stillCurCount;
            stillRecGen = stillGen;
            stillRecShift = stillFrameShift;
            stillRecHolding = stillFrameHolding;
        }
        if (plan != PLAN_DIRECT) {
            stillLayer.draw(canvas);
        }
        canvas.save();
        canvas.translate(0f, shift);

        // Only the rows inside the viewport (plus a screen of slack for the blur) are drawn.
        float top = -shift - height;
        float bottom = -shift + height * 2f;

        for (int i = 0; i < lines.length; i++) {
            LyricsMeasure.Line line = lines[i];
            if (plan != PLAN_DIRECT && stillMask[i]) {
                continue;   // riding the node; its replay already drew this row
            }
            float delta = canStill ? stillDelta[i]
                    : rowDelta(lineRow[i], line.top - line.drawTop, peel);
            if (line.drawTop + delta + line.height < top || line.drawTop + delta > bottom) {
                continue;
            }
            if (delta != 0f) {
                canvas.save();
                canvas.translate(0f, delta);
                drawLine(canvas, line, i, width);
                canvas.restore();
            } else {
                drawLine(canvas, line, i, width);
            }
        }

        drawDots(canvas, shift, height, peel);
        // The footer is attached to the column's tail: it rides the LAST row's stagger delta,
        // so a staggered jump brings the credits in with the line above them instead of sliding
        // them at the raw scroll pace. Stagger off, the delta is 0 and nothing changes.
        float footerDelta = 0f;
        if (lines.length > 0) {
            LyricsMeasure.Line lastLine = lines[lines.length - 1];
            int lastIdx = lines.length - 1;
            // stillDelta is indexed by the LINE index like the loop above; rowDelta takes the
            // row-map index, which counts the interlude rows between the lines.
            footerDelta = canStill ? stillDelta[lastIdx]
                    : rowDelta(lineRow[lastIdx], lastLine.top - lastLine.drawTop, peel);
        }
        drawFooter(canvas, footerDelta);

        canvas.restore();
        drawEdgeMask(canvas, width, height);
        canvas.restoreToCount(layer);
        if (canStill) {
            // The frame's snapshot, whatever plan it ran under (upstream's endFrame): the next
            // frame judges every row against what this one drew.
            stillEndFrame();
        }
    }

    /**
     * Judges every in-viewport row still or moving and plans the frame (upstream's StaticLines:
     * {@code isLive} per row, then the three-state plan over the previous and recorded sets). A
     * row is still when nothing it draws has changed since the frame before: the sung window is
     * off it, its word springs have settled, its glow spring rests, and every tween value, its
     * drawn top and its stagger delta match. The sung test is the draw's own
     * {@code !inDotsBlock() && lineCoversClock(line)} - while two leads sing at once both move,
     * the reference's active set. The glow spring is gated on {@code settled()}, never on its
     * value: a rest spring pins a few ULPs short of its goal and the residual walks at denormal
     * scale under varying dt (the p126b harness measured both), so an exact compare would bust
     * the set forever. Also fills {@link #stillDelta} for the draw loop.
     */
    private int planStillLayer(LyricsMeasure.Line[] lines, float shift, boolean holding,
            boolean peel, int height, boolean heldBust) {
        float top = -shift - height;
        float bottom = -shift + height * 2f;
        boolean interlude = inDotsBlock();
        int count = 0;
        for (int i = 0; i < lines.length; i++) {
            LyricsMeasure.Line line = lines[i];
            float delta = rowDelta(lineRow[i], line.top - line.drawTop, peel);
            stillDelta[i] = delta;
            stillMask[i] = false;
            boolean live = heldBust
                    || (!interlude && lineCoversClock(line))
                    || (wordSprings != null && wordSprings[i] != null && wordSpringsLive[i]
                            && !wordSpringsSettled(wordSprings[i], line))
                    || !lineGlowSprings[i].settled()
                    || scaleTweens[i].value() != stillPrevScale[i]
                    || alphaTweens[i].value() != stillPrevAlpha[i]
                    || litTweens[i].value() != stillPrevLit[i]
                    || blurTweens[i].value() != stillPrevBlur[i]
                    || presenceRaw(i) != stillPrevPresence[i]
                    || line.drawTop != stillPrevDrawTop[i]
                    || delta != 0f;
            if (live || line.drawTop + delta + line.height < top
                    || line.drawTop + delta > bottom) {
                continue;   // a mover draws live, a culled row draws in neither pass
            }
            stillMask[i] = true;
            stillCurRows[count++] = i;
        }
        stillCurCount = count;
        stillFrameShift = shift;
        stillFrameHolding = holding;
        // The planner, upstream's own shape: an empty set draws direct, the set the node holds
        // replays, a set that just repeated records, anything else draws direct.
        if (count == 0) {
            return PLAN_DIRECT;
        }
        if (stillSetEquals(stillGen, shift, holding, count, stillCurRows,
                stillRecGen, stillRecShift, stillRecHolding, stillRecCount, stillRecRows)) {
            return PLAN_REPLAY;
        }
        if (stillSetEquals(stillGen, shift, holding, count, stillCurRows,
                stillPrevGen, stillPrevShift, stillPrevHolding, stillPrevCount, stillPrevRows)) {
            return PLAN_RECORD;
        }
        return PLAN_DIRECT;
    }

    /**
     * The still set's equality (upstream StillSet.equals decomposed): the generation stands in
     * for the layout identity and the whole look, the shift for the scroll, the lift flag for
     * the reader's drag (drawLine lifts the read alphas under it with no tween), and the rows
     * for every line's drawn state.
     */
    private static boolean stillSetEquals(int genA, float shiftA, boolean holdingA, int countA,
            int[] rowsA, int genB, float shiftB, boolean holdingB, int countB, int[] rowsB) {
        if (genA != genB || countA != countB || holdingA != holdingB || shiftA != shiftB) {
            return false;
        }
        for (int i = 0; i < countA; i++) {
            if (rowsA[i] != rowsB[i]) {
                return false;
            }
        }
        return true;
    }

    /** The frame's snapshot (upstream {@code endFrame}, LyricsView.kt:764): the previous set
     *  becomes what this frame drew. */
    private void stillEndFrame() {
        System.arraycopy(stillCurRows, 0, stillPrevRows, 0, stillCurCount);
        stillPrevCount = stillCurCount;
        stillPrevGen = stillGen;
        stillPrevShift = stillFrameShift;
        stillPrevHolding = stillFrameHolding;
    }

    /**
     * The extra offset a late row draws at (Phase 128): its scroll and its shift sampled from
     * the same past moment (the reference's b4d37cd), as a delta on top of the global translate
     * the instant rows ride - the row's own draw code keeps reading {@code drawTop}, and the
     * sampled pair lands it where the reference puts it, anchor + past scroll + past shift. The
     * delay is scaled by the peel amount (walk r2), so standing the peel down walks every row's
     * sample time back to the present - a hard cut would jump the row by whatever the lag
     * amounted to. Every fallback - the trail off or not catching up, a row at or above the
     * reference, an empty ring, a row no frame knows - reduces the delta to 0 and the row draws
     * exactly as it would unstaggered.
     *
     * <p>The peel dissolves through an interlude's transition (walk r8): the room's motion and
     * the scroll's compensation are one common-mode motion there - the list stays anchored while
     * the content above the break slides down - so there is no differential motion between lines
     * for a cascade to show, and sampling the transition's raw curves late only wobbled adjacent
     * lines into each other (r6's clip). Upstream runs its trail through interludes too; what
     * its stagger shows there is that same curve-mismatch wobble, which is the "kinda weird"
     * the reader saw at the faithful first landing.
     */
    private float rowDelta(int row, float shiftNow, boolean peel) {
        if (!peel || peelAmount <= 0.01f) {
            return 0f;
        }
        long delay = (long) (trail.delayNanos(row) * peelAmount);
        if (delay <= 0L) {
            return 0f;
        }
        long past = trailTimeNanos - delay;
        return trail.at(past) - scroll.offset() + shiftNow - trail.shiftAt(past, row, shiftNow);
    }

    private void drawLine(Canvas canvas, LyricsMeasure.Line line, int slot, int width) {
        // The sweep follows the line's own window like the active scale does (Phase 44): while two
        // leads sing at once both fill, each at its own progress, instead of only the aimed one.
        boolean isActive = !inDotsBlock() && lineCoversClock(line);

        float lineLit = litTweens[slot].value();
        // How *open* the vocal decides whether it is there at all: a folded one is gone, because
        // it is not part of the song at that moment, and its room has been given back to the lines
        // below (18b). Its colour is not the line's business any more - the reference applies one
        // pair, at the word (drawStandardWord, LyricsRenderer.kt:509-510), which drawWord and
        // drawHeldWord pick since Phase 85; the old line-level 0.4/0.75 under the lead words' pair
        // stacked two Apples on the same glyph.
        float presence = presence(slot);
        float baseAlpha = alphaTweens[slot].value();
        if (scroll.holding() && keepFinishedWhite) {
            // Reading is not the same as listening: dragging the list must not hide or dim what the
            // reader is looking for, but a folded vocal stays folded (its room is still gone).
            // The app mode is exempt: the reference lifts nothing for a drag, and the boost pulled
            // a heard line back up to near white the moment the reader touched the list.
            baseAlpha = Math.max(baseAlpha, 0.86f);
        }
        float alpha = baseAlpha * (line.background
                ? LyricsMotion.backgroundAlpha(presence) : 1f);

        float scale = scaleTweens[slot].value();
        if (line.background) {
            // Folded, it is BACKGROUND_FOLDED_SCALE of its size as well as being tucked up
            // (LyricsAnimator.kt:557-561).
            scale *= LyricsMotion.BACKGROUND_FOLDED_SCALE
                    + (1f - LyricsMotion.BACKGROUND_FOLDED_SCALE) * presence;
        }
        float anchorX = line.rightAligned ? line.contentStartX + line.contentWidth : line.contentStartX;
        float anchorY = line.drawTop + line.height * 0.5f;

        canvas.save();
        if (Math.abs(scale - 1f) > 0.0005f) {
            canvas.scale(scale, scale, anchorX, anchorY);
        }

        // The distance blur is eased in tick(); Drawing reads what that produced, so a line keeps
        // the radius it is on its way to rather than the one its new distance implies.
        float blurPx = blurTweens[slot].value();

        // A line-synced song sweeps whole lines, and those lines are wrapped text rows rather
        // than word boxes, so the sweep decides first and the word path only serves word timing.
        if (isActive && isLineMode() && line.endMs > line.startMs) {
            drawLineSweep(canvas, line, alpha, slot);
        } else if (line.words.length > 0) {
            drawWordLine(canvas, line, slot, alpha, blurPx, lineLit);
        } else {
            drawTextRows(canvas, line, alpha, blurPx, lineLit);
        }
        canvas.restore();
    }

    /**
     * A line's distance from the one being sung, in lead lines: 0 for the active line, negative
     * for lines already passed, positive for lines to come. Background vocals take their parent's
     * distance so they dim and blur together with it.
     *
     * <p>Before anything sings - the song's opening, where the leading dots stand in for a line
     * the document does not have - the ladder anchors one slot before the first lead. That is
     * where the app's own anchor sits: its leading interlude is a synthesized line
     * (LyricsTimelineBuilder.kt:34-37) that activates inside its window and takes applyBlur with
     * it from the first frame, so its first sung line reads at distance 1 - "quite visible",
     * the report's words - instead of the flat far blur the old fallback answered. An untimed
     * document has no ladder at all (the app's static look waits sharp) and answers 0.
     */
    private int distanceOfIndex(int documentIndex) {
        if (document == null
                || documentIndex < 0 || documentIndex >= document.lines.size()) {
            return 4;
        }
        int own = documentIndex;
        int parent = document.lines.get(own).parentIndex();
        if (parent >= 0) {
            own = parent;
        }
        int active = activeIndex;
        if (active < 0) {
            if (!document.isTimed()) {
                return 0;
            }
            int first = document.firstLeadIndex();
            if (first < 0) {
                return 0;
            }
            return Math.max(-5, Math.min(5, own - first + 1));
        }
        int delta = own - active;
        return Math.max(-5, Math.min(5, delta));
    }

    // --- Word rows ----------------------------------------------------------------------------

    private void drawWordLine(Canvas canvas, LyricsMeasure.Line line, int slot, float alpha,
                              float blurPx, float lineLit) {
        float size = line.background
                ? layout.baseFontPx * LyricsMeasure.BACKGROUND_SCALE : layout.baseFontPx;
        // The ladder's numbers are desktop px, tuned on the reference's 56 px font (LyricsMotion
        // .spicyBlurPx); the tween carries them raw, and this is where they become device px.
        blurPx *= LyricsMotion.cssPx(size);

        boldPaint.setTextSize(size);
        textPaint.setTextSize(size);
        boldPaint.setColor(textColor);
        textPaint.setColor(textColor);
        // The shadow, halo and wipe paints are shared with the footer and the state messages, which
        // draw at dp(14..18). Left alone they keep that size, so the distance blur, the wipe and the
        // halo each drew a small copy of the word at the lyric's baseline instead of the word: the
        // "small letters at the bottom left" report, an invisible distance blur, and a word that
        // stayed dim until the lit colour snapped on at its end. Every pass sets the same size and
        // face as the fill it sits under.
        for (int p = 0; p < wordPaints.length; p++) {
            wordPaints[p].setTextSize(size);
            wordPaints[p].setTypeface(boldPaint.getTypeface());
        }

        // The rows under a word line wear the words' own level - the bright drawWord fills with -
        // so at SUPPLEMENT_ALPHA they sit 0.65x the words, not 0.65x the text-row share. The pair
        // is the words' own layer's (Phase 85), so a background line's translation follows its
        // line exactly as a lead line's does. The share's lineLit rises over LINE_TRANSITION_MS
        // (Phase 87) and falls over LINE_SETTLE_MS, so a supplement follows its line's whole lit
        // life, not only its settle.
        float dimStop = line.background
                ? LyricsMotion.WORD_BG_DIM_ALPHA : LyricsMotion.DIM_ALPHA;
        float brightStop = line.background
                ? LyricsMotion.WORD_BG_BRIGHT_ALPHA : LyricsMotion.BRIGHT_ALPHA;
        float wordShare = dimStop
                + (brightStop - dimStop) * LyricsMotion.clamp01(lineLit);

        for (int r = 0; r < line.rows.length; r++) {
            LyricsMeasure.Row row = line.rows[r];
            if (row.kind != LyricsMeasure.KIND_WORDS) {
                drawStaticRow(canvas, row, line, alpha, blurPx, size, wordShare);
                continue;
            }
            // Each row hangs from its own width: an RTL row is right-aligned, and so is a duet
            // row on the right, which used to start where the line's widest row started.
            float baseX = rowStartX(line, row);
            float rowY = line.drawTop + row.y;
            float baseline = rowY + line.baseline;

            // Phase 59: the row's waiting tail - words the clock has not reached - fills at the
            // flat dim stop with identity pose and no halo, whatever the line's lit share is, so
            // it draws opaque into one layer and composites once: a joined script's overlapping
            // outlines replace instead of stack. The run is the row's tail because the clock
            // moves forward; a malformed timing that sings out of order just shortens it, and
            // the words it leaves behind draw the ordinary way.
            int last = row.firstWord + row.wordCount - 1;
            int runStart = last + 1;
            if (row.joined && alpha > 0f) {
                int w = last;
                while (w >= row.firstWord && wordWaits(slot, w, line.words[w])) {
                    w--;
                }
                runStart = w + 1;
                if (runStart <= last) {
                    drawWaitingRunLayered(canvas, line, row, runStart, last, baseX, baseline,
                            alpha, blurPx, size, dimStop);
                }
            }

            for (int w = row.firstWord; w < runStart; w++) {
                LyricsMeasure.Word word = line.words[w];
                float x = baseX + word.x;
                // A split word spreads outward: its first syllable grows from the right edge of
                // its own box, the last from the left edge and the middle ones from their centre
                // (Mixed.css, LyricsRenderer.scaleAnchor:305).
                boolean gluedBefore = w > 0 && word.glue;
                boolean gluedAfter = w + 1 < line.words.length && line.words[w + 1].glue;
                // The anchor is mirrored for the word's own direction, not the line's: a Latin
                // word inside a Persian line grows outward the way it reads.
                drawWord(canvas, line, word, slot, w, x, baseline, alpha, blurPx, size,
                        w == line.words.length - 1, lineLit,
                        LyricsMotion.scaleAnchor(gluedBefore, gluedAfter, word.rtl));
            }
        }
    }

    /**
     * One row's waiting tail, drawn once (Phase 59): the words composite exactly once instead of
     * per glyph, so two joined outlines that share ink cannot stack their dim masks into the
     * one-pixel hairlines the 2026-10-27 column scan measured. The interior draws opaque - the
     * plain fill at full alpha, or a blurred word's silhouette with its own filter, the
     * drawInactiveText model one pass up - and {@code layerPaint} applies the dim stop the
     * words' fills would have carried. {@code wordWaits} guarantees identity pose, so the
     * canvas transforms and the halo the ordinary path would run are simply absent.
     */
    private void drawWaitingRunLayered(Canvas canvas, LyricsMeasure.Line line,
                                       LyricsMeasure.Row row, int runStart, int last, float baseX,
                                       float baseline, float alpha, float blurPx, float size,
                                       float dimStop) {
        boolean blurred = blurPx > 0.2f;
        float filterRadius = blurred ? Math.min(blurPx, size * 0.5f) : 0f;
        // The blur's spill reaches past the word boxes, and a clipped spill would show as a
        // hard edge at the layer's bounds: the pad covers Skia's 3-sigma tail (its sigma is
        // ~0.58 of the radius, so twice the radius bounds the visible spill) with the
        // antialias fringe on top. Crisp rows pad for the fringe alone.
        float pad = blurred ? filterRadius * 3f : dp(2);
        float x0 = Float.MAX_VALUE;
        float x1 = -Float.MAX_VALUE;
        for (int w = runStart; w <= last; w++) {
            LyricsMeasure.Word word = line.words[w];
            float x = baseX + word.x;
            if (x < x0) {
                x0 = x;
            }
            if (x + word.width > x1) {
                x1 = x + word.width;
            }
        }
        layerRect.set(x0 - pad, line.drawTop + row.y - pad,
                x1 + pad, line.drawTop + row.y + row.height + pad);
        layerPaint.setShader(null);
        layerPaint.setAlpha((int) (255f * alpha * dimStop));
        int layer = canvas.saveLayer(layerRect, layerPaint);
        shadowPaint.setColor(textColor);
        shadowPaint.setAlpha(255);
        if (blurred) {
            shadowPaint.setMaskFilter(shadowFilter(filterRadius));
        }
        for (int w = runStart; w <= last; w++) {
            LyricsMeasure.Word word = line.words[w];
            if (word.emphasized && word.letterX != null && !blurred) {
                // A held word's letters lay out left to right (singsLetters rejects RTL
                // scripts), so the slices at their rest positions are the word's own glyphs:
                // the pose is identity and the blob zero, and the plain slices are the whole
                // rendering. A blurred word draws whole - one silhouette, no per-slice spill.
                for (int i = 0; i < word.letterX.length; i++) {
                    int start = word.letterStart[i];
                    int end = word.letterEnd[i];
                    if (end <= start) {
                        continue;
                    }
                    canvas.drawText(word.text, start, end, baseX + word.x + word.letterX[i],
                            baseline, shadowPaint);
                }
            } else {
                canvas.drawText(word.text, baseX + word.x, baseline, shadowPaint);
            }
        }
        shadowPaint.setMaskFilter(null);
        shadowPaint.setAlpha(255);
        canvas.restoreToCount(layer);
    }

    /**
     * One word. Its pose is its springs' value (Phase 80): the tick chases the same three spline
     * regions the clock read used to land on - a word still to come at rest, the word being sung
     * at its progress, a finished word at 1 - and the chase's lag is what the reader was missing
     * next to the app, where the read splines pumped inside each word's own window instead of
     * smearing into one gesture. A held word then has its letters moved apart, swollen and glowed
     * one after another; every other word is the plain fill under the wipe.
     *
     * <p>{@code lineLit} is how lit the line still is: rising over {@code LINE_TRANSITION_MS} as
     * the line is reached (Phase 87), 1 while it is being sung, easing to 0 over
     * {@code LINE_SETTLE_MS} afterwards. It scales a sung word's brightness between the unlit and
     * the lit colour, which is the difference between a finished line settling behind the singer
     * and one that stays as bright as the line being sung.
     */
    private void drawWord(Canvas canvas, LyricsMeasure.Line line, LyricsMeasure.Word word,
                          int slot, int index, float x, float baseline, float alpha, float blurPx,
                          float size, boolean lastWord, float lineLit, float anchor) {
        float progress = LyricsMotion.progress(word.startMs, word.endMs, sungClockMs());
        boolean lit = progress >= 1f;
        // The springs are built with the layout, so the fallback is one paranoid frame at most.
        LyricsMotion.SpringSimulation[] springs = wordSprings == null
                || slot < 0 || slot >= wordSprings.length || wordSprings[slot] == null
                || (index + 1) * 3 > wordSprings[slot].length
                ? null : wordSprings[slot];
        float scale;
        float liftEm;
        float glow;
        if (springs != null) {
            scale = springs[index * 3].value();
            liftEm = springs[index * 3 + 1].value();
            glow = springs[index * 3 + 2].value();
        } else {
            scale = LyricsMotion.wordScale(progress);
            liftEm = LyricsMotion.wordYOffset(progress);
            glow = LyricsMotion.wordGlow(progress);
        }
        // The phone's boost (Phase 80): growth past 1 and the upward lift are multiplied, the
        // resting values through - and never the glow, the wipe or the measure.
        scale = LyricsMotion.boostedScale(scale, wordMotionBoost);
        liftEm = LyricsMotion.boostedLift(liftEm, wordMotionBoost);
        float yShift = liftEm * size;
        boldPaint.getFontMetrics(fontMetrics);
        float pivotX = x + word.width * anchor;
        float pivotY = baseline + (fontMetrics.ascent + fontMetrics.descent) * 0.5f;

        canvas.save();
        if (Math.abs(scale - 1f) > 0.0005f) {
            canvas.scale(scale, scale, pivotX, pivotY);
        }
        if (Math.abs(yShift) > 0.01f) {
            canvas.translate(0f, yShift);
        }

        if (word.emphasized && word.letterX != null) {
            // The word's own swell and lift are already on the canvas; the letters only add the
            // emphasis on top of it. Each letter carries its own halo, its glow spring.
            drawHeldWord(canvas, line, word, slot, index, x, baseline, alpha, blurPx, size,
                    lineLit);
            canvas.restore();
            return;
        }

        // A word carries its own halo while it is being sung - the difference between "the lyrics
        // get big" and "the lyrics light up" (LyricsRenderer.kt:490: blur 4 + 2*glow CSS px at
        // 0.35*glow, times the line's opacity). The halo tracks the spring in every state, so a
        // word's settle tail stays visible after its end instead of being amputated there.
        float halo = alpha <= 0f || !wordGlow ? 0f : glow;
        if (halo > 0.02f) {
            glowPaint.setColor(textColor);
            glowPaint.setAlpha((int) (255 * alpha * LyricsMotion.WORD_GLOW_ALPHA * halo));
            glowPaint.setMaskFilter(glowFilter(LyricsMotion.cssPxToShadow(
                    LyricsMotion.WORD_GLOW_BASE_CSS_PX
                            + LyricsMotion.WORD_GLOW_SPAN_CSS_PX * halo, size)));
            canvas.drawText(word.text, x, baseline, glowPaint);
            glowPaint.setMaskFilter(null);
            glowPaint.setAlpha(255);
        }

        // A word picks its own layer's stops: the lead pair, or a background vocal's 0.3/0.6 - the
        // app's one pair at the word (drawStandardWord, LyricsRenderer.kt:509-510), which replaced
        // the old stack of the art layer's 0.4/0.75 on the line under the lead pair here, a stack
        // that left a sung vocal at half brightness (Phase 85). The line's alpha now carries only
        // its presence. The unsung word sits at the dim stop; a sung one sits at the lit one,
        // which settles back towards the dim as the line does.
        float dimStop = line.background
                ? LyricsMotion.WORD_BG_DIM_ALPHA : LyricsMotion.DIM_ALPHA;
        float brightStop = line.background
                ? LyricsMotion.WORD_BG_BRIGHT_ALPHA : LyricsMotion.BRIGHT_ALPHA;
        float bright = dimStop + (brightStop - dimStop) * lineLit;
        int baseAlpha = (int) (255 * alpha * (lit ? bright : dimStop));

        // Distance blur: the reference paints an inactive line as its own text-shadow - transparent
        // glyphs carrying a white Shadow whose blur radius is the distance blur
        // (LyricsRenderer.drawInactiveText:517). The blurred silhouette is therefore the whole
        // rendering of the word: no crisp fill underneath, and nothing black. The old reading - a
        // blurred *black* copy drawn under the dim body - never showed while the blur tweens sat
        // frozen at 0 (the retarget bug), and once they ran it read as a dark halo around every
        // letter of every inactive line.
        if (blurPx > 0.2f) {
            shadowPaint.setColor(textColor);
            shadowPaint.setAlpha(baseAlpha);
            shadowPaint.setMaskFilter(shadowFilter(Math.min(blurPx, size * 0.5f)));
            canvas.drawText(word.text, x, baseline, shadowPaint);
            shadowPaint.setMaskFilter(null);
            canvas.restore();
            return;
        }

        // One pass per word, wherever it sits in its window: the band's own stops carry the lit
        // and dim colours, so a fully-unsung word is the same shader clamped flat dim and a
        // fully-sung one flat lit. The old stack - a dim base under a clear-sided wipe - laid
        // two translucent copies wherever a script's joined glyph outlines overlap, and an
        // Arabic or Farsi word's joins read brighter than the strokes feeding them. Latin
        // glyphs never overlap, which is why it alone came out clean; the reference hit the
        // same artifact and fixed it the same way (LyricsRenderer.kt:75-110).
        drawWipe(canvas, word, x, baseline, progress, alpha, dimStop, bright);
        canvas.restore();
    }

    /**
     * A word sung letter by letter. Each letter owns an equal slice of the word's window for its
     * fill, and its pose and halo follow its own timing: the scale and lift targets are the
     * letter splines read at the letter's own progress, and the halo's target rises over the
     * first part of the letter and fades over its span to the word's end. Each letter chases
     * them on its own springs from tick(), so the letters around the one being sung no longer
     * rise and fall with it (LyricsAnimator.animateLetters, :1003-1082 at v0.20.1, drawn by
     * LyricsRenderer.drawSyllabicLetterFragment:386).
     *
     * <p>The word's own scale and lift are already on the canvas from {@link #drawWord}; a letter
     * adds its own on top of them. The fill is one band across the whole word, not a gradient
     * through each letter's own glyphs: a letter not yet sung holds the flat dim, a sung one the
     * flat bright, and only the letter being sung sweeps - the band crossing the letter's own
     * box, so its flip is one soft edge taking the letter's own time (drawWipeText,
     * LyricsRenderer.kt:24-109; the fill rule, LyricsAnimator.kt:938-946).
     */
    private void drawHeldWord(Canvas canvas, LyricsMeasure.Line line, LyricsMeasure.Word word,
                              int slot, int index, float x, float baseline, float alpha,
                              float blurPx, float size, float lineLit) {
        // A held word picks its own layer's stops, the same pair drawWord fills with (Phase 85):
        // the lead 0.5/1.0, or a background vocal's 0.3/0.6 - the app's one pair at the word
        // (drawStandardWord, LyricsRenderer.kt:509-510). The line's alpha now carries only its
        // presence, where it used to apply the art layer's 0.4/0.75 under this pair and a sung
        // vocal read half bright.
        float dimStop = line.background
                ? LyricsMotion.WORD_BG_DIM_ALPHA : LyricsMotion.DIM_ALPHA;
        float brightStop = line.background
                ? LyricsMotion.WORD_BG_BRIGHT_ALPHA : LyricsMotion.BRIGHT_ALPHA;
        float bright = dimStop + (brightStop - dimStop) * lineLit;
        // No per-letter layout here, so the font's own box stands in for it: the glyphs hang
        // between its ascent and descent, which is the box a layout would report.
        boldPaint.getFontMetrics(fontMetrics);
        float pivotY = baseline + (fontMetrics.ascent + fontMetrics.descent) * 0.5f;

        // Each letter's halo is its own glow spring's value. It chases a target that comes up
        // over the first part of the letter and fades over the span from the letter's start to
        // the word's end (LyricsMotion.letterGlowTarget), so the light trails behind the singing
        // instead of sitting in one blob on the letter being sung.

        int count = word.letterX.length;
        // Phase 135: the per-letter progress below judges the sung clock, so the drawn pose
        // cannot disagree with the springs the tick stepped.
        final long sung = sungClockMs();
        LyricsMotion.SpringSimulation[] springs = heldWordSprings(word);
        for (int i = 0; i < count; i++) {
            int start = word.letterStart[i];
            int end = word.letterEnd[i];
            if (end <= start) {
                // A slice that covers no characters would draw nothing, or worse, redraw the
                // previous glyph at this letter's offset.
                continue;
            }
            long letterStartMs = word.letterStartMs[i];
            long letterEndMs = word.letterEndMs[i];
            float progress = LyricsMotion.progress(letterStartMs, letterEndMs, sung);
            boolean lit = progress >= 1f;
            // The pose and the halo are the springs' values, not curve reads: each letter's
            // targets follow its own timing (LyricsMotion.letterPoseAt and letterGlowTarget) and
            // it chases them on its own springs from tick(), whose lag is what makes the rise
            // read springy rather than scripted. Without a spring array - before the first build -
            // the targets stand in for the pose and the halo.
            float glowTarget = LyricsMotion.letterGlowTarget(progress,
                    LyricsMotion.progress(letterStartMs, word.endMs, sung));
            float scale;
            float dyEm;
            float glow;
            if (springs != null) {
                scale = springs[3 * i].value();
                dyEm = springs[3 * i + 1].value();
                glow = wordGlow ? springs[3 * i + 2].value() : 0f;
            } else {
                LyricsMotion.letterPoseAt(progress, letterTarget);
                scale = letterTarget[0];
                dyEm = letterTarget[1];
                glow = wordGlow ? glowTarget : 0f;
            }
            // The phone's boost rides the letters as well (LyricsRenderer.kt:413-420): scale and
            // lift, never the halo.
            scale = LyricsMotion.boostedScale(scale, wordMotionBoost);
            dyEm = LyricsMotion.boostedLift(dyEm, wordMotionBoost);
            // Offsets are in lyric font sizes and a letter's is applied twice over
            // (LyricsRenderer.kt:411-414).
            float dy = dyEm * LyricsMotion.LETTER_Y_SCALE * size;

            float letterX = x + word.letterX[i];
            float letterWidth = word.letterWidth[i];
            float pivotX = letterX + letterWidth * 0.5f;

            canvas.save();
            if (Math.abs(scale - 1f) > 0.0005f) {
                canvas.scale(scale, scale, pivotX, pivotY);
            }
            if (Math.abs(dy) > 0.01f) {
                canvas.translate(0f, dy);
            }

            // The letter path shares the word path's blur model: a blurred letter is its own white
            // silhouette (drawInactiveText:517), so the silhouette replaces the halo, the fill and
            // the sweep outright - a blurred word is never being sung, so none of those can be on.
            if (blurPx > 0.2f) {
                shadowPaint.setColor(textColor);
                shadowPaint.setAlpha((int) (255 * alpha * (lit ? bright : dimStop)));
                shadowPaint.setMaskFilter(shadowFilter(Math.min(blurPx, size * 0.5f)));
                canvas.drawText(word.text, start, end, letterX, baseline, shadowPaint);
                shadowPaint.setMaskFilter(null);
                canvas.restore();
                continue;
            }

            // A letter's halo: blur 4 + 8*glow CSS px at up to 80% of the line's opacity
            // (LyricsRenderer.kt:423-426 at v0.20.1). Its level is the letter's own glow spring,
            // whose target is 0 once the word has ended, so nothing glows into the line that
            // follows.
            if (glow > 0.02f) {
                glowPaint.setColor(textColor);
                glowPaint.setAlpha((int) (255 * alpha
                        * Math.min(1f, glow * LyricsMotion.LETTER_GLOW_ALPHA)));
                glowPaint.setMaskFilter(glowFilter(LyricsMotion.cssPxToShadow(
                        LyricsMotion.LETTER_GLOW_BASE_CSS_PX
                                + LyricsMotion.LETTER_GLOW_SPAN_CSS_PX * glow, size)));
                canvas.drawText(word.text, start, end, letterX, baseline, glowPaint);
                glowPaint.setMaskFilter(null);
                glowPaint.setAlpha(255);
            }

            boldPaint.setColor(textColor);
            boldPaint.setAlpha((int) (255 * alpha * (lit ? bright : dimStop)));
            canvas.drawText(word.text, start, end, letterX, baseline, boldPaint);

            if (!lit && progress > 0f) {
                // Only the letter being sung sweeps, and it fills through the reference's
                // easeSinOut (animateLetters, LyricsAnimator.kt:938-946). The band is laid over
                // the letter's own box: against the whole word's width the first letters were lit
                // within the first sixth of their time, with no sweep (the reference's f717368,
                // which hands drawWipeText fullWidth = textWidth and startXOffset = 0). The
                // canvas is already in the letter's moved and scaled frame, and the band's edges
                // ride it the same way the reference's brush does (drawWipeText's mapping,
                // LyricsRenderer.kt:82-83). A held word's letters always lay out left to right -
                // singsLetters rejects RTL scripts - so the band runs LTR whatever the row's runs
                // resolved.
                float pos = LyricsMotion.WIPE_POSITION_START
                        + LyricsMotion.WIPE_POSITION_SPAN * LyricsMotion.easeSinOut(progress);
                ensureWipeGradient();
                setWordWipeBand(letterX, letterWidth, pos, false, wipeGradient);
                wipePaint.setShader(wipeGradient);
                wipePaint.setColor(Color.WHITE);
                wipePaint.setAlpha((int) (255 * alpha * brightStop));
                canvas.drawText(word.text, start, end, letterX, baseline, wipePaint);
                wipePaint.setShader(null);
                wipePaint.setAlpha(255);
            }
            canvas.restore();
        }
    }

    /**
     * Blur radii change with the line's size and distance, not with the frame, so the filter is
     * cached and only rebuilt when the radius moves by more than a third of a pixel.
     */
    private BlurMaskFilter shadowFilter(float radius) {
        Integer key = Math.max(1, Math.round(radius * 2f));
        BlurMaskFilter filter = shadowFilters.get(key);
        if (filter == null) {
            filter = new BlurMaskFilter(key * 0.5f, BlurMaskFilter.Blur.NORMAL);
            shadowFilters.put(key, filter);
        }
        return filter;
    }

    /**
     * The halo's filter: Blur.NORMAL, so the pass lays the whole blurred silhouette of the glyphs
     * under the fill - the reference's Compose {@code Shadow} exactly (drawGlowThenText,
     * LyricsRenderer.kt:150-164: invisible text casting a white glow, then the text on top). The
     * spill sits under the semi-transparent fill, so the wipe's dim side lifts and its lit side
     * saturates, and the band's edge reads as the app's soft wash instead of a crisp white front
     * crawling through the glyph (Phase 89's report). The line sweep's whole-line glow and the
     * interlude dots' halo share the helper and draw before their fills the same way, so they
     * wear the same Shadow.
     *
     * <p>The old Blur.OUTER read the Shadow as an outside ring - "a crisp letter with light
     * leaving it" - and left nothing under the fill, so the band's raw contrast landed on the
     * screen at full strength. The "one glowing mass" that chose OUTER came from the
     * pre-Phase-80 letter glow, where every letter glowed at its own level before the blob and
     * the wave falloff existed; the app itself carries the under-spill by design, and the spill
     * is the wash.
     */
    private BlurMaskFilter glowFilter(float radius) {
        Integer key = Math.max(1, Math.round(radius * 2f));
        BlurMaskFilter filter = glowFilters.get(key);
        if (filter == null) {
            filter = new BlurMaskFilter(key * 0.5f, BlurMaskFilter.Blur.NORMAL);
            glowFilters.put(key, filter);
        }
        return filter;
    }

    /**
     * The wipe: a word's whole fill, wherever it sits in its window, through one gradient pass.
     *
     * <p>Every word fills through the CSS gradient model (drawWipeText, LyricsRenderer.kt:24-109):
     * a band {@code WORD_SWEEP_BAND} wide whose position runs linearly from a band-width before
     * the word's first glyph to its last (animateWord, LyricsAnimator.kt:782), flat-clamped dim
     * before and bright after - so the word sits at a flat colour while the band is off its text
     * and fills as one quick flip under the band once it crosses. The CLAMP tiles do that
     * clamping on their own, and the band's stops carry the lit and dim colours with their
     * alphas, so the word's every pixel - unsung, mid-flip, sung - composites exactly once
     * through the same brush.
     */
    private void drawWipe(Canvas canvas, LyricsMeasure.Word word,
                          float x, float baseline, float progress, float alpha, float dimStop,
                          float bright) {
        float pos = LyricsMotion.WIPE_POSITION_START + LyricsMotion.WIPE_POSITION_SPAN * progress;
        // The word's own direction, so a Latin word quoted inside an RTL line still fills from its
        // left edge. The reference hands every word of the line the line's direction
        // (LyricsRenderer.kt:354). The gradient must exist before the band is placed: placing the
        // band is what moves the gradient.
        ensureWordWipeGradient(dimStop, bright);
        setWordWipeBand(x, word.width, pos, word.rtl, wordWipeGradient);

        // The line's fade rides the paint and the state alphas live in the stops - the split the
        // line-mode sweep already uses (ensureSweepGradient).
        wipePaint.setShader(wordWipeGradient);
        wipePaint.setColor(Color.WHITE);
        wipePaint.setAlpha((int) (255 * alpha));
        canvas.drawText(word.text, x, baseline, wipePaint);
        wipePaint.setShader(null);
        wipePaint.setAlpha(255);
    }

    /**
     * The held-word letter path's clear-to-solid shader, rebuilt only when the text colour
     * changes. A letter's dim base is still a solid draw beneath this wipe, so its unsung side
     * must stay clear - the word path's own gradient ({@link #ensureWordWipeGradient}) carries
     * the dim colour instead and needs no base under it.
     */
    private void ensureWipeGradient() {
        if (wipeGradient == null || wipeGradientColor != textColor) {
            int solid = textColor | 0xff000000;
            int clear = solid & 0x00ffffff;
            // Solid first, clear second: the band's own left edge is the sung side, so everything
            // behind it must clamp to the lit colour. Written the other way round (clear first) the
            // *unsung* half of the word was the bright one, which is what "the white runs the wrong
            // way" was.
            wipeGradient = new LinearGradient(0f, 0f, 1f, 0f,
                    new int[]{solid, clear}, new float[]{0f, 1f}, Shader.TileMode.CLAMP);
            wipeGradientColor = textColor;
        }
    }

    /**
     * The word path's own wipe, whose stops carry the dim and lit colours with their alphas: one
     * translucent pass per word, so joined glyph outlines never stack a second copy over
     * themselves. Both stops are the word's own layer's (Phase 85) - the lit one the word's
     * brightness, {@code dim + (bright - dim) * lineLit}, which settles continuously with its
     * line, and the dim one the flat unsung level - so the gradient is rebuilt only when either
     * value quantizes to a new 1/255 step, the same rebuild-on-threshold rule the shadow filters
     * follow, and a holding word costs no allocation at all. The key packs the colour, the lit
     * alpha and the dim alpha into a long, since two alphas no longer fit beside 24 colour bits.
     */
    private void ensureWordWipeGradient(float dimStop, float bright) {
        int litAlpha = (int) (255f * bright + 0.5f);
        int dimAlpha = (int) (255f * dimStop + 0.5f);
        long key = (textColor & 0x00ffffffL) | ((long) litAlpha << 24) | ((long) dimAlpha << 32);
        if (wordWipeGradient != null && wordWipeKey == key) {
            return;
        }
        int rgb = textColor & 0x00ffffff;
        int lit = rgb | (litAlpha << 24);
        int dim = rgb | (dimAlpha << 24);
        // Lit first, dim second - the band's left edge is the sung side, so everything before it
        // clamps lit and everything past its right edge clamps dim. That dim clamp is the whole
        // point: the unsung side is a colour this brush lays down itself, not clear over a base
        // another pass drew.
        wordWipeGradient = new LinearGradient(0f, 0f, 1f, 0f,
                new int[]{lit, dim}, new float[]{0f, 1f}, Shader.TileMode.CLAMP);
        wordWipeKey = key;
    }

    /**
     * Places the word's wipe band for the gradient position {@code pos} (0 at the word's first
     * glyph, 1 at its last): the band runs from {@code pos} to {@code pos + WORD_SWEEP_BAND} of
     * the word's own width, which is the reference mapping its two CSS stops from the word into
     * the fragment being drawn (drawWipeText, LyricsRenderer.kt:82-83). RTL mirrors the whole
     * sweep, the bright side growing from the right (:68-73). A held word calls this per letter
     * over that letter's own box (the reference's f717368): each letter sweeps as a letter of
     * its own.
     */
    private void setWordWipeBand(float wordX, float wordWidth, float pos, boolean rtl,
                                 LinearGradient gradient) {
        float w = Math.max(1f, wordWidth);
        if (rtl) {
            setWipeBand(wordX + (1f - pos) * w,
                    wordX + (1f - pos - LyricsMotion.WORD_SWEEP_BAND) * w, gradient);
        } else {
            setWipeBand(wordX + pos * w,
                    wordX + (pos + LyricsMotion.WORD_SWEEP_BAND) * w, gradient);
        }
    }

    /**
     * Places the unit wipe over {@code [from, to]} in whatever space the canvas is currently in.
     * The band is the gradient's transition span, so this is the pair of edges - the lit one and
     * the dim one - rather than a position and a size; the CLAMP tiles flat-lit everything before
     * the lit edge and flat whatever lies past the dim one. Shared by both wipe paths; the caller
     * passes the gradient of its own path, which it must have ensured exists.
     */
    private void setWipeBand(float from, float to, LinearGradient gradient) {
        wipeValues[0] = to - from;
        wipeValues[1] = 0f;
        wipeValues[2] = from;
        wipeValues[3] = 0f;
        wipeValues[4] = 1f;
        wipeValues[5] = 0f;
        wipeValues[6] = 0f;
        wipeValues[7] = 0f;
        wipeValues[8] = 1f;
        wipeMatrix.setValues(wipeValues);
        gradient.setLocalMatrix(wipeMatrix);
    }

    // --- Line mode ----------------------------------------------------------------------------

    /** True when the document times whole lines, so a line fills as one block. */
    private boolean isLineMode() {
        return document != null && LyricsDocument.LINE.equals(document.syncType);
    }

    /** True while the position falls inside one of the layout's instrumental breaks. */
    private boolean inDotsBlock() {
        return dotsBlockIndex(positionMs) >= 0;
    }

    /** The interlude block {@code at} falls inside, or -1 when it falls inside none. */
    private int dotsBlockIndex(long at) {
        if (layout == null || layout.dots == null) {
            return -1;
        }
        for (int i = 0; i < layout.dots.length; i++) {
            LyricsMeasure.Dots block = layout.dots[i];
            if (at > block.startMs && at < block.endMs) {
                return i;
            }
        }
        return -1;
    }

    /**
     * A line-synced line, drawn the way the reference draws a {@code .line} element. An LTR line
     * takes the vertical top-to-bottom sweep: {@code .line} overrides the gradient to 180deg
     * (LyricsRenderer.drawVerticalWipeText, :172), so the band covers {@code [p, p + 20%]} of the
     * full height rather than of each row, and a wrapped line fills as one rectangle. An RTL line
     * keeps the horizontal word-style wipe, mirrored whole - drawLineModeLine branches on
     * {@code layout.isRtl} and hands RTL lines the mirrored word wipe over maxRowWidth
     * (LyricsRenderer.kt:691-704), because the {@code .line.rtl} rule's -90deg cascade lands on
     * the words and the renderer resolves it as the line's own sweep.
     *
     * <p>The colours carry the reference's fixed alphas and the line's opacity multiplies them
     * through the paint, which is how the word wipe already works; the shader object is therefore
     * built once per text colour and only its matrix moves, so onDraw stays allocation free.
     */
    private void drawLineSweep(Canvas canvas, LyricsMeasure.Line line, float alpha, int slot) {
        float size = line.background
                ? layout.baseFontPx * LyricsMeasure.BACKGROUND_SCALE : layout.baseFontPx;
        // Phase 135: the sweep judges the sung clock - the tapped line's sweep starts from p = 0
        // at the mark, the previous line's stays finished (its raw-clock front used to re-open
        // inside its last stretch on the epsilon landing).
        float p = LyricsMotion.progress(line.startMs, line.endMs, sungClockMs());
        // The RTL band runs over the widest lyric row's own width - the app's layout.maxRowWidth
        // (lineWidth, LyricsRenderer.kt:676). A line with no word rows at all (only the empty
        // fallback) keeps the vertical path, which is unreachable for a real line but keeps the
        // band's divisor honest. The old comment here claimed the .line element keeps its own
        // 180deg sweep under .rtl; that reading grew from a progress bug - sending an RTL line
        // down the word path with no progress left it permanently bright and never filling -
        // which was a bug, not a direction law.
        float maxRowWidth = 0f;
        for (LyricsMeasure.Row row : line.rows) {
            if (row.kind == LyricsMeasure.KIND_TEXT && row.width > maxRowWidth) {
                maxRowWidth = row.width;
            }
        }
        boolean horizontal = line.rtl && maxRowWidth > 0f;
        float bandTop = line.drawTop + p * line.height;
        float bandHeight = Math.max(1f, line.height * LyricsMotion.LINE_SWEEP_BAND);

        // The whole-line glow sits under the glyphs, like the reference's text-shadow pass. It is
        // drawn without the sweep, so the halo is even over the line rather than banded.
        float glow = lineGlowSprings == null ? 0f : lineGlowSprings[slot].value();
        if (glow > 0.02f && wordGlow) {
            float blurPx = (4f + 8f * glow) * LyricsMotion.cssPx(size);
            boldPaint.setShader(null);
            textPaint.setShader(null);
            boldPaint.setMaskFilter(glowFilter(blurPx));
            drawTextRows(canvas, line, alpha * Math.min(1f, glow * 0.5f), 0f, 1f);
            boldPaint.setMaskFilter(null);
        }

        if (horizontal) {
            // The band mirrored whole, the way setWordWipeBand's rtl branch mirrors a word's: to
            // < from, so the matrix's negative x-scale flips stop 0 (bright) onto the from edge
            // and the CLAMP tiles light everything right of it - the sung side grows from the
            // right while the band travels left. A right-aligned line - every RTL line except a
            // duet guest - hangs its rows from the slot's right edge, so the bright edge enters
            // at the shared reading start and the widest row's fill spans the whole window; a
            // duet guest keeps its rows at the content's left and the band crosses each row's own
            // span. rowX answers the content edge for every row the sweep draws (a right-aligned
            // row hangs inside its box - layoutsAligned), so the per-row subtraction is the
            // horizontal twin of the vertical's bandTop - rowTop.
            ensureSweepGradient();
            float bandWidth = Math.max(1f, LyricsMotion.LINE_SWEEP_BAND * maxRowWidth);
            float from = line.rightAligned
                    ? line.contentStartX + line.contentWidth - p * maxRowWidth
                    : line.contentStartX + (1f - p) * maxRowWidth;
            float to = from - bandWidth;
            drawSweepRowsOnce(canvas, line, alpha, size, true, from, to, bandTop, bandHeight);
            return;
        }

        // One vertical gradient for the whole line, the way the reference fills a .line element:
        // bright above the band, dim below it, and a soft ramp across the band itself. The gradient
        // is unit-space and CLAMPed; drawSweepRowsOnce places its matrix in the line's own space,
        // which is the per-row placement below it without the row-origin subtraction.
        ensureSweepGradient();
        drawSweepRowsOnce(canvas, line, alpha, size, false, 0f, 0f, bandTop, bandHeight);
    }

    /**
     * The sweep's rows composite once (Phase 59): the glyphs draw opaque into layers, a DST_IN
     * pass scales their alpha by the sweep's own bright/dim pair inside each layer, and the
     * layer returns at the line's alpha - so a joined script's overlapping outlines replace
     * instead of stack, in the rows the band has not reached and the ones it has filled alike,
     * in both sweep directions. The gradient is read in the line's own coordinates (the per-row
     * translate sits inside the layer), which is the same field the per-row placement evaluates,
     * one placement up: the vertical band covers {@code [bandTop, bandTop + bandHeight]} and the
     * horizontal one runs from {@code from} to {@code to}. A normal row drawn between layers
     * re-plots the gradient per row, so each save re-plots the line-space field before it. The
     * composite's own paint cannot carry this - a layer restore honours alpha and xfermode but
     * not a shader - which is why the fill pass runs inside.
     *
     * <p>The lyric rows and the supplements composite at different alphas (drawStaticRow's share
     * split), so each takes its own layer; rows whose script never joins keep the per-row path
     * unchanged, where they render identically anyway. The whole-line glow has already drawn
     * before this is reached, outside every layer, exactly as it did.
     */
    private void drawSweepRowsOnce(Canvas canvas, LyricsMeasure.Line line, float alpha, float size,
                                   boolean horizontal, float from, float to, float bandTop,
                                   float bandHeight) {
        for (int pass = 0; pass < 2; pass++) {
            boolean supplements = pass == 1;
            if (alpha * (supplements ? LyricsMotion.SUPPLEMENT_ALPHA : 1f) <= 0f) {
                continue;
            }
            float left = Float.MAX_VALUE;
            float top = Float.MAX_VALUE;
            float right = -Float.MAX_VALUE;
            float bottom = -Float.MAX_VALUE;
            boolean any = false;
            for (int r = 0; r < line.rows.length; r++) {
                LyricsMeasure.Row row = line.rows[r];
                // Pass 0 takes the lyric rows, pass 1 the translation and romanization ones.
                if (!row.joined || row.layout == null
                        || (row.kind == LyricsMeasure.KIND_TEXT) == supplements) {
                    continue;
                }
                float rx = rowX(line, row);
                float ry = rowTop(line, row);
                // The union takes the layout's own box: row.width is the drawn glyph extent, and
                // a right-aligned RTL row hangs at the box's right, past it.
                float rw = row.layout.getWidth();
                float rh = Math.max(row.height, row.layout.getHeight());
                if (rx < left) {
                    left = rx;
                }
                if (ry < top) {
                    top = ry;
                }
                if (rx + rw > right) {
                    right = rx + rw;
                }
                if (ry + rh > bottom) {
                    bottom = ry + rh;
                }
                any = true;
            }
            if (!any) {
                continue;
            }
            layerRect.set(left - dp(2), top - dp(2), right + dp(2), bottom + dp(2));
            // The composite carries the line's alpha and nothing else: a layer restore honours
            // the paint's alpha and xfermode but not its shader, so a shader here was silently
            // ignored and the opaque bodies snapped on at full brightness (the 1.12.325 report).
            // The per-pixel fill happens inside the layer instead - the DST_IN pass below.
            layerPaint.setShader(null);
            layerPaint.setAlpha((int) (255f * alpha
                    * (supplements ? LyricsMotion.SUPPLEMENT_ALPHA : 1f)));
            if (horizontal) {
                setWipeBand(from, to, sweepGradientH);
            } else {
                sweepValues[0] = 1f;
                sweepValues[1] = 0f;
                sweepValues[2] = 0f;
                sweepValues[3] = 0f;
                sweepValues[4] = bandHeight;
                sweepValues[5] = bandTop;
                sweepValues[6] = 0f;
                sweepValues[7] = 0f;
                sweepValues[8] = 1f;
                sweepMatrix.setValues(sweepValues);
                sweepGradient.setLocalMatrix(sweepMatrix);
            }
            int layer = canvas.saveLayer(layerRect, layerPaint);
            for (int r = 0; r < line.rows.length; r++) {
                LyricsMeasure.Row row = line.rows[r];
                if (!row.joined || row.layout == null
                        || (row.kind == LyricsMeasure.KIND_TEXT) == supplements) {
                    continue;
                }
                drawStaticRowOpaque(canvas, line, row, size);
            }
            // The sweep's fill, one pass over the whole layer: DST_IN keeps the glyphs' colour
            // and scales their alpha by the band's stops - the fill the per-row shader used to
            // apply, now one multiplication over already-flat bodies, so the joined outlines
            // still cannot stack. The gradient sits in the line's own space (a normal row drawn
            // between layers re-plots it per row, which is why each save re-plots it above).
            // maskPaint carries DST_IN permanently; only its shader moves here.
            maskPaint.setShader(horizontal ? sweepGradientH : sweepGradient);
            canvas.drawRect(layerRect, maskPaint);
            maskPaint.setShader(null);
            canvas.restoreToCount(layer);
        }
        // The rows outside the one-pass rule keep the per-row path exactly as it was: the
        // gradient placed in row-local space each, the fill through drawStaticRow.
        Shader sweep = horizontal ? sweepGradientH : sweepGradient;
        boldPaint.setShader(sweep);
        textPaint.setShader(sweep);
        if (!horizontal) {
            sweepValues[0] = 1f;
            sweepValues[1] = 0f;
            sweepValues[2] = 0f;
            sweepValues[3] = 0f;
            sweepValues[4] = bandHeight;
            sweepValues[6] = 0f;
            sweepValues[7] = 0f;
            sweepValues[8] = 1f;
        }
        for (int r = 0; r < line.rows.length; r++) {
            LyricsMeasure.Row row = line.rows[r];
            if (row.joined && row.layout != null) {
                continue;
            }
            if (horizontal) {
                setWipeBand(from - rowX(line, row), to - rowX(line, row), sweepGradientH);
            } else {
                sweepValues[5] = bandTop - rowTop(line, row);
                sweepMatrix.setValues(sweepValues);
                sweepGradient.setLocalMatrix(sweepMatrix);
            }
            drawStaticRow(canvas, row, line, alpha, 0f, size, 1f);
        }
        boldPaint.setShader(null);
        textPaint.setShader(null);
    }

    /**
     * One row's StaticLayout, opaque: the interior of a one-pass layer (Phase 59). The layer's
     * composite paint carries the alpha - and, under the sweep, the gradient - so the draw
     * itself must be shader-free and full-alpha: the layout renders through the paint it was
     * built with (the shared text paints), so the shader is lifted and put back around it, and
     * the size and colour are set exactly as the ordinary fill sets them.
     */
    private void drawStaticRowOpaque(Canvas canvas, LyricsMeasure.Line line,
                                     LyricsMeasure.Row row, float size) {
        boolean lyricRow = row.kind == LyricsMeasure.KIND_TEXT;
        float drawSize = lyricRow ? size
                : size * (row.kind == LyricsMeasure.KIND_TRANSLATION
                        ? LyricsMeasure.TRANSLATION_SCALE : LyricsMeasure.ROMAN_SCALE);
        TextPaint paint = lyricRow ? boldPaint : textPaint;
        Shader shader = paint.getShader();
        paint.setShader(null);
        paint.setAlpha(255);
        paint.setTextSize(drawSize);
        paint.setColor(textColor);
        canvas.save();
        canvas.translate(rowX(line, row), rowTop(line, row));
        row.layout.draw(canvas);
        canvas.restore();
        paint.setShader(shader);
        paint.setAlpha(255);
    }

    /**
     * The line-mode wipe's two colours, rebuilt only when the text colour changes. One rebuild
     * builds both unit gradients: the vertical one the LTR sweep runs down, and the horizontal
     * one an RTL line's mirrored band rides - same stops, same order (bright first), because the
     * RTL matrix's negative x-scale is what flips stop 0 onto the band's right edge.
     */
    private void ensureSweepGradient() {
        if (sweepGradient != null && sweepGradientColor == textColor) {
            return;
        }
        int rgb = textColor & 0x00ffffff;
        int bright = rgb | ((int) (255f * LyricsMotion.GRADIENT_ALPHA_BRIGHT) << 24);
        int dim = rgb | ((int) (255f * LyricsMotion.LINE_GRADIENT_ALPHA_DIM) << 24);
        sweepGradient = new LinearGradient(0f, 0f, 0f, 1f, new int[]{bright, dim},
                new float[]{0f, 1f}, Shader.TileMode.CLAMP);
        sweepGradientH = new LinearGradient(0f, 0f, 1f, 0f, new int[]{bright, dim},
                new float[]{0f, 1f}, Shader.TileMode.CLAMP);
        sweepGradientColor = textColor;
    }

    // --- Whole-line and note rows --------------------------------------------------------------

    private void drawTextRows(Canvas canvas, LyricsMeasure.Line line, float alpha, float blurPx,
                              float lit) {
        float size = line.background
                ? layout.baseFontPx * LyricsMeasure.BACKGROUND_SCALE : layout.baseFontPx;
        // Same conversion as drawWordLine: the tween holds desktop px, the draw speaks device px.
        blurPx *= LyricsMotion.cssPx(size);
        // The text rows carry the line's own state, resolved once per line: the flat UNLIT level
        // easing up to full white with the line's lit share (Phase 85's first cut ended at the
        // sweep shader's 0.85 and read dimmer than the app, whose sung rows saturate). The
        // supplements take 0.65 of whatever this lands on, inside drawStaticRow.
        float share = UNLIT_ALPHA / 255f + (1f - UNLIT_ALPHA / 255f) * LyricsMotion.clamp01(lit);
        for (int r = 0; r < line.rows.length; r++) {
            drawStaticRow(canvas, line.rows[r], line, alpha, blurPx, size, share);
        }
    }

    private void drawStaticRow(Canvas canvas, LyricsMeasure.Row row, LyricsMeasure.Line line,
                               float alpha, float blurPx, float size, float stateShare) {
        if (row.layout == null) {
            return;
        }
        boolean lyricRow = row.kind == LyricsMeasure.KIND_TEXT;
        float drawSize = lyricRow ? size
                : size * (row.kind == LyricsMeasure.KIND_TRANSLATION
                        ? LyricsMeasure.TRANSLATION_SCALE : LyricsMeasure.ROMAN_SCALE);
        // The caller hands over the line's own share in this draw path: the text rows' UNLIT
        // formula, the words' DIM/BRIGHT pair, or 1 under the sweep. A supplement - a translation
        // or a romanization, the reference's "supplements" - wears its line's paint: White at the
        // line's share times SUPPLEMENT_ALPHA, the fixed dimmer that keeps it a step below the
        // line it sits under (TranslationRenderer.drawTranslationText:35,57). The old pair, a
        // variant gray at a flat 0.85, outshone its own unread line (Phase 83's report).
        float share = lyricRow ? stateShare
                : stateShare * LyricsMotion.SUPPLEMENT_ALPHA;
        int color = textColor;
        int drawAlpha = (int) (255 * alpha * share);

        // Phase 59's one-pass composite, extended by the 2026-11-14 report to every partial-
        // alpha state: a row whose script joins draws its glyphs opaque into a layer that
        // returns at the alpha the fill carried, so two joined outlines sharing ink replace
        // instead of stack - the seam columns the 2026-10-27 scan measured at +13-23 over
        // their neighbours read flat against them. The old gate covered only the flat-dim
        // state, so the active line's Persian translation seam-read through its whole 200 ms
        // lit rise (the probe caught it at alpha 165 in the ordinary path): Skia composites
        // per glyph even in one drawText, at any partial alpha. A blurred row draws its
        // silhouette opaque with its own filter, the drawInactiveText model one pass up. Rows
        // the gate leaves out - Latin, CJK, fully transparent or already opaque - take the
        // ordinary paths below unchanged.
        if (row.joined && drawAlpha > 0 && drawAlpha < 255) {
            boolean blurred = blurPx > 0.2f && document != null && document.isTimed();
            // The pad covers the blur's 3-sigma spill where there is one, the antialias fringe
            // where there is not; a clipped spill would show as a hard edge at the bounds.
            float pad = blurred ? blurPx * 3f : dp(2);
            // The extent is the layout's own box, never row.width: a right-aligned RTL row hugs
            // the right edge of a full-width layout (alignment() keeps RTL paragraphs at
            // ALIGN_NORMAL), so the glyphs live at the box's right and a text-width rect would
            // razor them off at its own edge - the 1.12.325 report.
            layerRect.set(rowX(line, row) - pad, rowTop(line, row) - pad,
                    rowX(line, row) + row.layout.getWidth() + pad,
                    rowTop(line, row) + Math.max(row.height, row.layout.getHeight()) + pad);
            layerPaint.setShader(null);
            layerPaint.setAlpha(drawAlpha);
            int layer = canvas.saveLayer(layerRect, layerPaint);
            if (blurred) {
                shadowPaint.setTextSize(drawSize);
                shadowPaint.setTypeface(lyricRow ? boldPaint.getTypeface()
                        : textPaint.getTypeface());
                shadowPaint.setColor(color);
                shadowPaint.setAlpha(255);
                shadowPaint.setMaskFilter(shadowFilter(blurPx));
                canvas.save();
                canvas.translate(rowX(line, row), rowTop(line, row));
                // A StaticLayout cannot take a paint at draw time, so the silhouette draws the
                // layout per text line, inside the same translate the fill uses; the x comes
                // from the row's own geometry - the Phase 84 probe caught getLineLeft handing
                // the composite a full-size re-derivation of the line (L-446 in an 892 box),
                // which the layer rect then razored: the far-left clip and the hidden middle.
                StaticLayout textLayout = row.layout;
                for (int l = 0; l < textLayout.getLineCount(); l++) {
                    canvas.drawText(textLayout.getText(), textLayout.getLineStart(l),
                            textLayout.getLineVisibleEnd(l),
                            silhouetteX(row, line, textLayout, l, shadowPaint),
                            textLayout.getLineBaseline(l), shadowPaint);
                }
                canvas.restore();
                shadowPaint.setMaskFilter(null);
                shadowPaint.setAlpha(255);
            } else {
                drawStaticRowOpaque(canvas, line, row, size);
            }
            canvas.restoreToCount(layer);
            return;
        }

        // A blurred row draws as its silhouette only - the word path's own model, ported from
        // TranslationRenderer.drawTranslationText: transparent glyphs carrying a shadow whose
        // radius is the blur, no crisp fill underneath - so a line and its translation sink as one
        // soft unit. Phase 67's ladder reached a line's words but not its supplements; this pass
        // is what hands the row the line's blurTweens value. Gated on a timed document: a PLAIN
        // one never blurs (the app forces blur 0 on Static, LyricsView.kt:691,706), and the sweep
        // path feeds blurPx = 0 anyway.
        if (blurPx > 0.2f && document != null && document.isTimed()) {
            shadowPaint.setTextSize(drawSize);
            shadowPaint.setTypeface(lyricRow ? boldPaint.getTypeface() : textPaint.getTypeface());
            shadowPaint.setColor(color);
            shadowPaint.setAlpha(drawAlpha);
            // The radius is the line's own, with no per-size scaling: a line and its translation
            // read as one unit at the same softness (the reader's call, 2026-10-28).
            shadowPaint.setMaskFilter(shadowFilter(blurPx));
            canvas.save();
            canvas.translate(rowX(line, row), rowTop(line, row));
            // A StaticLayout cannot take a paint at draw time, so the silhouette draws the layout
            // per text line, inside the same translate the fill uses; the x comes from the row's
            // own geometry (silhouetteX - the Phase 84 probe's finding), and the loop only reads
            // the layout - nothing is allocated.
            StaticLayout textLayout = row.layout;
            for (int l = 0; l < textLayout.getLineCount(); l++) {
                canvas.drawText(textLayout.getText(), textLayout.getLineStart(l),
                        textLayout.getLineVisibleEnd(l),
                        silhouetteX(row, line, textLayout, l, shadowPaint),
                        textLayout.getLineBaseline(l), shadowPaint);
            }
            canvas.restore();
            // The paint is wordPaints[0] and shared with the footer and the state messages: left
            // masked it would blur whoever draws next (the "small letters at the bottom left"
            // trap's other half).
            shadowPaint.setMaskFilter(null);
            return;
        }

        TextPaint paint = lyricRow ? boldPaint : textPaint;
        paint.setTextSize(drawSize);
        paint.setColor(color);
        paint.setAlpha(drawAlpha);

        canvas.save();
        canvas.translate(rowX(line, row), rowTop(line, row));
        row.layout.draw(canvas);
        canvas.restore();
    }

    /**
     * The x a per-line silhouette draw hands its slice, from the row's own geometry instead of
     * {@code getLineLeft} (Phase 84 Part B). The device probe caught the layout's left/right
     * readers re-deriving against the shared paint's state at call time: the same row read
     * W791 in the fill's paint state and W1338 - the full-size measure of the same characters,
     * hung 446px past the box's left edge - in a leftover state, and the silhouette branches
     * drew at that garbage left, which was the reader's far-left clip and, inside the
     * composite's layer rect, the hidden middle, both at once. The fill's own draw is correct
     * (its reads match row.width exactly). The main rows keep the line-edge anchor: by the
     * main site's alignment the glyphs sit on the line's edge, so a right-aligned line hangs
     * the slice's right edge at the layout box's right and a left-aligned one its left edge at
     * 0 — the advance measured off the same slice at the same paint state the drawText beside
     * it uses, so the two cannot disagree. The supplements anchor left inside their box since
     * Part C (their placement rides Row.x), so their silhouette x is simply 0.
     */
    private static float silhouetteX(LyricsMeasure.Row row, LyricsMeasure.Line line,
                                     StaticLayout textLayout, int l, Paint paint) {
        if (row.kind != LyricsMeasure.KIND_TEXT || !line.rightAligned) {
            return 0f;
        }
        return textLayout.getWidth()
                - paint.measureText(textLayout.getText(), textLayout.getLineStart(l),
                        textLayout.getLineVisibleEnd(l));
    }

    /**
     * Where a static row's layout is drawn, in content coordinates. The row's own shift seats it
     * on the line's shared strut baseline; re-centring the row's box here instead would let a CJK
     * fallback font's taller box sink the glyphs toward the next line
     * (LyricsLayoutCalculator.kt:380-386).
     */
    private static float rowTop(LyricsMeasure.Line line, LyricsMeasure.Row row) {
        return line.drawTop + row.y + row.shift;
    }

    /**
     * Where a row's box starts, in content coordinates. The word rows take the content edge
     * (their own placement is the word path's business); every laid-out row carries its offset
     * from the content edge in {@code row.x} — zero for the main rows, the Part C block offset
     * for the supplements, whose layouts anchor left internally and are placed here.
     */
    private float rowX(LyricsMeasure.Line line, LyricsMeasure.Row row) {
        if (row.layout == null || row.kind == LyricsMeasure.KIND_WORDS) {
            return line.contentStartX;
        }
        return line.contentStartX + row.x;
    }

    /** Where a words row starts: the content edge, or its own right edge when the line hangs right. */
    private float rowStartX(LyricsMeasure.Line line, LyricsMeasure.Row row) {
        if (line.rightAligned) {
            return line.contentStartX + line.contentWidth - row.width;
        }
        return line.contentStartX;
    }

    // --- Dots ---------------------------------------------------------------------------------

    private void drawDots(Canvas canvas, float shift, int height, boolean peel) {
        LyricsMeasure.Dots[] dots = layout.dots;
        if (dots.length == 0) {
            return;
        }
        for (int i = 0; i < dots.length; i++) {
            LyricsMeasure.Dots block = dots[i];
            // A break is a row of its own in the stagger (Phase 128): it takes its scroll and its
            // shift from the same past moment the lines around it do, or it would pop ahead of
            // them during the peel. Its own opening tween stays on the present clock - the row's
            // open animation only runs while the break is current, at the reference, where the
            // delay is 0 anyway; the one visible gap is under Early Scroll, at most a step late.
            float delta = rowDelta(dotsRow[i], block.top - block.drawTop, peel);
            if (block.drawTop + delta + block.height + shift < -height
                    || block.drawTop + delta + shift > height * 2f) {
                continue;
            }
            if (positionMs <= block.startMs || positionMs >= block.endMs) {
                continue;
            }
            if (delta != 0f) {
                canvas.save();
                canvas.translate(0f, delta);
                drawDotGroup(canvas, block, i);
                canvas.restore();
            } else {
                drawDotGroup(canvas, block, i);
            }
        }
    }

    /**
     * One instrumental break's three dots, on the reference's spring model: each dot pops up,
     * lifts, lights and haloes over its own third of the break (the springs stepped by
     * {@link #stepDotSprings}), while the row's opening tween sizes the whole group about its
     * centre line. The group's shared fade is the break's own line fade; everything else is per
     * dot. They are the reference's own bullet glyphs, at 1.3 em and packed at the measured
     * advance plus the .dotGroup gap (LyricsLayoutCalculator.kt:294-338).
     */
    private void drawDotGroup(Canvas canvas, LyricsMeasure.Dots block, int index) {
        // The row's open value runs past 1 on the collapse curve's overshoot and below 0 on its
        // dip; the draw keeps it in [0, 1.3] - a negative scale would mirror-flip the dots
        // (LyricsRenderer.kt:247-250).
        float fade = LyricsMotion.clamp01(dotFadeTweens[index].value());
        float scale = Math.min(1.3f, Math.max(0f, block.open));
        if (scale < 0.01f || fade < 0.01f) {
            return;
        }

        // The group is centred on the row's open centre line: the reference puts the pivot at
        // dynamicY = yOffset + accumulatedY + interludeCentre * scale (LyricsView.kt:394), which
        // moves up as the row closes, and scales about it, which is why the dots never cross the
        // line below.
        float pivotX = block.startX + block.width * 0.5f;
        float pivotY = block.drawTop + block.centreFromTop * block.open;
        float step = block.glyphWidth + block.gap;
        float baseline = pivotY + block.baseline;
        // Offsets are in lyric font sizes and a dot is 1.3 of that (drawInterludeGroup, :273).
        float lyricSize = block.textSize / 1.3f;
        // The box a dot scales about: its own glyph centre, not the group's (dotPivotY, :271).
        boldPaint.setTextSize(block.textSize);
        boldPaint.setShader(null);
        boldPaint.setMaskFilter(null);
        boldPaint.setColor(textColor);
        boldPaint.getFontMetrics(fontMetrics);
        float dotCentreY = baseline + (fontMetrics.ascent + fontMetrics.descent) * 0.5f;
        glowPaint.setColor(textColor);
        glowPaint.setTypeface(boldPaint.getTypeface());
        glowPaint.setTextSize(block.textSize);

        canvas.save();
        canvas.scale(scale, scale, pivotX, pivotY);
        for (int d = 0; d < 3; d++) {
            LyricsMotion.SpringSimulation[] s = dotSprings[index][d];
            // Kind order, as the field documents it: scale, lift, halo, fill.
            float dotScale = Math.min(1.5f, Math.max(0f, s[0].value()));
            float fill = LyricsMotion.clamp01(s[3].value()) * fade;
            float glow = wordGlow ? LyricsMotion.clamp01(s[2].value()) : 0f;
            if (fill < 0.01f && glow < 0.01f) {
                continue;
            }
            float dotX = block.startX + d * step;
            canvas.save();
            canvas.scale(dotScale, dotScale, dotX + block.glyphWidth * 0.5f, dotCentreY);
            // The lift goes inside both scales, as the reference applies it, so a collapsing
            // group carries its dots down with it (translate after scale, :283-286).
            canvas.translate(0f, s[1].value() * lyricSize);
            // The halo rides its own spring: blur 4 + 6*glow CSS px at 0.9*glow, all times the
            // group's fade (:276-281).
            if (glow > 0.02f) {
                glowPaint.setAlpha((int) (255 * LyricsMotion.clamp01(glow * 0.9f) * fade));
                glowPaint.setMaskFilter(glowFilter(LyricsMotion.cssPxToShadow(
                        4f + 6f * glow, lyricSize)));
                canvas.drawText(LyricsMeasure.DOT_GLYPH, dotX, baseline, glowPaint);
                glowPaint.setMaskFilter(null);
            }
            boldPaint.setAlpha((int) (255 * fill));
            canvas.drawText(LyricsMeasure.DOT_GLYPH, dotX, baseline, boldPaint);
            // The pose is scoped to this dot's own draw, as the reference's per-dot
            // scale/translate lambda is (:283-286): left standing, the next dot would draw
            // composed onto it - at rest the row would sit at 0.75, 0.75^2 and 0.75^3, and
            // every dot's lift would carry the ones drawn after it.
            canvas.restore();
        }
        canvas.restore();
        boldPaint.setAlpha(255);
        glowPaint.setAlpha(255);
        // The size is put back afterwards so the footer and the state messages keep their own.
        boldPaint.setTextSize(layout.baseFontPx);
        glowPaint.setTextSize(layout.baseFontPx);
    }

    // --- Footer -------------------------------------------------------------------------------

    /**
     * The footer's Refined dim: 0.55 while the song is still being sung, 1 once the last line has
     * finished, eased per frame at {@code (dt × 6).coerceAtMost(1)} (LyricsView.kt:394-399). A
     * static page never dims, and the seek/drag dim rides the rows' own paths untouched.
     */
    private boolean stepFooterDim(float dt) {
        if (document == null) {
            return false;
        }
        float target = document.isTimed() && scrollTimeMs() < document.endMs()
                ? LyricsMotion.CREDIT_DIM : 1f;
        if (footerDim == target) {
            return false;
        }
        footerDim += (target - footerDim) * Math.min(1f, dt * LyricsMotion.CREDIT_DIM_EASE);
        if (Math.abs(target - footerDim) < 0.002f) {
            footerDim = target;
        }
        return true;
    }

    /**
     * The bottom of the drawable area: the surface's bottom edge less the depth the bottom fade
     * dissolves into - the reference's {@code canvasHeight - maskBottom - bottomFade}. Nothing is
     * drawn over this surface's bottom, so it has no controls' mask to take off.
     */
    private float reachableBottomPx() {
        return getHeight() - maskBottomFadePx(getHeight());
    }

    /**
     * The end-of-song lift (LyricsView.kt:519-528): once the last line has been sung, an aim that
     * would leave the credits' bottom below the reachable area — above the bottom fade the mask
     * dissolves into — lifts so they sit whole on screen. The reference caps the lift at 0.4 of
     * the canvas so the last line stays in view; that constant assumes its ~46% focus anchor,
     * while our compact Top anchor sits at {@code anchorPx()} — a fraction of that headroom — so
     * the cap here is the headroom itself: the aim line's top never crosses the surface top.
     * With the end-of-song pose aiming the last line this rarely engages at all.
     */
    private float endLift(float y) {
        if (layout == null || layout.footer == null || document == null || !document.isTimed()
                || scrollTimeMs() < document.endMs()) {
            return y;
        }
        float footerBottom = layout.footer.top + layout.footer.height - footerFoldShift();
        float reachable = getHeight() - maskBottomFadePx(getHeight()) - anchorPx() - footerBottom;
        if (y > reachable) {
            float cap = Math.max(0f, anchorPx());
            return Math.max(reachable, y - cap);
        }
        return y;
    }

    /** The bottom fade's depth: the mask's inner stop from the bottom edge (drawEdgeMask's own). */
    private float maskBottomFadePx(int height) {
        return Math.min(dp(LyricsMotion.MASK_FADE_INNER_DP), height / 2f);
    }

    /**
     * The scroll's maximum offset for a content of {@code drawnHeight}: the content's bottom
     * stops just past the bottom fade, with the fade depth as the "a little" over-scroll past
     * the credits the reader asked for, instead of the old whole-viewport of empty space (the
     * old bound was the raw content height, which put the content's bottom at the anchor).
     * {@code setBounds} clamps at 0 for content shorter than the viewport.
     */
    private float scrollBound(float drawnHeight) {
        return drawnHeight + anchorPx() - getHeight() + maskBottomFadePx(getHeight());
    }

    /**
     * The footer's fold shift: the lyric rows draw at {@code drawTop} — pulled up by every
     * interlude above them that is currently collapsed — while the footer's measure positions
     * are raw, so without this shift the block floats one fold-stack below the last lyric (the
     * walk's "always space between the last line and the credits", confirmed by the reader
     * flipping the fold switch). The shift at the column's end is the last row's own.
     */
    private float footerFoldShift() {
        if (layout == null || layout.lines.length == 0) {
            return 0f;
        }
        LyricsMeasure.Line last = layout.lines[layout.lines.length - 1];
        return last.top - last.drawTop;
    }

    private void drawFooter(Canvas canvas, float staggerDelta) {
        LyricsMeasure.Footer footer = layout.footer;
        if (footer == null) {
            return;
        }
        // The reference draws pure White with the tones carried per span (drawFooterRows:394-399);
        // our old onSurfaceVariant ink read grey next to it. The dim rides the paint's alpha —
        // each CreditSpan multiplies its own share into it, so one paint serves every tone.
        int dim = (int) (255f * footerDim + 0.5f);
        canvas.save();
        // The slot's left edge comes from the measure (the plan's slot unification): the rows
        // wrap inside the very rect they draw from. The vertical translate carries the fold
        // shift (the same one the lyric rows already draw with) plus the tail row's stagger
        // delta, so the block is welded to the column's end however it is animating.
        canvas.translate(footer.left, -footerFoldShift() + staggerDelta);
        for (int i = 0; i < footer.rows.length; i++) {
            LyricsMeasure.FootRow row = footer.rows[i];
            canvas.save();
            canvas.translate(0f, row.y);
            // StaticLayout renders with the paint's current state, and these layouts hold the
            // shared paints — restore the row's measured size before it draws (the old footer's
            // giant overlapping rows drew at the lyric passes' leftover size).
            textPaint.setTextSize(row.fontPx);
            boldPaint.setTextSize(row.fontPx);
            textPaint.setColor(0xFFFFFFFF);
            boldPaint.setColor(0xFFFFFFFF);
            textPaint.setAlpha(dim);
            boldPaint.setAlpha(dim);
            if (row.flow != null) {
                for (int p = 0; p < row.flow.pieces.length; p++) {
                    LyricsMeasure.FlowPiece piece = row.flow.pieces[p];
                    if (piece.text != null) {
                        // The piece's placement is its own: draw at (x, y) or every text run
                        // lands on the row's origin and the pieces stack on each other.
                        canvas.save();
                        canvas.translate(piece.x, piece.y);
                        piece.text.draw(canvas);
                        canvas.restore();
                    } else {
                        drawAvatar(canvas, piece);
                    }
                }
            } else {
                row.layout.draw(canvas);
            }
            canvas.restore();
        }
        textPaint.setAlpha(255);
        boldPaint.setAlpha(255);
        textPaint.setTextSize(layout.baseFontPx);
        boldPaint.setTextSize(layout.baseFontPx);
        canvas.restore();
    }

    /** A cached avatar: its decoded bitmap and the shader that draws it circle-scaled. */
    private static final class Avatar {
        final Bitmap bitmap;
        final BitmapShader shader;

        Avatar(Bitmap bitmap) {
            this.bitmap = bitmap;
            this.shader = new BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        }
    }

    /**
     * The landed avatars, keyed by URL — the reference loads through Coil at 128 px and keeps
     * them off the measure pass (rememberFooterAvatars), so a late arrival repaints without
     * re-laying anything: the pieces reserve their slot from the URL alone.
     */
    private static final LruCache<String, Avatar> AVATARS = new LruCache<String, Avatar>(4);
    /** The URLs currently in flight, so a footer's fetch runs once however often it re-measures. */
    private static final Set<String> AVATAR_FETCHING =
            Collections.synchronizedSet(new HashSet<String>());
    /** One worker is plenty: an avatar fetch is one GET per track, off the UI thread. */
    private static final ExecutorService AVATAR_EXECUTOR = Executors.newSingleThreadExecutor();
    /** The reference rides its image loader's budget; ours keeps the lyrics' own 15 s. */
    private static final int AVATAR_TIMEOUT_MS = 15000;

    /** Starts any footer avatar the cache has not got yet; a landing one just repaints. */
    private void ensureAvatars(LyricsMeasure.Footer footer) {
        if (footer == null) {
            return;
        }
        for (int r = 0; r < footer.rows.length; r++) {
            LyricsMeasure.FootRow row = footer.rows[r];
            if (row.flow == null) {
                continue;
            }
            for (int p = 0; p < row.flow.pieces.length; p++) {
                final String url = row.flow.pieces[p].avatarUrl;
                if (url == null || AVATARS.get(url) != null || !AVATAR_FETCHING.add(url)) {
                    continue;
                }
                AVATAR_EXECUTOR.execute(new Runnable() {
                    @Override
                    public void run() {
                        fetchAvatar(url);
                    }
                });
            }
        }
    }

    private void fetchAvatar(String url) {
        try {
            Bitmap bitmap = decodeAvatar(LyricsHttp.download(url, AVATAR_TIMEOUT_MS));
            if (bitmap != null) {
                AVATARS.put(url, new Avatar(bitmap));
            }
        } catch (Exception ignored) {
            // An avatar that will not load leaves its row name-only; the next relayout may try
            // the URL again on a later document.
        } finally {
            AVATAR_FETCHING.remove(url);
            post(new Runnable() {
                @Override
                public void run() {
                    invalidate();
                }
            });
        }
    }

    /** Decodes at the reference's 128 px budget (loadAvatar, LyricsFooterRows.kt:530-537). */
    private static Bitmap decodeAvatar(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return null;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = 1;
        while (bounds.outWidth / (options.inSampleSize * 2) >= 128
                && bounds.outHeight / (options.inSampleSize * 2) >= 128) {
            options.inSampleSize *= 2;
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
    }

    /** The avatar circle: the cached bitmap scaled into its slot (drawFooterRows:400-409). */
    private void drawAvatar(Canvas canvas, LyricsMeasure.FlowPiece piece) {
        Avatar avatar = AVATARS.get(piece.avatarUrl);
        if (avatar == null) {
            return;
        }
        // The shader draws in canvas space, so the translate+scale places the bitmap exactly over
        // the circle's box and the circle clips it round.
        avatarMatrix.setTranslate(piece.x, piece.y);
        avatarMatrix.preScale(piece.avatarSize / avatar.bitmap.getWidth(),
                piece.avatarSize / avatar.bitmap.getHeight());
        avatar.shader.setLocalMatrix(avatarMatrix);
        avatarPaint.setShader(avatar.shader);
        canvas.drawCircle(piece.x + piece.avatarSize / 2f, piece.y + piece.avatarSize / 2f,
                piece.avatarSize / 2f, avatarPaint);
    }

    // --- States -------------------------------------------------------------------------------

    private void drawState(Canvas canvas, int width, int height) {
        // A pill left over from the previous state must not stay tappable: Try again lands on the
        // skeleton, where the same rectangle would fire the lookup a second time.
        statePill.setEmpty();
        if (state == LyricsView.STATE_LOADING) {
            drawSkeleton(canvas, width, height);
            return;
        }
        float centerY = height * 0.42f;
        String title;
        String body;
        switch (state) {
            case LyricsView.STATE_INSTRUMENTAL:
                title = PlayerStrings.get("instrumental");
                body = PlayerStrings.get("instrumental_text");
                break;
            case LyricsView.STATE_NOT_FOUND:
                title = PlayerStrings.get("lyrics_not_found");
                body = PlayerStrings.get("lyrics_not_found_text");
                break;
            case LyricsView.STATE_ERROR:
                title = PlayerStrings.get("lyrics_error");
                body = PlayerStrings.get("lyrics_error_text");
                break;
            case LyricsView.STATE_OFFER:
                title = PlayerStrings.get("no_lyrics_title");
                body = PlayerStrings.get("no_lyrics_text");
                break;
            default:
                return;
        }
        if (emptyTitle != null) {
            title = emptyTitle;
        }
        if (emptyBody != null) {
            body = emptyBody;
        }

        boldPaint.setTextSize(dp(18f));
        boldPaint.setColor(textColor);
        float titleWidth = boldPaint.measureText(title);
        canvas.drawText(title, width * 0.5f - titleWidth * 0.5f, centerY, boldPaint);

        if (body != null) {
            textPaint.setTextSize(dp(14f));
            textPaint.setColor(onSurfaceVariant);
            float bodyWidth = textPaint.measureText(body);
            canvas.drawText(body, width * 0.5f - bodyWidth * 0.5f, centerY + dp(26f), textPaint);
        }

        // "No lyrics" is a result the reader can disagree with, so it carries Try again too: it
        // asks the providers afresh (the lookup ignores the cache when it is retried), which is the
        // only way a song a provider has since synced can start working.
        if (state == LyricsView.STATE_OFFER || state == LyricsView.STATE_ERROR
                || state == LyricsView.STATE_NOT_FOUND) {
            String label = state == LyricsView.STATE_OFFER
                    ? (offerLabel != null ? offerLabel : PlayerStrings.get("find_lyrics"))
                    : (errorLabel != null ? errorLabel : PlayerStrings.get("retry"));
            float pillWidth = dp(148f);
            float pillHeight = dp(44f);
            float left = width * 0.5f - pillWidth * 0.5f;
            float top = centerY + dp(52f);
            rect.set(left, top, left + pillWidth, top + pillHeight);
            pillPaint.setColor(accentColor);
            pillPaint.setAlpha(38);
            // The press morph: the stadium's corners straighten toward the play pill's own
            // pressed radius (ControlsRow's 16 dp) while held — corners only, no width, fill
            // or label change (the reader's pick) — and spring back on release. Rest is the
            // pill's half-height, the stadium; the hit area stays this resting rect.
            float pillRadius = pillHeight * 0.5f - pillShape.value * dp(6f);
            canvas.drawRoundRect(rect, pillRadius, pillRadius, pillPaint);
            boldPaint.setTextSize(dp(14f));
            boldPaint.setColor(accentColor);
            float labelWidth = boldPaint.measureText(label);
            canvas.drawText(label, width * 0.5f - labelWidth * 0.5f,
                    top + pillHeight * 0.5f + dp(5f), boldPaint);
            statePill.set(rect);
        } else {
            statePill.setEmpty();
        }
    }

    private final RectF statePill = new RectF();
    /** True between a press on the state pill and its release. */
    private boolean pillPressed;
    /**
     * The pill's press-shape spring, the ES buttons' own tokens (the app's "press shape
     * (800, 0.6)" — {@code ExpressiveStateDrawable}'s pressShapeSpring): 0 at rest, 1 held
     * pressed, springing back on release. The shape keeps its own pressed flag — a slide off
     * the pill unpresses it and sliding back re-presses, like the transport's buttons — while
     * {@code pillPressed} stays the release-inside fire gate.
     */
    private final Spring pillShape = new Spring(0f, 800f, 0.6f, 0.002f);
    private boolean pillShapePressed;

    /** The shape spring's target plus the wake that carries its frames while it flies. */
    private void pressPillShape(boolean pressed) {
        pillShapePressed = pressed;
        pillShape.target = pressed ? 1f : 0f;
        wake();
    }

    /**
     * The loading skeleton, ported from {@code LyricsSkeleton.kt}: ragged bars where the lines will
     * land, one highlight sweeping across them with a 60 ms stagger per bar so the pass reads as
     * diagonal, and "Loading Lyrics" with three bouncing dots just above the first bar.
     *
     * <p>The bars are sized from the lyric size rather than from fixed dp values, the way the
     * reference does it, so the placeholder is shaped like the lyrics it stands in for whatever size
     * the panel picks for its width.
     */
    private void drawSkeleton(Canvas canvas, int width, int height) {
        ensureSkeletonSweep();
        // The landscape face override rides the skeleton too (Phase 97, decision 5) — it is the
        // timedFontPx read, so one gate covers it.
        float size = LyricsMeasure.timedFontPx(width, getResources().getDisplayMetrics().density);
        float rowHeight = size * LyricsMotion.SKELETON_ROW_EM;
        float gap = size * LyricsMotion.SKELETON_GAP_EM;
        float radius = size * LyricsMotion.SKELETON_RADIUS_EM;
        float left = LyricsMeasure.contentStartX(width);
        float maxWidth = LyricsMeasure.contentWidthPx(width);
        // The skeleton marks the focus point, where a focused line will sit (the status's own
        // comment below); the look's anchor reads here too - portrait's is the Top spot since
        // Phase 109, landscape's the centred pair.
        float firstRow = anchorPx();
        long now = SystemClock.uptimeMillis();

        // The status sits just above the first bar, where the focused lyric line will be; it is
        // dropped rather than clipped when the panel is too short to hold it above the anchor.
        float statusSize = dp(LyricsMotion.SKELETON_STATUS_SP);
        float statusTop = firstRow - dp(LyricsMotion.SKELETON_STATUS_GAP_DP)
                - statusSize * LyricsMotion.SKELETON_STATUS_HEIGHT_EM;
        if (statusTop > 0f) {
            drawSkeletonStatus(canvas, left, statusTop + statusSize, now);
        }

        float y = firstRow;
        for (int i = 0; i < SKELETON_WIDTHS.length; i++) {
            if (y >= height) {
                break;
            }
            float fade = LyricsMotion.skeletonFade(y / height);
            if (fade <= 0.01f) {
                break;
            }
            float barWidth = maxWidth * SKELETON_WIDTHS[i] / 100f;

            skeletonPaint.setShader(null);
            skeletonPaint.setColor(textColor);
            skeletonPaint.setAlpha((int) (255 * LyricsMotion.SKELETON_BAR_ALPHA * fade));
            rect.set(left, y, left + barWidth, y + rowHeight);
            canvas.drawRoundRect(rect, radius, radius, skeletonPaint);

            // ::after — a highlight band one bar wide, moved from -100% to 100% of the bar and
            // clipped to it. The gradient is built once and re-placed with a matrix, so a frame of
            // the sweep allocates nothing.
            float sweep = LyricsMotion.skeletonSweep(now, i * LyricsMotion.SKELETON_STAGGER_MS);
            float bandLeft = left + barWidth * (sweep * 2f - 1f);
            skeletonValues[0] = barWidth;
            skeletonValues[2] = bandLeft;
            skeletonMatrix.setValues(skeletonValues);
            skeletonSweep.setLocalMatrix(skeletonMatrix);
            skeletonPaint.setShader(skeletonSweep);
            skeletonPaint.setAlpha((int) (255 * LyricsMotion.SKELETON_SWEEP_ALPHA * fade));
            canvas.save();
            canvas.clipRect(rect);
            canvas.drawRect(bandLeft, y, bandLeft + barWidth, y + rowHeight, skeletonPaint);
            canvas.restore();

            y += rowHeight + gap;
        }
        skeletonPaint.setShader(null);
        skeletonPaint.setAlpha(255);
    }

    /** Builds the skeleton's sweep once per text colour; only its local matrix changes later. */
    private void ensureSkeletonSweep() {
        int base = textColor & 0x00ffffff;
        if (skeletonSweep != null && skeletonSweepColor == base) {
            return;
        }
        skeletonSweepColor = base;
        skeletonSweepColors[0] = base;
        skeletonSweepColors[1] = base | 0xff000000;
        skeletonSweepColors[2] = base | 0xff000000;
        skeletonSweepColors[3] = base;
        skeletonSweep = new LinearGradient(0f, 0f, 1f, 0f, skeletonSweepColors, SKELETON_STOPS,
                Shader.TileMode.CLAMP);
    }

    /**
     * "Loading Lyrics" and its three bouncing dots. The dots run the reference's 1.2 s cycle with a
     * 160 ms stagger: each fades from 0.25 to full while it lifts 0.18 em and settles back.
     */
    private void drawSkeletonStatus(Canvas canvas, float left, float baseline, long now) {
        float size = dp(LyricsMotion.SKELETON_STATUS_SP);
        String label = PlayerStrings.get("loading_lyrics");
        boldPaint.setTextSize(size);
        boldPaint.setColor(textColor);
        boldPaint.setAlpha((int) (255 * LyricsMotion.SKELETON_STATUS_ALPHA));
        canvas.drawText(label, left, baseline, boldPaint);
        boldPaint.setAlpha(255);

        float diameter = size * LyricsMotion.SKELETON_DOT_EM;
        float step = diameter + size * LyricsMotion.SKELETON_DOT_GAP_EM;
        float x = left + boldPaint.measureText(label) + size * LyricsMotion.SKELETON_DOT_SPACE_EM;
        // The reference hangs the 0.3 em dot box off the text's lower half rather than centring it
        // on the baseline; this is that offset for the same 13 sp label.
        float centerY = baseline - size * 0.42f;
        for (int i = 0; i < 3; i++) {
            LyricsMotion.skeletonDot(now, i * LyricsMotion.SKELETON_DOT_STAGGER_MS, skeletonDotPose);
            dotPaint.setColor(textColor);
            dotPaint.setAlpha((int) (255 * LyricsMotion.SKELETON_STATUS_ALPHA * skeletonDotPose[0]));
            canvas.drawCircle(x + diameter * 0.5f, centerY - skeletonDotPose[1] * size,
                    diameter * 0.5f, dotPaint);
            x += step;
        }
        dotPaint.setAlpha(255);
    }

    // --- The renderer mask ----------------------------------------------------------------------

    /**
     * Dissolves the lyrics at the panel's edges: the layer the pass just drew into is multiplied
     * by one vertical gradient through DST_IN, so a fading line's alpha drops and whatever sits
     * behind it (the cover field, the page) shows through - no colour band anywhere.
     *
     * <p>This deliberately supersedes the 1.12.3 removal that kept the page-wide scopes without
     * any edge treatment: what the reader asked to go was the surface-colour bands, which read as
     * the box's shadow lying on the field. The mask is not a band - it only multiplies the drawn
     * glyphs' alpha and leaves the field behind a fading line untouched - which is the look he is
     * now asking for (Phase 61), so it runs in every background scope, boxed and page-wide alike.
     *
     * <p>The stops are the reference's own ({@code maskBrush}, LyricsView.kt:716-723 over the
     * depths of LyricsMask.kt): transparent through 16 dp, opaque by 64 dp, with a symmetric
     * bottom edge, both depths clamped to half the height. The offscreen layer costs one extra
     * full-panel composite per frame, exactly what the app pays every frame it draws
     * (CompositingStrategy.Offscreen); should the device's checkpoint show a scroll cost, the
     * fallback is to skip the layer when no culled line's draw box intersects either band
     * ({@code line.drawTop}/{@code height} already sit in the culling loop) and draw unmasked.
     */
    private void drawEdgeMask(Canvas canvas, int width, int height) {
        if (maskGradient == null || maskHeight != height) {
            float half = height / 2f;
            float outer = Math.min(dp(LyricsMotion.MASK_FADE_OUTER_DP), half) / height;
            float inner = Math.min(dp(LyricsMotion.MASK_FADE_INNER_DP), half) / height;
            maskGradient = new LinearGradient(0f, 0f, 0f, height, MASK_COLORS,
                    new float[]{0f, outer, inner, 1f - inner, 1f - outer, 1f},
                    Shader.TileMode.CLAMP);
            maskHeight = height;
        }
        maskPaint.setShader(maskGradient);
        canvas.drawRect(0f, 0f, width, height, maskPaint);
        maskPaint.setShader(null);
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }

    // --- Touch --------------------------------------------------------------------------------

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (state != LyricsView.STATE_LYRICS) {
            // The pill claims the gesture on the way down. This used to return false unless the
            // release happened inside the pill, so the sheet's own drag handler took the touch
            // first and the button never saw its release: a press on Try again did nothing.
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (!statePill.contains(event.getX(), event.getY())) {
                        return false;
                    }
                    android.view.ViewParent parent = getParent();
                    if (parent != null) {
                        parent.requestDisallowInterceptTouchEvent(true);
                    }
                    pillPressed = true;
                    pressPillShape(true);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    // The ES buttons' slide rule: leaving the rect unpresses the shape and
                    // sliding back re-presses it; pillPressed stays the fire gate, so the
                    // release-inside tap rule is untouched.
                    boolean inside = statePill.contains(event.getX(), event.getY());
                    if (pillShapePressed != inside) {
                        pressPillShape(inside);
                    }
                    return pillPressed;
                }
                case MotionEvent.ACTION_UP: {
                    boolean fire = pillPressed && statePill.contains(event.getX(), event.getY());
                    pillPressed = false;
                    pressPillShape(false);
                    if (fire && host != null) {
                        host.onAction(state);
                    }
                    return true;
                }
                case MotionEvent.ACTION_CANCEL:
                    pillPressed = false;
                    pressPillShape(false);
                    return true;
                default:
                    return pillPressed;
            }
        }
        if (layout == null) {
            return false;
        }

        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                // The player sheet dismisses on a downward drag, and it would otherwise intercept
                // the gesture before a single MOVE reached the list: that is the "I cannot scroll"
                // report. The finger has landed on the lyrics, so the lyrics own it until it lifts.
                android.view.ViewParent parent = getParent();
                if (parent != null) {
                    parent.requestDisallowInterceptTouchEvent(true);
                }
                downX = event.getX();
                downY = event.getY();
                lastTouchY = downY;
                lastTouchTime = SystemClock.uptimeMillis();
                dragging = false;
                dragConsumed = false;
                flingVelocity = 0f;
                // A finger on a sleeping panel starts its own motion again: the drag and the
                // fling that may follow both step through tick, and fingerDown keeps the frames
                // coming for the whole gesture even before the slop says "drag".
                fingerDown = true;
                wake();
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                float dy = event.getY() - lastTouchY;
                if (!dragging) {
                    float total = event.getY() - downY;
                    if (Math.abs(total) > touchSlop) {
                        dragging = true;
                        scroll.beginDrag(lastTouchY);
                    }
                }
                if (dragging) {
                    long now = SystemClock.uptimeMillis();
                    long elapsed = Math.max(1L, now - lastTouchTime);
                    flingVelocity = (event.getY() - lastTouchY) / (elapsed / 1000f);
                    lastTouchTime = now;
                    scroll.drag(event.getY(), dy);
                    lastTouchY = event.getY();
                    wake();
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                android.view.ViewParent parent = getParent();
                if (parent != null) {
                    parent.requestDisallowInterceptTouchEvent(false);
                }
                float dx = Math.abs(event.getX() - downX);
                float dyAbs = Math.abs(event.getY() - downY);
                if (dragging) {
                    scroll.endDrag(flingVelocity);
                } else if (dyAbs < touchSlop && dx < touchSlop) {
                    handleTap(event.getX(), event.getY());
                }
                dragging = false;
                fingerDown = false;
                lastTouchY = event.getY();
                // The release starts the fling the loop has to carry, or draws the tap's settled
                // list; either way the stopped loop comes back here.
                wake();
                return true;
            }
            default:
                return super.onTouchEvent(event);
        }
    }

    /**
     * Whether a tap does anything: seek to the line under the finger, or cycle the footer chip.
     * The settings preview is the off case - a demo has no player to seek, and a manual seek
     * collides with the fake clock's loop wrap (the reader's broken-tracking report).
     */
    private boolean tapSeekEnabled = true;

    void setTapSeekEnabled(boolean value) {
        tapSeekEnabled = value;
    }

    /** A tap seeks to the line under the finger, or opens a credited person's profile. */
    private void handleTap(float x, float y) {
        if (!tapSeekEnabled) {
            return;
        }
        float contentY = y - anchorPx() - scroll.offset();
        LyricsMeasure.Footer footer = layout.footer;
        if (footer != null && openProfileTap(footer, x, contentY)) {
            return;
        }
        LyricsMeasure.Line[] lines = layout.lines;
        for (int i = 0; i < lines.length; i++) {
            LyricsMeasure.Line line = lines[i];
            if (contentY >= line.drawTop && contentY <= line.drawTop + line.height) {
                if (line.background) {
                    continue;
                }
                if (host != null && line.startMs >= 0) {
                    long seekTo = line.startMs;
                    host.onSeek(seekTo);
                    rewindTo(seekTo);
                    // A tap is a seek, not a jump: the reader has said where they want to be,
                    // so the follower takes the list back and eases to the tapped line by
                    // whatever style is in use. Snapping it there made the tap the one instant
                    // move in the whole list, and it was only the first of two.
                    scroll.takeBackControl();
                    followNow(false);
                }
                return;
            }
        }
    }

    /**
     * Opens the tapped person's profile from a flow row (footerProfileAt, LyricsFooterRows.kt:438-460):
     * the row's y band first, then the person's tap rect with the reference's 8 px slop. Only the
     * measure's trusted URLs carry taps; the seek hit-test below never sees these.
     */
    private boolean openProfileTap(LyricsMeasure.Footer footer, float x, float contentY) {
        // The rows draw fold-shifted (see footerFoldShift); the hit-test rides the same space.
        float shift = footerFoldShift();
        for (int r = 0; r < footer.rows.length; r++) {
            LyricsMeasure.FootRow row = footer.rows[r];
            if (row.flow == null) {
                continue;
            }
            float rowTop = row.y - shift;
            if (contentY < rowTop || contentY > rowTop + row.flow.height) {
                continue;
            }
            for (int t = 0; t < row.flow.taps.length; t++) {
                LyricsMeasure.FlowTap tap = row.flow.taps[t];
                if (x >= footer.left + tap.left - LyricsMeasure.CREDIT_TAP_SLOP_PX
                        && x <= footer.left + tap.right + LyricsMeasure.CREDIT_TAP_SLOP_PX
                        && contentY >= rowTop + tap.top && contentY <= rowTop + tap.bottom) {
                    openProfile(tap.url);
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The profile opens in the browser — the plugin-shaped v1; the app shows its own ProfileModal
     * instead (plans/phase-134 divergences). NEW_TASK because the surface's context is not
     * guaranteed to be an activity, and the failure that can still raise is a missing browser.
     */
    private void openProfile(String url) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(intent);
        } catch (ActivityNotFoundException error) {
            LyricsLog.info("lyrics", "profile open failed, no browser: " + url);
        }
    }

    /**
     * Rewinds the sung state to {@code ms} after the reader taps a line. The song is sent to that
     * line, but a paused player may not report a new position for a while, so the list is put right
     * here: the tapped line and everything below it go back to the unlit colour at once, the lines
     * above it stay white (under "Keep finished lines white"), and {@link #seekMarkMs} holds that
     * until playback runs past the mark and the ordinary rule takes over again. Without it a
     * pause-and-tap left the lines he had just heard white and the line he pointed at already lit,
     * as if it had been sung. The flight deadline arms the guard that keeps an outside seek from
     * clearing the mark while the async seek is still in the air (Phase 135 Part 4).
     */
    private void rewindTo(long ms) {
        seekMarkMs = Math.max(0L, ms);
        tapFlightUntilMs = SystemClock.uptimeMillis() + TAP_FLIGHT_MS;
        positionMs = seekMarkMs;
        // A tap-seek is a jump like any other; the dot springs go back to rest with the lines.
        dotSpringsDirty = true;
        if (layout == null || litTweens == null || litTweens.length < layout.lines.length) {
            return;
        }
        for (int i = 0; i < layout.lines.length; i++) {
            LyricsMeasure.Line line = layout.lines[i];
            // With finished lines unlit nothing is white until playback passes it again, so the
            // lines above the tap are reset to grey as well (Phase 47).
            litTweens[i].resetTo(keepFinishedWhite && line.startMs < seekMarkMs ? 1f : 0f);
        }
        wake();
    }

    /**
     * The still rows' display list (Phase 126B): lines whose drawn inputs hold are recorded once
     * into this node and replayed while they hold, the live rows drawn over them each frame
     * (upstream 6d82599's Compose GraphicsLayer, StaticLines.kt). Every API here is 29+ - the
     * node itself, the recording canvas and {@link Canvas#drawRenderNode(RenderNode)} - so the
     * class is only ever constructed behind the constructor's {@code SDK_INT} gate (the glass
     * engine's rule) and a device below that never loads it, keeping the API surface off the
     * soft fallback's verification. Recording happens only inside the owner's onDraw, the Phase
     * 121 rule; the node never drives invalidations - the tick/wake cycle stays the only clock.
     */
    private static final class StillLayer {
        final RenderNode node = new RenderNode("crescendo-still-lyrics");

        Canvas begin(int width, int height) {
            return node.beginRecording(width, height);
        }

        void end() {
            node.endRecording();
        }

        void draw(Canvas canvas) {
            canvas.drawRenderNode(node);
        }
    }
}
