package crescendo.player;

import android.content.Context;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.util.LruCache;
import android.view.Choreographer;
import android.view.View;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.Theme;

/**
 * The settings launcher's hero header (Phase 152): the plugin icon, "Crescendo" singing the
 * panel's letter-by-letter lift under it, and the running channel's version under that.
 * Everything is drawn in code from the shipped artwork's own geometry — zero payload, zero
 * runtime assets, so there is nothing to wait for and nothing can be missing.
 *
 * <p>One view draws all three layers on one canvas, so every handover in the cycle is a
 * still-to-identical-still (the reader's no-flash rule holds by construction) and one
 * Choreographer clock drives title + icon together. Two sequences (the open's no-flip order,
 * the reader's 1.12.528 call): on OPEN the wave draws itself in on the bare tile while the
 * title's sweep sings - the two run the same 2 s so the wave finishes as "Crescendo" does -
 * then, after a very slight beat, the finishing wash sweeps the mark. Every TAP from rest
 * replays with the flip that turns into the BLANK (the canvas resets), then the title and
 * the wave animate again; taps during a running sequence are ignored. Each run costs its
 * frames and then the view rests at zero - the {@code settled()} discipline, never a value
 * compare.
 *
 * <p>The title drives the held-word letter model the panel had before the reference's v0.20.1
 * ({@link LyricsMotion#letterPose}, the blob halo beside it) on a synthetic staggered clock
 * instead of the song's; the panel's letters moved on (LyricsMotion.letterPoseAt) and the
 * title keeps the model and the halo numbers it was judged with. Colours are the host settings
 * theme's, not the player
 * palette — this page is the host's, day and night both.
 *
 * <p>The numbers below are brand geometry (the SVG, beside the view — they do NOT belong in
 * {@link LyricsMotion}) and the theatrical flip's taste constants, desktop-eyeballed in the
 * Phase 152 harness and judged at CP4. The flip's curves are Telegram's own, ported verbatim:
 * the accelerate-decelerate main sweep is the framework easeInOut its camera-flip AVD
 * ({@code drawable/avd_flip}) runs, the 420 ms main beat is our queue-flip duration
 * ({@code PlayerQueueView}'s EASE_OUT_QUINT port), and the landing's cushion is the
 * {@code OvershootInterpolator(1.5f)} shape the plugins-list {@code PluginCell} settles on.
 */
public class SettingsHeaderView extends View {

    // --- brand geometry: icon-drafts/crescendo-wave-soft.svg, verbatim ------------------------

    /** The artwork's 512 design space; every coordinate below lives in it. */
    private static final float TILE = 512f;
    private static final float TILE_RADIUS = 112f;
    private static final int TILE_TOP = 0xff232330;
    private static final int TILE_BOTTOM = 0xff14141c;
    /**
     * The wave: one 5-segment quadratic chain (M126 256 Q152 228 178 256 Q204 316 230 256
     * Q256 152 282 256 Q308 416 334 256 Q360 32 386 256), quads of {p0x, p0y, cx, cy, p2x, p2y}.
     */
    private static final float[][] WAVE_QUADS = {
            {126, 256, 152, 228, 178, 256},
            {178, 256, 204, 316, 230, 256},
            {230, 256, 256, 152, 282, 256},
            {282, 256, 308, 416, 334, 256},
            {334, 256, 360, 32, 386, 256},
    };
    /**
     * The ramp's five stops: offset along the stroke's 126..386 span, colour, opacity. The SVG
     * names opacities, not positions - the plan's "@40%"/"@75%" are the first two stops'
     * OPACITY (a reading correction carried into the shader); the offsets are these.
     */
    private static final float[] RAMP_STOPS = {0f, 0.40f, 0.65f, 0.88f, 1f};
    private static final int[] RAMP_RGB = {0x60367b, 0x793589, 0x9e2b7d, 0xc26567, 0xdd9c85};
    private static final float[] RAMP_ALPHA = {0.40f, 0.75f, 1f, 1f, 1f};
    private static final float WAVE_X0 = 126f, WAVE_X1 = 386f;
    private static final float WAVE_STROKE = 32f;

    // --- layout --------------------------------------------------------------------------------

    private static final int ICON_DP = 104;
    private static final int TITLE_SIZE_DP = 26;
    private static final int CAPTION_SIZE_DP = 13;
    private static final int PAD_TOP_DP = 24;
    private static final int PAD_BOTTOM_DP = 18;
    private static final int GAP_ICON_TITLE_DP = 14;
    private static final int GAP_TITLE_CAPTION_DP = 6;

    // --- the choreography's clock (the reader's revised order, 2026-11-19) -----------------------
    //
    // OPEN  : [-OPEN_DELAY_MS, 0) the delay - the page's own open transition plays first and
    //         the header holds its rest (the reader's call: "a slight delay on the animations
    //         starting when the settings page is open", the first set only - a tap replay
    //         starts at 0 with no delay); [0, SEQ_ANIM_MS) the wave draws itself in on the
    //         bare tile while the title's sweep sings - the two share ONE duration, so the
    //         wave finishes as "Crescendo" does - no flip on the open (the reader's
    //         1.12.528 call); [.., +WASH_DELAY_MS) a very slight beat on the finished mark;
    //         [.., +SPARKLE_MS) the finishing wash sweeps the mark once. Then rest.
    // CLICK : [0, FLIP_MS) the flip whose arriving face is the BLANK (the canvas resets);
    //         [.., +SEQ_ANIM_MS) the wave rebirth and the title's sweep run again, together,
    //         IMMEDIATELY at the blank landing - the reader: "i dont want the logo getting
    //         animated in to take any delay on manual activation", so the 1.12.489 blank beat
    //         (400 ms of bare tile) died here. The replay never sparkles and keeps its flip.
    //         Taps from rest only - a running sequence ignores them.

    /** The open's lead-in: clears the host fragment's own open transition (~300 ms) plus a
     *  short breath before the wave and title start. The amount is taste, judged at the walk;
     *  the delay rides as the timeline's negative prefix, so the rest state clamps through it
     *  naturally and the frame loop draws nothing during it. */
    private static final long OPEN_DELAY_MS = 500;
    /** The shared length of the wave's draw-in and the title's sweep - the reader's "the wave
     *  animation and the text animation should take the same amount of time". */
    private static final long SEQ_ANIM_MS = 2000;
    /** The flip's four beats: wind-up, main (the queue-flip's 420 ms), landing, settle. */
    private static final long WINDUP_MS = 120;
    private static final long MAIN_MS = 420;
    private static final long LANDING_MS = 150;
    private static final long SETTLE_MS = 180;
    private static final long FLIP_MS = WINDUP_MS + MAIN_MS + LANDING_MS + SETTLE_MS;
    /** The wash's pass (see the sparkle section below): one sweep after the open's wave
     *  settles. 1100 (the reader's drama call, 1.12.527): the cubic travel's slower crawl-in
     *  buys the slow start - the total stays a snappy beat past the old 900. */
    private static final long SPARKLE_MS = 1100;
    /** The open's beat between the wave settling and the wash's first frame - the reader's
     *  "like a very very slight delay" (1.12.528); a taste constant, one-constant moves. */
    private static final long WASH_DELAY_MS = 150;
    private static final long OPEN_CYCLE_MS = SEQ_ANIM_MS + WASH_DELAY_MS + SPARKLE_MS;
    private static final long CLICK_CYCLE_MS = FLIP_MS + SEQ_ANIM_MS;

    private static final int SEQ_OPEN = 0;
    private static final int SEQ_CLICK = 1;

    // --- the finishing wash (the reader's sparkle, 1.12.514; rebuilt 1.12.524) ----------------------
    //
    // One diagonal band of light sweeping the finished mark from the top-left corner to the
    // bottom-right - the reader's "like a wash", "start slow and go fast then slow again".
    // The band is a gradient whose CONSTRUCTION coordinates are its own screen span, rebuilt
    // per frame at the sweep's current position, masked by the tile path itself. Two host
    // facts forced that shape, probe-proven on the phone (1.12.514-523, the phase file holds
    // the arc): the 1.12.514 canvas-rotate recipe rotated an ORIGIN-CENTRED band about the
    // TILE's centre, so the whole sweep ran parallel-offset off the mark and the tile clip
    // hid every frame of it; and this host mishandles a shader's LOCAL MATRIX outright - a
    // rotated matrix paints nothing whatever attach pattern wraps it (1.12.519-523 all
    // dead), while gradients whose construction coords cover their geometry render fine
    // (the tile, the wave, the 520 probes). It plays ONLY after the open's wave settles (+ the
    // very slight beat, 1.12.528): the tap replay never sparkles ("i wont repeat anywhere
    // else"), and nothing else animates it.

    /** The band's width, of the icon edge; and its five-stop profile - transparent, soft,
     *  warm-white core, soft, transparent (the core echoing the wave's peach tip). */
    private static final float SPARKLE_BAND_FRACTION = 0.34f;
    private static final float[] SPARKLE_STOPS = {0f, 0.3f, 0.5f, 0.7f, 1f};
    private static final int[] SPARKLE_COLORS = {
            0x00FFFFFF, 0x26FFFFFF, 0xA6FFF6EA, 0x26FFFFFF, 0x00FFFFFF};

    // --- the flip's taste constants (the Phase 152 harness judged these) -------------------------

    /** The main sweep's angles: the wind-up's counter-tilt hands off at A, the raw rotation
     *  finishes at B on the way to the never-crossed 180 - past it the mirrored front face
     *  would show (the arriving back face is what the landing expands). */
    private static final float FLIP_ANGLE_A = -10f;
    private static final float FLIP_ANGLE_B = 168f;
    /** Wind-up: the card squeezes to 0.94 and counter-tilts, accelerating out of rest. */
    private static final float WINDUP_SQUEEZE = 0.06f;
    private static final float WINDUP_TILT = 10f;
    /** The drift: the 2D read of "counter-clockwise from above" - the front half eases LEFT
     *  squashing, the back half eases RIGHT expanding (one sign constant; the walk settles it). */
    private static final float DRIFT_SIGN = 1f;
    private static final float DRIFT_FRACTION = 0.07f;
    /** The mid-flip pulse: the card swells 1 -> 1.06 -> 1 peaking at the swap, two ~150 ms
     *  accelerate halves - the camera-flip AVD's stroke-pulse recipe translated to the face. */
    private static final float PULSE = 0.06f;
    /** The receding wave's stroke swells 32 -> 36 while it turns (the literal AVD trick - the
     *  glyph thickens catching the light). */
    private static final float STROKE_SWELL = 4f;
    /** The landing's cushion: the arriving face expands ~4% past full and homes - the
     *  OvershootInterpolator(1.5f) shape, driven (a momentum spring cannot produce it: the
     *  decelerate-quint main sweep ends at slope zero, so the flip hands off no velocity). */
    private static final float CUSHION = 0.04f;
    /** The light cue's retirement (1.12.491): the receding face's 1 -> 0.75 dim and the
     *  arriving face's 0.8 -> 1.0 rise were designed against the flat section card, where the
     *  dim read as shading - over the cover field the reader saw it as the card turning
     *  transparent ("it becomes a little transparent when flipping is that normal"), so the
     *  alpha rides 1 through the whole flip now and the squash, drift and pulse carry it. */

    /**
     * The face swap's timeline phase: where the eased sweep crosses the zero width (cos is zero
     * 100/178 of the raw -10..168 sweep, and the framework's accelerate-decelerate ease is
     * symmetric, so the phase is the eased inverse of that fraction - a pure function, computed
     * once, never measured from the drawn width).
     */
    private static final float SWAP_PHASE =
            (float) (Math.acos(1 - 2 * (90 - FLIP_ANGLE_A) / (FLIP_ANGLE_B - FLIP_ANGLE_A))
                    / Math.PI);

    // --- the title's letter machine ---------------------------------------------------------------

    private static final String TITLE = "Crescendo";
    /** The panel's held-word letter spring pairs (LyricsSurface's constants,
     *  LyricsAnimator.kt:178-182) and the word-glow blob's spring (Phase 80). */
    private static final float POSE_SCALE_HZ = 0.88f, POSE_SCALE_Z = 0.64f;
    private static final float POSE_LIFT_HZ = 1.45f, POSE_LIFT_Z = 0.4f;
    private static final float GLOW_HZ = 1.18f, GLOW_Z = 0.56f;

    /**
     * The title's halo, frozen: blur {@code 4 + 12 * glow} CSS px at up to 185% - what the
     * panel's letters had when this title was judged (Phase 152, CP4). The panel's letters since
     * follow the reference's v0.20.1 (80%, {@code 4 + 8 * glow}, {@code LyricsMotion}'s own
     * {@code LETTER_GLOW_*}); a brand animation does not move with the player, so the title
     * carries its own.
     */
    private static final float TITLE_GLOW_BASE_CSS_PX = 4f;
    private static final float TITLE_GLOW_SPAN_CSS_PX = 12f;
    private static final float TITLE_GLOW_ALPHA = 1.85f;

    // --- icon face states ---------------------------------------------------------------------------

    /** FRONT = the finished mark (tile + wave); BLANK = the bare tile. During the rebirth the
     *  face stays FRONT and the wave draws through its reveal fraction instead. */
    private static final int FACE_FRONT = 0;
    private static final int FACE_BLANK = 1;

    // --- fields --------------------------------------------------------------------------------------

    private final Paint tilePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint wavePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint captionPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Path tilePath = new Path();
    private final Path wavePath = new Path();
    /** The rebirth's reveal destination - rewound and re-filled per frame, never allocated. */
    private final Path revealPath = new Path();
    private final PathMeasure waveMeasure = new PathMeasure(wavePath, false);
    /** The halos' filters, cached on the half-pixel radius exactly as the surface's do. */
    private final LruCache<Integer, BlurMaskFilter> glowFilters = new LruCache<>(16);

    /** Two springs per letter - scale, lift - the LetterSprings pairs. */
    private LyricsMotion.SpringSimulation[] poseSprings;
    /** The blob's level, the same 1.18 Hz spring that carries a held word's halo. */
    private final LyricsMotion.SpringSimulation glowSpring =
            new LyricsMotion.SpringSimulation(GLOW_HZ, GLOW_Z);
    /** letterPose's out pair, one scratch for the step pass. */
    private final float[] poseTarget = new float[2];
    /** Per-letter glow levels, recomputed in the step pass and read in the draw. */
    private float[] letterGlow;

    private String[] letters;
    private float[] letterX;
    private float[] letterAdv;
    private float titleWidth;
    private float titlePx;
    private float titleBaseline;
    private float captionBaseline;
    private float iconScale;
    private boolean hasVersion;
    private int titleColor = 0xff222222;
    private int captionColor = 0xff888888;

    /** The belt-and-suspenders latch: one draw-path failure parks the view on the static mark,
     *  so the header can never take the settings page down. */
    private boolean drawFailed;

    /** The running sequence: the open's wave-first order, or the tap replay's flip-to-blank
     *  order. The open runs once per view (the launcher rebuilds the page per open); the tap
     *  re-runs the click sequence from rest as often as the reader likes. */
    private int sequence = SEQ_OPEN;
    /** One scratch for the flip's beat math, written by {@link #flipState} and read by the
     *  draw - never allocated in the draw pass. */
    private final float[] flipScratch = new float[7];

    // the clock (the preview's frame loop shape: attach/visibility gated, ms with a carry)
    private boolean attached;
    private boolean visible;
    private boolean running;
    /** The running sequence's timeline. The open starts at {@link #OPEN_DELAY_MS} BELOW zero -
     *  the delay is the timeline's own negative prefix, so every read clamps to rest through
     *  it; the tap replay resets to exactly 0 (the reader: the delay is the first set's, not
     *  the click's). */
    private long elapsedMs = -OPEN_DELAY_MS;
    private long lastNanos;
    private long nanoCarry;

    // the wash's fields: the paint and the band's width - the gradient itself is rebuilt per
    // frame (the host's documented-in-drawSparkle local-matrix failure leaves no other way)
    private final Paint sparklePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float sparkleBandWidth;

    public SettingsHeaderView(Context context) {
        super(context);
        titlePaint.setTextSize(AndroidUtilities.dp(TITLE_SIZE_DP));
        captionPaint.setTextSize(AndroidUtilities.dp(CAPTION_SIZE_DP));
        captionPaint.setTextAlign(Paint.Align.CENTER);
        titlePx = titlePaint.getTextSize();
        applySettings();
        if (poseSprings == null) {
            segmentTitle(); // belt: the letter machine is never left unbuilt
        }
        // the replay: a tap from rest re-runs the click sequence (the rhythm row is the
        // precedent for an inner click listener on a non-clickable factory row); a tap while
        // a sequence is running does nothing - the reader's "you shouldnt be able to click
        // while its doing the animation"
        setOnClickListener(v -> replay());
    }

    /** The factory's entry: the view is always built - a failure inside leaves the base state,
     *  never a null (the Phase 255 contract). */
    static SettingsHeaderView create(Context context) {
        return new SettingsHeaderView(context);
    }

    /**
     * Re-reads what can change outside this view: the theme colours, the lyric face, the
     * version string. The launcher rebuilds the page per open, so this mostly matters for
     * recycled binds - and a bind must not requestLayout for nothing (the row rebinds on every
     * scroll-back), so only a face change or the caption block appearing/vanishing rebuilds.
     */
    public void applySettings() {
        titleColor = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText);
        captionColor = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);
        titlePaint.setColor(titleColor);
        glowPaint.setColor(titleColor);
        captionPaint.setColor(captionColor);
        // the title wears the shipped lyric face (the Default bold - what the adgif's name
        // rendered in and what the panel's held words draw with); System keeps the phone's own
        Typeface face = PlayerConfig.getLyricsFont() == 0
                ? PlayerConfig.playerTypefaceBold() : Typeface.DEFAULT_BOLD;
        boolean versionAppeared = (PlayerHook.headerVersion != null) != hasVersion;
        boolean rebuild = poseSprings == null || face != titlePaint.getTypeface()
                || versionAppeared;
        if (rebuild) {
            titlePaint.setTypeface(face);
            glowPaint.setTypeface(face);
            segmentTitle();
            hasVersion = PlayerHook.headerVersion != null;
            requestLayout();
        }
        invalidate();
    }

    /**
     * Splits the title into graphemes and measures every letter's advance and x offset - once
     * per face/size change, never per frame (P2). Every spring rests at the pose's rest, so the
     * letters are visible at rest from frame 0 and the sweep is pure motion on top.
     */
    private void segmentTitle() {
        letters = GraphemeSegmenter.segment(TITLE);
        if (letters == null || letters.length == 0) {
            letters = new String[]{TITLE};
        }
        int n = letters.length;
        letterX = new float[n];
        letterAdv = new float[n];
        float x = 0f;
        for (int i = 0; i < n; i++) {
            letterX[i] = x;
            letterAdv[i] = titlePaint.measureText(letters[i]);
            x += letterAdv[i];
        }
        titleWidth = x;
        letterGlow = new float[n];
        poseSprings = new LyricsMotion.SpringSimulation[2 * n];
        for (int i = 0; i < n; i++) {
            poseSprings[2 * i] = new LyricsMotion.SpringSimulation(POSE_SCALE_HZ, POSE_SCALE_Z);
            poseSprings[2 * i + 1] = new LyricsMotion.SpringSimulation(POSE_LIFT_HZ, POSE_LIFT_Z);
        }
        float restScale = LyricsMotion.LETTER_SCALE.at(0f);
        float restLift = LyricsMotion.LETTER_Y_OFFSET.at(0f);
        for (int i = 0; i < n; i++) {
            poseSprings[2 * i].resetTo(restScale);
            poseSprings[2 * i + 1].resetTo(restLift);
        }
        glowSpring.resetTo(0f);
    }

    /** The fixed height from the paints' own metrics - the icon is a fixed dp block, the text
     *  blocks are their ascent+descent. No version string, no caption block. */
    private int headerHeight() {
        Paint.FontMetrics tf = titlePaint.getFontMetrics();
        Paint.FontMetrics cf = captionPaint.getFontMetrics();
        int titleBlock = (int) (tf.descent - tf.ascent);
        int captionBlock = hasVersion ? (int) (cf.descent - cf.ascent) : 0;
        return AndroidUtilities.dp(PAD_TOP_DP + ICON_DP + GAP_ICON_TITLE_DP) + titleBlock
                + (hasVersion ? AndroidUtilities.dp(GAP_TITLE_CAPTION_DP) + captionBlock : 0)
                + AndroidUtilities.dp(PAD_BOTTOM_DP);
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        Paint.FontMetrics tf = titlePaint.getFontMetrics();
        Paint.FontMetrics cf = captionPaint.getFontMetrics();
        int iconTop = AndroidUtilities.dp(PAD_TOP_DP);
        int icon = AndroidUtilities.dp(ICON_DP);
        titleBaseline = iconTop + icon + AndroidUtilities.dp(GAP_ICON_TITLE_DP) - tf.ascent;
        captionBaseline = titleBaseline + tf.descent + AndroidUtilities.dp(GAP_TITLE_CAPTION_DP)
                - cf.ascent;
        setMeasuredDimension(width, headerHeight());
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        if (w > 0 && (w != oldw || h != oldh)) {
            rebuildGeometry(w);
        }
    }

    /** The icon's paths and shaders at the row's real width - rebuilt only here, never in the
     *  draw pass (the allocation rule). */
    private void rebuildGeometry(int width) {
        int icon = AndroidUtilities.dp(ICON_DP);
        int iconLeft = (int) (width / 2f - icon / 2f);
        int iconTop = AndroidUtilities.dp(PAD_TOP_DP);
        iconScale = icon / TILE;
        float r = TILE_RADIUS * iconScale;

        tilePath.rewind();
        tilePath.addRoundRect(iconLeft, iconTop, iconLeft + icon, iconTop + icon, r, r,
                Path.Direction.CW);
        // the wave in canvas space (the flip transform scales it wholesale)
        wavePath.rewind();
        wavePath.moveTo(iconLeft + WAVE_QUADS[0][0] * iconScale,
                iconTop + WAVE_QUADS[0][1] * iconScale);
        for (float[] quad : WAVE_QUADS) {
            wavePath.quadTo(iconLeft + quad[2] * iconScale, iconTop + quad[3] * iconScale,
                    iconLeft + quad[4] * iconScale, iconTop + quad[5] * iconScale);
        }
        int[] rampArgb = new int[RAMP_RGB.length];
        for (int i = 0; i < RAMP_RGB.length; i++) {
            rampArgb[i] = ((int) (RAMP_ALPHA[i] * 255f) << 24) | RAMP_RGB[i];
        }
        tilePaint.setShader(new LinearGradient(iconLeft, iconTop, iconLeft, iconTop + icon,
                TILE_TOP, TILE_BOTTOM, Shader.TileMode.CLAMP));
        wavePaint.setShader(new LinearGradient(iconLeft + WAVE_X0 * iconScale, 0,
                iconLeft + WAVE_X1 * iconScale, 0, rampArgb, RAMP_STOPS, Shader.TileMode.CLAMP));
        wavePaint.setStyle(Paint.Style.STROKE);
        wavePaint.setStrokeCap(Paint.Cap.ROUND);
        wavePaint.setStrokeWidth(WAVE_STROKE * iconScale);
        waveMeasure.setPath(wavePath, false);
        // the wash: the band's width only - its gradient is rebuilt per frame at the sweep's
        // current position (see drawSparkle for why the host leaves no other way)
        sparkleBandWidth = icon * SPARKLE_BAND_FRACTION;
    }

    // --- the clock ------------------------------------------------------------------------------------

    private final Choreographer.FrameCallback clock = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameNanos) {
            if (!attached || !visible || drawFailed) {
                lastNanos = 0L;
                running = false;
                return;
            }
            if (lastNanos != 0L) {
                // whole milliseconds with a nanosecond carry (the preview's clock idiom)
                nanoCarry += frameNanos - lastNanos;
                long wholeMs = nanoCarry / 1_000_000L;
                if (wholeMs > 0L) {
                    nanoCarry -= wholeMs * 1_000_000L;
                    elapsedMs += wholeMs;
                    if (elapsedMs >= 0L) {
                        // the open's negative prefix is the delay: the timeline reads rest
                        // through it, so nothing steps and nothing changes - the view holds
                        // the frame the layout pass already drew, zero idle draws
                        step(wholeMs / 1000f);
                    }
                }
            }
            lastNanos = frameNanos;
            if (elapsedMs >= 0L) {
                invalidate(); // parks the final pose on the last frame before the loop dies
            }
            if (settled()) {
                running = false;
                return;
            }
            Choreographer.getInstance().postFrameCallback(clock);
        }
    };

    /** One frame callback while the header is attached, seen and unsettled; none otherwise. */
    private void updateClock() {
        Choreographer choreographer = Choreographer.getInstance();
        choreographer.removeFrameCallback(clock);
        lastNanos = 0L;
        running = false;
        if (attached && visible && !settled()) {
            running = true;
            choreographer.postFrameCallback(clock);
        }
    }

    /**
     * The stillness gate: the running sequence done and every letter spring and the glow blob
     * settled. The springs' own settled() is the law - never a value compare (the Phase
     * 123-127 rule); the sequence's end is a timeline phase, the same reason the flip's face
     * swap keys on one. Rest is what arms the tap: a running sequence ignores clicks.
     */
    private boolean settled() {
        long end = sequence == SEQ_OPEN ? OPEN_CYCLE_MS : CLICK_CYCLE_MS;
        if (elapsedMs < end || drawFailed) {
            return false;
        }
        for (LyricsMotion.SpringSimulation spring : poseSprings) {
            if (!spring.settled()) {
                return false;
            }
        }
        return glowSpring.settled();
    }

    /**
     * The sweep's clock inside the running sequence: the open sings from frame 0 (parallel
     * with the wave's draw-in, the two the same length); the click replay sings the moment
     * its flip lands on the blank - no hold between them (the reader: "i dont want the logo
     * getting animated in to take any delay on manual activation"). Negative while parked -
     * the letters hold rest (the replay snapped them there at the tap) until their window
     * opens.
     */
    private long titleClockMs() {
        long t = elapsedMs;
        if (sequence == SEQ_CLICK) {
            t -= FLIP_MS;
        }
        return t;
    }

    /** Advances the springs toward the pose the sweep dictates, and the glow blob along. */
    private void step(float dt) {
        int n = letters.length;
        // the sweep: a synthetic word window across the whole title (the panel's held-word
        // model, no song clock); the letters stagger left to right across it
        long titleT = titleClockMs();
        boolean settling = titleT >= SEQ_ANIM_MS;
        float sweepU = titleT < 0 ? 0f
                : (settling ? 1f : titleT / (float) SEQ_ANIM_MS);
        // -2 parks the whole word at rest (the parked window before a replay's sweep opens);
        // -1 is the settle - every letter sung, the pose gliding home
        int active = titleT < 0 ? -2 : (settling ? -1 : Math.min(n - 1, (int) (sweepU * n)));
        float activeProgress = settling || active < 0 ? 0f : (sweepU * n) - active;
        // the blob's centre: the letter being sung, the last one once the sweep is done (the
        // same centre letterGlow's settle branch reads)
        int centre = active >= 0 ? active : n - 1;
        for (int i = 0; i < n; i++) {
            int state = settling ? LyricsMotion.LETTER_SUNG
                    : (i < active ? LyricsMotion.LETTER_SUNG
                    : (i == active ? LyricsMotion.LETTER_ACTIVE
                    : LyricsMotion.LETTER_NOT_SUNG));
            LyricsMotion.letterPose(i, active, activeProgress, state, poseTarget);
            poseSprings[2 * i].setGoal(poseTarget[0], false);
            poseSprings[2 * i].step(dt);
            poseSprings[2 * i + 1].setGoal(poseTarget[1], false);
            poseSprings[2 * i + 1].step(dt);
            letterGlow[i] = LyricsMotion.letterGlow(i - centre, active, state,
                    glowSpring.value());
        }
        glowSpring.setGoal(settling ? 0f : LyricsMotion.wordGlow(sweepU), false);
        glowSpring.step(dt);
    }

    // --- the draw ---------------------------------------------------------------------------------------

    @Override
    protected void onDraw(Canvas canvas) {
        if (drawFailed) {
            drawStatic(canvas);
            return;
        }
        try {
            drawIcon(canvas);
            drawTitle(canvas);
            if (hasVersion) {
                canvas.drawText(PlayerHook.headerVersion, getWidth() / 2f, captionBaseline,
                        captionPaint);
            }
        } catch (Throwable t) {
            // the reader's fallback law: the header never takes the settings page down - park
            // on the static mark for the rest of this view's life
            drawFailed = true;
            LyricsLog.warn("header", "draw failed, parked on the static mark: " + t);
            drawStatic(canvas);
        }
    }

    /** The static mark: tile + full wave + the title at rest + the caption, no transforms, no
     *  springs - the state the animation itself parks on. */
    private void drawStatic(Canvas canvas) {
        canvas.drawPath(tilePath, tilePaint);
        canvas.drawPath(wavePath, wavePaint);
        canvas.drawText(TITLE, getWidth() / 2f - titleWidth / 2f, titleBaseline, titlePaint);
        if (hasVersion) {
            canvas.drawText(PlayerHook.headerVersion, getWidth() / 2f, captionBaseline,
                    captionPaint);
        }
    }

    /** The icon, in the running sequence's state at {@link #elapsedMs}. Every branch lands on
     *  the same state draw - the handovers are still-to-identical-still by construction. */
    private void drawIcon(Canvas canvas) {
        float widthF = 1f;
        int face = FACE_FRONT;
        float alpha = 1f;
        float driftPx = 0f;
        float tilt = 0f;
        float pulse = 1f;
        float strokeBonus = 0f;
        float waveFraction = 1f;

        long t = elapsedMs;
        // the flip belongs to the replay only (the reader's 1.12.528 call): the open is
        // wave -> beat -> wash, no flourish
        boolean inFlip = sequence == SEQ_CLICK && t < FLIP_MS;
        if (inFlip) {
            // the replay's flip: arrives on the BLANK (the canvas resets)
            flipState(t, FACE_BLANK, flipScratch);
            widthF = flipScratch[0];
            face = (int) flipScratch[1];
            alpha = flipScratch[2];
            driftPx = flipScratch[3];
            tilt = flipScratch[4];
            pulse = flipScratch[5];
            strokeBonus = flipScratch[6];
        } else if (sequence == SEQ_OPEN) {
            if (t < SEQ_ANIM_MS) {
                // the wave draws itself in on the bare tile while the title's sweep sings -
                // the two the same length, finishing together
                float u = t / (float) SEQ_ANIM_MS;
                waveFraction = LyricsMotion.CubicBezier.evaluate(LyricsMotion.OPACITY_EASING, u);
            }
            // the wave done: FULL, static (the wash overlays below after the slight beat)
        } else {
            if (t < CLICK_CYCLE_MS) {
                // the wave rebirth + the title's sweep re-run, together, the moment the
                // flip lands on the blank - no hold between them (the reader's call)
                float u = (t - FLIP_MS) / (float) SEQ_ANIM_MS;
                waveFraction = LyricsMotion.CubicBezier.evaluate(LyricsMotion.OPACITY_EASING, u);
            }
            // past it: FULL, static (rest)
        }

        drawIconState(canvas, widthF, face, alpha, driftPx, tilt, pulse, strokeBonus,
                waveFraction);
        if (sequence == SEQ_OPEN && t >= SEQ_ANIM_MS + WASH_DELAY_MS && t < OPEN_CYCLE_MS) {
            // the finishing wash, once, right after the open's wave settles (+ the very
            // slight beat)
            drawSparkle(canvas, (t - SEQ_ANIM_MS - WASH_DELAY_MS) / (float) SPARKLE_MS);
        }
    }

    /** One frame of the finishing wash: the band's profile is a gradient whose CONSTRUCTION
     *  coordinates are the band's own screen span - a diagonal from its leading edge to its
     *  trailing one - and the tile path itself is the mask (antialiased, no clipPath). The
     *  recipe exists because of two probe-proven host facts (1.12.514-523, the phase file
     *  holds the arc): the 1.12.514 canvas-rotate recipe rotated an ORIGIN-CENTRED band about
     *  the TILE's centre, so the whole sweep ran parallel-offset off the mark and the tile
     *  clip hid every frame of it; and this host mishandles a shader's LOCAL MATRIX outright
     *  - a rotated matrix paints nothing on the hardware path whatever attach pattern wraps
     *  it (the surface's null-toggle included - 1.12.519-523 all dead), while gradients whose
     *  construction coords cover their geometry render fine (the tile, the wave, the 520
     *  probe runs). So the band moves by REBUILDING the gradient per frame at its current
     *  position - the allocation rule's documented exception: ~54 tiny objects once per open,
     *  forced by the host, and cheaper than any working alternative. Travel is the framework
     *  easeInOut (the reader's slow -> fast -> slow). */
    private void drawSparkle(Canvas canvas, float p) {
        // the reader's drama call (1.12.527): the framework easeInOut read FLAT at this span -
        // its band entered at 96% of its peak speed, no contrast to see - so the travel rides
        // the cubic-in-out on a slightly longer pass: the band crawls into the corner
        // (~480 px/s, slower than the old flat 507), rips the middle (~1630 px/s, ~3x) and
        // glides home. The slow-fast-slow is actually visible now.
        float u = LyricsMotion.clamp01(p);
        float e = u < 0.5f ? 4f * u * u * u : 1f - 4f * (1f - u) * (1f - u) * (1f - u);
        int icon = AndroidUtilities.dp(ICON_DP);
        float cx = getWidth() / 2f;
        float cy = AndroidUtilities.dp(PAD_TOP_DP) + icon / 2f;
        float travel = icon * 1.4142f + 2f * sparkleBandWidth;
        float d = travel * (e - 0.5f);
        float k = 0.70710678f; // cos 45 == sin 45
        // the band's start edge sits half a band up-diagonal of the band's centre
        float px = cx + (d - sparkleBandWidth / 2f) * k;
        float py = cy + (d - sparkleBandWidth / 2f) * k;
        sparklePaint.setShader(new LinearGradient(px, py,
                px + sparkleBandWidth * k, py + sparkleBandWidth * k,
                SPARKLE_COLORS, SPARKLE_STOPS, Shader.TileMode.CLAMP));
        canvas.drawPath(tilePath, sparklePaint);
    }

    /**
     * The flip's four beats at {@code tLocal} ms in, written into {@code out} (0 widthF, 1
     * face, 2 alpha, 3 driftPx, 4 tilt, 5 pulse, 6 strokeBonus) - the arriving face is
     * {@code backFace} - the replay's canvas reset (the open no longer flips, 1.12.528).
     */
    private void flipState(long tLocal, int backFace, float[] out) {
        if (tLocal < WINDUP_MS) {
            // beat 1: anticipation - squeeze and counter-tilt, accelerating out of rest
            float u = tLocal / (float) WINDUP_MS;
            u = u * u; // accelerate-quad
            out[0] = 1f - WINDUP_SQUEEZE * u;
            out[1] = FACE_FRONT;
            out[2] = 1f;
            out[3] = 0f;
            out[4] = -WINDUP_TILT * u;
            out[5] = 1f;
            out[6] = 0f;
            return;
        }
        if (tLocal < WINDUP_MS + MAIN_MS) {
            // beat 2: the main flip on the framework's accelerate-decelerate (the camera-flip
            // AVD's own curve); the face swap keys on the timeline phase
            float p = (tLocal - WINDUP_MS) / (float) MAIN_MS;
            float e = (1f - (float) Math.cos(Math.PI * p)) / 2f;
            float angle = (float) Math.toRadians(FLIP_ANGLE_A
                    + (FLIP_ANGLE_B - FLIP_ANGLE_A) * e);
            boolean front = p < SWAP_PHASE;
            float firstHalf = Math.min(1f, p / 0.5f);
            // the drift: LEFT while squashing, RIGHT while expanding, one sign constant
            float drift = DRIFT_SIGN * DRIFT_FRACTION * AndroidUtilities.dp(ICON_DP)
                    * (float) Math.sin(Math.PI * e);
            // the pulse: two accelerate halves peaking exactly at the swap
            float pulseU = front ? p / SWAP_PHASE : (1f - p) / (1f - SWAP_PHASE);
            // the wind-up tilt unwinds over the first quarter of the sweep (quint-out)
            float unw = Math.min(1f, p / 0.25f);
            unw = 1f - (1f - unw) * (1f - unw) * (1f - unw) * (1f - unw) * (1f - unw);
            out[0] = Math.abs((float) Math.cos(angle));
            out[1] = front ? FACE_FRONT : backFace;
            out[2] = 1f; // the light cue retired over the field background (see its note)
            out[3] = front ? -drift : drift;
            out[4] = -WINDUP_TILT * (1f - unw);
            out[5] = 1f + PULSE * pulseU * pulseU;
            out[6] = front ? STROKE_SWELL * firstHalf : 0f;
            return;
        }
        // beats 3+4: the landing + settle - the width rides the decelerate-quint home and
        // carries the driven cushion past full, then parks on the arriving face's state
        float u = Math.min(1f, (tLocal - WINDUP_MS - MAIN_MS)
                / (float) (LANDING_MS + SETTLE_MS));
        float home = 1f - (1f - u) * (1f - u) * (1f - u) * (1f - u) * (1f - u);
        float wStart = Math.abs((float) Math.cos(Math.toRadians(FLIP_ANGLE_B)));
        out[0] = (wStart + (1f - wStart) * home)
                * (1f + CUSHION * (float) Math.sin(Math.PI * u));
        out[1] = backFace;
        out[2] = 1f;
        out[3] = 0f;
        out[4] = 0f;
        out[5] = 1f;
        out[6] = 0f;
    }

    /**
     * The tap replay (the reader's call): the click sequence from its first frame - the flip
     * that turns into the BLANK, the beat of bare tile, then the wave rebirth and the title's
     * sweep run again. Only reachable from rest (the click listener checks); the letters snap
     * to rest at the tap, which the flip covers.
     */
    private void replay() {
        if (drawFailed || !settled()) {
            return; // a running sequence ignores clicks
        }
        sequence = SEQ_CLICK;
        elapsedMs = 0L;
        nanoCarry = 0L;
        float restScale = LyricsMotion.LETTER_SCALE.at(0f);
        float restLift = LyricsMotion.LETTER_Y_OFFSET.at(0f);
        for (int i = 0; i < letters.length; i++) {
            poseSprings[2 * i].resetTo(restScale);
            poseSprings[2 * i + 1].resetTo(restLift);
        }
        glowSpring.resetTo(0f);
        invalidate();
        updateClock();
    }

    /** One icon state, composed: squash + drift + tilt + pulse around the icon's centre, then
     *  the face itself in canvas space (the paths and shaders are already there). */
    private void drawIconState(Canvas canvas, float widthF, int face, float alpha,
                               float driftPx, float tilt, float pulse, float strokeBonus,
                               float waveFraction) {
        int icon = AndroidUtilities.dp(ICON_DP);
        float cx = getWidth() / 2f;
        float cy = AndroidUtilities.dp(PAD_TOP_DP) + icon / 2f;
        widthF = Math.max(0.004f, widthF);
        canvas.save();
        canvas.translate(cx + driftPx, cy);
        canvas.rotate(tilt);
        canvas.scale(widthF * pulse, pulse);
        canvas.translate(-cx, -cy);
        tilePaint.setAlpha((int) (alpha * 255f));
        canvas.drawPath(tilePath, tilePaint);
        boolean reveal = waveFraction < 0.999f;
        if (face == FACE_FRONT || reveal) {
            wavePaint.setAlpha((int) (alpha * 255f));
            wavePaint.setStrokeWidth((WAVE_STROKE + strokeBonus) * iconScale);
            if (reveal) {
                // the progressive reveal: PathMeasure.getSegment into the reused path (round
                // caps ride the segment), the shader colouring the drawn part by position
                revealPath.rewind();
                float len = waveMeasure.getLength();
                waveMeasure.getSegment(0f, len * LyricsMotion.clamp01(waveFraction),
                        revealPath, true);
                canvas.drawPath(revealPath, wavePaint);
            } else {
                canvas.drawPath(wavePath, wavePaint);
            }
        }
        canvas.restore();
    }

    /** The title: the letters at their sprung pose, the glow pass laid under each fill (the
     *  reference's Shadow - the blurred silhouette first, the glyph on top). */
    private void drawTitle(Canvas canvas) {
        int n = letters.length;
        float left = getWidth() / 2f - titleWidth / 2f;
        for (int i = 0; i < n; i++) {
            float scale = poseSprings[2 * i].value();
            float lift = poseSprings[2 * i + 1].value();
            float cx = left + letterX[i] + letterAdv[i] / 2f;
            float y = titleBaseline + LyricsMotion.LETTER_Y_SCALE * lift * titlePx;
            float glow = letterGlow[i];
            if (glow > 0.004f) {
                glowPaint.setMaskFilter(glowFilter(LyricsMotion.cssPxToShadow(
                        TITLE_GLOW_BASE_CSS_PX + TITLE_GLOW_SPAN_CSS_PX * glow, titlePx)));
                glowPaint.setAlpha((int) (Math.min(1f, glow * TITLE_GLOW_ALPHA) * 255f));
                drawLetter(canvas, i, cx, y, scale, glowPaint);
            }
            drawLetter(canvas, i, cx, y, scale, titlePaint);
        }
    }

    /** One letter, scaled about its own centre (the panel's anchor for every letter of a
     *  middle-of-word chain) at the given pose. */
    private void drawLetter(Canvas canvas, int i, float cx, float y, float scale, Paint paint) {
        canvas.save();
        canvas.translate(cx, y);
        canvas.scale(scale, scale);
        canvas.drawText(letters[i], -letterAdv[i] / 2f, 0f, paint);
        canvas.restore();
    }

    /** The halo's filter, cached on the half-pixel radius (the surface's glowFilter shape). */
    private BlurMaskFilter glowFilter(float radius) {
        Integer key = Math.max(1, Math.round(radius * 2f));
        BlurMaskFilter filter = glowFilters.get(key);
        if (filter == null) {
            filter = new BlurMaskFilter(key * 0.5f, BlurMaskFilter.Blur.NORMAL);
            glowFilters.put(key, filter);
        }
        return filter;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        updateClock();
    }

    @Override
    protected void onDetachedFromWindow() {
        attached = false;
        updateClock();
        super.onDetachedFromWindow();
    }

    @Override
    public void onVisibilityAggregated(boolean isVisible) {
        super.onVisibilityAggregated(isVisible);
        visible = isVisible;
        updateClock();
    }
}
