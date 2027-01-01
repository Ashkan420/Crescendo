package crescendo.player;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.AndroidUtilities.dpf2;
import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.CornerPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;

import androidx.core.graphics.ColorUtils;
import androidx.core.graphics.PathParser;

import org.telegram.messenger.R;

/**
 * The landscape cover's controls (Phase 97), the app's {@code CoverControls} in its
 * {@code !timeline} branch (LyricsControls.kt:610-676) with the reader's Row A arrangement on
 * top of it: a black 0.45 veil clipped to the cover's rounded corners, the transport row
 * (prev · play · next) centred in the cover, and one row above it — shuffle · queue · repeat
 * spread across the transport row's full width, so the queue sits over the play glyph and
 * shuffle/repeat sit at the edges above them (Row A is the reader's arrangement; the app's own
 * {@code !timeline} overlay is transport-only, its shuffle/repeat riding inside one five-slot
 * row — do not "correct" this into that shape).
 *
 * <p>The glyphs and their slots scale with the cover the way the app's do: the transport row is
 * five equal {@code weight(1f)} slots each a 48 dp touch height ({@code fillSlots},
 * LyricsControls.kt:921, {@code TOUCH_SIZE} :1001), the skips drawn 15% of the cover's width
 * ({@code coverSkipWidth}, :971), play 9.25/12 of that ({@code PlaybackRow}, :914) and the row
 * padded 6% of the cover each way (:650). The veil rides the shared {@code shown} alpha at 0.45
 * (:644) and the rows at {@code shown * 0.985} (:649), so the auto-hide fades one number and the
 * cover reads clean when it lands on zero.
 *
 * <p>The view itself is not clickable — touches between the buttons fall through to the cover's
 * own drag and palette gestures, exactly as the app hands them over (:607) — and while the
 * controls are faded out the buttons stop consuming too, so a tap on a darkened cover only
 * brings the controls back (the reader's decision 2). Everything the app's transport does on
 * press is ported verbatim: the shrink, the bounce, the skip's move-on and the play↔pause morph
 * (all per {@code PressableGlyph} :1011-1065 and {@code TransportGlyphs.kt}); every constant
 * carries its source line.
 */
public class CoverControlsView extends ViewGroup {

    public interface Delegate {
        void onShuffle();

        void onRepeat();

        void onPrev();

        void onNext();

        void onPlay();

        void onQueue();
    }

    /** The landscape cover's corners (LyricsControls.kt:805, COVER_CORNER_FRACTION). */
    static final float COVER_CORNER_FRACTION = 0.02f;
    /** The veil over the cover while the controls show (:644). */
    private static final float VEIL_ALPHA = 0.45f;
    /** The rows ride the same alpha a little under full (:649). */
    private static final float ROWS_ALPHA = 0.985f;
    /** The column's padding, 6% of the cover's side each way (:650). */
    private static final float COLUMN_PAD_SHARE = 0.06f;
    /**
     * The skips over the cover. The reference's 15% (coverSkipWidth, LyricsControls.kt:971)
     * rides its stage box - wider than the cover itself - and the app's own render reads the
     * skip at ~21% of the cover (measured off its landscape page, 2026-11-01); we draw over
     * the cover's box, so the share carries the box difference.
     */
    private static final float SKIP_SHARE = 0.21f;
    /** The slot model (PlaybackRow :898): skips 12 units, play 9.25, the sides 7. */
    private static final float PLAY_OF_SKIP = 9.25f / 12f;
    private static final float SIDE_OF_SKIP = 7f / 12f;
    /** Glyphs get a 48 dp touch area however small they draw (:1001, TOUCH_SIZE). */
    static final int TOUCH_HEIGHT_DP = 48;
    /** The press shrink (:1067, SHRINK). */
    private static final float SHRINK = 0.9f;
    /** `transition: transform 0.175s cubic-bezier(0.37, 0, 0.63, 1)` into `.Pressed` (:1003). */
    private static final int PRESS_MS = 175;
    /** `@keyframes pressAnimation` runs 600 ms over seven stops (:1070-1080). */
    private static final int BOUNCE_MS = 600;
    /** The skips move on over 420 ms (:979, SKIP_MOVE_MS), play morphs over 260 (:980, MORPH_MS). */
    private static final int SKIP_MOVE_MS = 420;
    private static final int MORPH_MS = 260;

    /** §BD Part 2: the pill's box — the glyph's width plus an 8 dp pad each way, the
     *  height 44, seated centred in the 48 dp touch slot. The pill is a tall rounded
     *  rectangle — narrower than it is tall — and its corner radius carries the state
     *  the like button's way (the reader's 2026-11-27 walk): a full-round capsule at
     *  rest, sharpening to the active radius when the button is on, animated on the
     *  flip with the like morph's own spring — and holding it squishes toward the
     *  square on the ES's press spring, the other buttons' press behaviour. */
    static final float PILL_PAD_DP = 8f;
    static final int PILL_HEIGHT_DP = 44;
    /** The pill's corner radius while ACTIVE (the press's target too) — the other MD3
     *  buttons' 12 dp round. */
    static final float PILL_RADIUS_DP = 12f;

    /** Row A's rest colour: opaque white - the reader's call (2026-11-01, "not transparent
     *  by default"); the on state's palette primary is what carries the state. */
    private static final int INACTIVE_COLOR = 0xFFFFFFFF;
    /** The press easing, cubic-bezier(0.37, 0, 0.63, 1) (:1004, PressEasing). */
    private static final float[] PRESS_CURVE = {0.37f, 0f, 0.63f, 1f};
    /** CSS's default ease, the per-step easing of the bounce (:1005, CssEase). */
    private static final float[] CSS_EASE = {0.25f, 0.1f, 0.25f, 1f};
    /** FastOutSlowIn, the skips' move-on and the play morph's curve (:930, :935). */
    private static final float[] FAST_OUT_SLOW_IN = {0.4f, 0f, 0.2f, 1f};
    /** The bounce's seven stops: scale(1 − ShrinkDelta · k) at each millisecond mark (:1070-1080). */
    private static final long[] BOUNCE_TIMES = {0, 96, 168, 264, 354, 438, 528};
    private static final float[] BOUNCE_K = {1f, -0.32f, 0.13f, -0.05f, 0.02f, -0.01f, 0f};

    // The app's own vectors, ported verbatim (SpicyIcons, LyricsControls.kt:1294-1310, and the
    // TransportGlyphs paths they share). The prev glyph is the same TrackSkip rotated 180°
    // (PressableGlyph's rotate = true, :943), not a mirrored path.
    private static final String TRACK_SKIP_PATH = "M 19.467 19.905 C 20.008 19.905 20.463 19.746 21.005 19.426 L 33.61 12.023 C 34.533 11.482 35 10.817 35 9.993 C 35 9.158 34.545 8.53 33.61 7.977 L 21.005 0.574 C 20.463 0.254 19.998 0.094 19.456 0.094 C 18.374 0.094 17.475 0.917 17.475 2.418 L 17.475 9.49 C 17.315 8.898 16.873 8.408 16.135 7.977 L 3.529 0.574 C 3 0.254 2.533 0.094 1.993 0.094 C 0.911 0.094 0 0.917 0 2.418 L 0 17.582 C 0 19.083 0.91 19.906 1.993 19.906 C 2.533 19.906 3 19.746 3.529 19.426 L 16.135 12.023 C 16.861 11.593 17.315 11.088 17.475 10.485 L 17.475 17.582 C 17.475 19.083 18.386 19.906 19.467 19.906 L 19.467 19.905 Z";
    private static final String PLAY_PATH = "M 1.558 20 C 2.006 20 2.381 19.838 2.874 19.561 L 16.622 11.572 C 17.527 11.053 17.894 10.65 17.894 9.997 C 17.894 9.35 17.527 8.948 16.622 8.419 L 2.874 0.439 C 2.381 0.153 2.006 0 1.558 0 C 0.706 0 0.106 0.654 0.106 1.694 L 0.106 18.298 C 0.106 19.346 0.706 20 1.558 20 L 1.558 20 Z";
    private static final String PAUSE_PATH = "M 4.427 19.963 C 5.513 19.963 6.06 19.416 6.06 18.33 L 6.06 1.66 C 6.06 0.545 5.513 0.037 4.427 0.037 L 1.633 0.037 C 0.548 0.037 0 0.575 0 1.66 L 0 18.331 C -0.009 19.416 0.538 19.963 1.633 19.963 L 4.427 19.963 Z M 13.377 19.963 C 14.462 19.963 15 19.416 15 18.33 L 15 1.66 C 15 0.545 14.462 0.037 13.376 0.037 L 10.573 0.037 C 9.487 0.037 8.949 0.575 8.949 1.66 L 8.949 18.331 C 8.949 19.416 9.487 19.963 10.573 19.963 L 13.376 19.963 L 13.377 19.963 Z";

    private final Paint veilPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF veilRect = new RectF();
    private final Path veilPath = new Path();
    /** §BH: the radius the clip path was last built with — the draw rebuilds it when the
     *  card's live radius (or its rect) moves, so the veil's corners follow the card's
     *  morph instead of this view's relayout clock. */
    private float veilRectRadius = -1f;
    private final GlyphButton shuffle;
    private final GlyphButton queue;
    private final GlyphButton repeat;
    private final GlyphButton prev;
    private final GlyphButton play;
    private final GlyphButton next;
    private final GlyphButton[] buttons;
    private float shown = 1f;
    private float cornerRadius = -1f;
    /** Row A's active-state carriers; a field, not a per-draw array (allocation in draw is a bug). */
    private final GlyphButton[] rowAButtons;
    private Delegate delegate;
    /**
     * §BD: the stage mode — the view floats over the landscape stage (the sheet lays it at
     * the cover's own width, full height, x-centred on the span, so the normal onLayout
     * geometry gives Row A the top and the transport the section's middle — the reader's
     * revision, 2026-11-25). The cover veil never draws (there is no cover under the
     * floating controls). The glyphs, the press machinery and the touch gates are untouched.
     */
    private boolean dockMode;

    public void setDockMode(boolean value) {
        if (dockMode != value) {
            dockMode = value;
            invalidate();
        }
    }

    /** §BI: the sheet's box-morph arms only on a real mode change — the flip gate reads
     *  the current mode before setDockMode overwrites it. */
    public boolean inDockMode() {
        return dockMode;
    }

    /**
     * §BD walk r1: the card's visibility, as the sheet knows it — the veil belongs to the
     * card, and a hidden card (the reveal, the stage's own hidden state) must not carry a
     * dark rounded rect over the canvas when the controls show. The rotate-during-lookup
     * case: the card carries the hidden state while the stage has not armed yet.
     */
    private boolean cardHidden;

    /**
     * §BG: the stage-arrival slide — the veil keeps drawing in dock mode while the card
     * slides out, so it goes WITH the card (its pose read below carries the card's alpha
     * and translation at draw time): one object leaving, everything gone together (the
     * reader's 2026-11-27 ask). The card's own alpha gates it to nothing at the slide's
     * end; the sheet clears the flag when the stage ends.
     */
    private boolean veilWithCard;

    public void setVeilWithCard(boolean value) {
        if (veilWithCard != value) {
            veilWithCard = value;
            invalidate();
        }
    }

    /** §BD walk r4: the card whose pose the veil rides — the veil is the card's visual
     *  stand-in, and a drag (or a flight) that moves the card must move the veil with it
     *  (the reference's veil is the card's own layer, so it slides together). The pose is
     *  read at draw time: no mirror writes, no pose drift between the two. */
    private View veilSource;

    /** §BD Part 2: the shared glass backdrop — the stage's pixels behind the pills. The
     *  backdrop is built after this view (the sheet hands it over at its construction);
     *  null until then, the pills draw nothing. */
    private GlassBackdrop glassBackdrop;

    /** §BD Part 2: the pills' two carriers — the tinted background (the accent family,
     *  the sheet's glass pills' own feed) and the plain fall-back (the tonal capsule, the
     *  other MD3 buttons' rest). Set from the sheet's applyTintColors pass; the buttons
     *  hold their own copies. */
    private int pillTintBg;
    private int pillPlainBg;

    public void setVeilSource(View source) {
        veilSource = source;
        invalidate();
    }

    public void setCardHidden(boolean value) {
        if (cardHidden != value) {
            cardHidden = value;
            invalidate();
        }
    }

    /** §BD Part 2: the pills' refraction source — pushed to the row A buttons. */
    public void setGlassBackdrop(GlassBackdrop backdrop) {
        if (glassBackdrop == backdrop) {
            return;
        }
        glassBackdrop = backdrop;
        for (GlyphButton b : rowAButtons) {
            b.setPillBackdrop(backdrop);
        }
        invalidate();
    }

    /** §BD Part 2: the pills' two carriers — the tinted background and the plain
     *  fall-back, pushed to the row A buttons from the sheet's applyTintColors pass. */
    public void setPillColors(int tint, int plain) {
        if (pillTintBg == tint && pillPlainBg == plain) {
            return;
        }
        pillTintBg = tint;
        pillPlainBg = plain;
        for (GlyphButton b : rowAButtons) {
            b.setPillColors(tint, plain);
        }
        invalidate();
    }

    /** §BD Part 2: the drop's flip re-inks the pills — the glass fills re-record on
     *  their next draws, the MD3 one re-reads its tinted switch. */
    public void invalidatePills() {
        for (GlyphButton b : rowAButtons) {
            b.invalidate();
        }
    }

    public CoverControlsView(Context context) {
        super(context);
        veilPaint.setStyle(Paint.Style.FILL);
        veilPaint.setColor(0xFF000000);
        int touchH = dp(TOUCH_HEIGHT_DP);
        // Row A wears the plugin's own strokes (the app reads its player's session icons — the
        // stated divergence), drawn from the same 24-unit boxes at the side slots' width.
        shuffle = new GlyphButton(context, PlayerIcon.SHUFFLE, null, 24f, 24f, true, false, false, () -> fire(Delegate::onShuffle));
        queue = new GlyphButton(context, PlayerIcon.QUEUE, null, 24f, 24f, true, false, false, () -> fire(Delegate::onQueue));
        repeat = new GlyphButton(context, PlayerIcon.REPEAT, null, 24f, 24f, true, false, false, () -> fire(Delegate::onRepeat));
        // Row B wears the app's own vectors; the skips carry the move-on animation and play the
        // play↔pause morph, both drawn per TransportGlyphs.kt. The play button's frame is the
        // pause glyph's (15 x 20) — the morph draws both shapes inside it (TransportGlyphs.kt:80).
        // The skips' alt path is the triangle their move-on draws with, not a morph state — the
        // `morphs` flag is what routes the draw, and `moveOnOnTap` is what plays it (the tap
        // fires the move-on itself, the way PlaybackRow's moveOn wraps the click, :944).
        prev = new GlyphButton(context, TRACK_SKIP_PATH, PLAY_PATH, 35f, 20f, false, false, true, () -> fire(Delegate::onPrev));
        prev.setRotated(true);
        play = new GlyphButton(context, PLAY_PATH, PAUSE_PATH, 15f, 20f, false, true, false, () -> fire(Delegate::onPlay));
        next = new GlyphButton(context, TRACK_SKIP_PATH, PLAY_PATH, 35f, 20f, false, false, true, () -> fire(Delegate::onNext));
        buttons = new GlyphButton[]{shuffle, queue, repeat, prev, play, next};
        rowAButtons = new GlyphButton[]{shuffle, queue, repeat};
        for (GlyphButton b : buttons) {
            b.setTouchHeight(touchH);
            addView(b);
        }
        // Descriptions resolve through LocaleController, like every description this plugin
        // sets: the locale packs carry the strings, and a raw Context.getString on these IDs
        // is a Resources.NotFoundException on this host (it crashed the sheet open, 1.12.185).
        // The transport is never "off": only shuffle and repeat carry the active/inactive pair.
        prev.setActive(true, false);
        play.setActive(true, false);
        next.setActive(true, false);
        shuffle.setContentDescription(getString(R.string.ShuffleList));
        prev.setContentDescription(getString(R.string.AccDescrPrevious));
        next.setContentDescription(getString(R.string.Next));
        queue.setContentDescription(PlayerStrings.get("queue"));
    }

    public void setDelegate(Delegate delegate) {
        this.delegate = delegate;
    }

    private void fire(DelegateCall call) {
        if (delegate != null) {
            call.run(delegate);
        }
    }

    private interface DelegateCall {
        void run(Delegate d);
    }

    /**
     * The shared shown alpha, 0..1: the veil at 0.45 of it, the rows at 0.985 of it. At zero the
     * buttons also stop consuming, so a tap on the faded cover reaches the cover itself.
     */
    public void setShown(float value) {
        float a = Math.max(0f, Math.min(1f, value));
        if (shown == a) {
            return;
        }
        shown = a;
        veilPaint.setAlpha(Math.round(255f * VEIL_ALPHA * a));
        float rows = a * ROWS_ALPHA;
        for (GlyphButton b : buttons) {
            b.setAlpha(rows);
        }
        invalidate();
    }

    /**
     * Row A's active state speaks the plugin's tint language (the audit's P8): the palette
     * primary when on — the 3-dots' Phase 76 convention, carried onto the cover's glyphs —
     * against the opaque white rest. The on-state carrier is the pill itself, its radius
     * sharpening with the state the like button's way; the old darker disc behind the glyph
     * is gone — through the translucent glass pills it read as a second, dimmer circle under
     * the button (the reader's 2026-11-27 walk). The transport stays full white:
     * prev/play/next have no off state.
     */
    public void setActiveTint(int tint) {
        shuffle.setActiveColor(tint);
        repeat.setActiveColor(tint);
    }

    /** Shuffle/repeat read their host states beside the portrait row (updateModes); the
     *  repeat-one badge is the portrait row's "1", which the landscape glyph lacked. The
     *  animated flag rides the portrait row's setModes — the bind snaps, the taps morph. */
    public void setModes(boolean shuffleOn, boolean repeatOn, boolean repeatOne, boolean animated) {
        shuffle.setActive(shuffleOn, animated);
        repeat.setActive(repeatOn, animated);
        repeat.setBadge(repeatOne);
        repeat.setContentDescription(getString(
                repeatOne ? R.string.AccDescrRepeatOne : repeatOn ? R.string.AccDescrRepeatList : R.string.AccDescrRepeatOff));
    }

    /**
     * Swaps the badge numeral's family for the Full font scope (Phase 99) across every glyph
     * button; null restores each paint's constructor face. The numeral keeps its fake-bold
     * treatment (drawn in per draw), so only the family moves.
     */
    public void setCustomTypeface(Typeface family) {
        for (GlyphButton button : buttons) {
            button.setCustomTypeface(family);
        }
    }

    /** The transport's play↔pause morph retargets here beside the portrait row (updatePlayState). */
    public void setPlaying(boolean playing) {
        play.setPaused(playing);
        play.setContentDescription(getString(
                playing ? R.string.AccActionPause : R.string.AccActionPlay));
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = MeasureSpec.getSize(widthMeasureSpec);
        int h = MeasureSpec.getSize(heightMeasureSpec);
        int touchH = dp(TOUCH_HEIGHT_DP);
        for (GlyphButton b : buttons) {
            b.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(touchH, MeasureSpec.EXACTLY));
        }
        setMeasuredDimension(w, h);
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int w = r - l;
        int h = b - t;
        float radius = w * COVER_CORNER_FRACTION;
        if (cornerRadius != radius) {
            cornerRadius = radius;
            veilPath.rewind();
            veilRect.set(0f, 0f, w, h);
            veilPath.addRoundRect(veilRect, radius, radius, Path.Direction.CW);
        }
        int touchH = dp(TOUCH_HEIGHT_DP);
        float pad = w * COLUMN_PAD_SHARE;
        float rowW = Math.max(0f, w - pad * 2f);
        float skip = w * SKIP_SHARE;
        float playW = skip * PLAY_OF_SKIP;
        float sideW = skip * SIDE_OF_SKIP;
        int rowTop = (h - touchH) / 2;
        // Row B: three equal slots tile the padded row — the app's !timeline row runs three
        // weight(1f) touch slots once its side actions are elsewhere (LyricsControls.kt:913's
        // sides flag with dropEmptySides, :921's fillSlots), and ours ARE elsewhere: Row A is
        // the reader's arrangement. The first cut kept the app's five-slot geometry and the
        // skips sat ~12% of the cover too far in (the audit's P7). Each glyph still draws at
        // its own width centred in its slot — skips 15% of the cover, play 9.25/12 of that.
        float slot = rowW / 3f;
        prev.layout(Math.round(pad), rowTop, Math.round(pad + slot), rowTop + touchH);
        play.layout(Math.round(pad + slot), rowTop, Math.round(pad + slot * 2f), rowTop + touchH);
        next.layout(Math.round(pad + slot * 2f), rowTop, Math.round(pad + rowW), rowTop + touchH);
        prev.setGlyphWidth(skip);
        next.setGlyphWidth(skip);
        play.setGlyphWidth(playW);
        // Row A: shuffle · queue · repeat spread SpaceBetween across Row B's full width — the
        // queue lands over the play glyph by geometry, shuffle/repeat at the edges (the reader's
        // decision). Their glyphs draw at the app's side-slot width (sideWidth, :915).
        // Row A sits at the cover's top, the app's floating-buttons row (the column pad from
        // the top edge) - the first cut hung it directly above the transport row, which read
        // as mid-cover (the reader's 2026-11-01 call).
        int aTop = Math.round(pad);
        // Walk r2: the button's laid width IS the pill's box (the glyph's width plus the pad
        // each way, drawPill's own formula) — the reader's r1 report: the pill read as a bare
        // rectangle because its rounded corners sat outside the narrow slot and the parent's
        // default child clip (ViewGroup clipChildren) cut them. The pill now draws inside its
        // own view; the glyph stays centred in the laid width, so the touch bounds only grow.
        // The +1 px headroom keeps the parent's clip off the pill's antialiased edge whatever
        // the rounding does.
        int pillW = (int) Math.ceil(sideW) + dp(PILL_PAD_DP) * 2 + 1;
        shuffle.layout(Math.round(pad + sideW / 2f - pillW / 2f), aTop, Math.round(pad + sideW / 2f + pillW / 2f), aTop + touchH);
        queue.layout(Math.round(w / 2f - pillW / 2f), aTop, Math.round(w / 2f + pillW / 2f), aTop + touchH);
        repeat.layout(Math.round(w - pad - sideW / 2f - pillW / 2f), aTop, Math.round(w - pad - sideW / 2f + pillW / 2f), aTop + touchH);
        shuffle.setGlyphWidth(sideW);
        queue.setGlyphWidth(sideW);
        repeat.setGlyphWidth(sideW);
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        // The veil, clipped to the cover's 2% corners (:639-645). The clip path is rebuilt only
        // when the corner radius moves (allocation in the draw path is a bug). The stage has no
        // cover under the floating controls, and a hidden card carries none either — the veil
        // draws only over a visible card. §BG: while the stage-arrival slide runs, the veil
        // rides the card out of dock mode's gate — its pose read below fades and slides it
        // with the card, everything gone together.
        if (shown > 0f && cornerRadius >= 0f && (!dockMode || veilWithCard) && !cardHidden) {
            // §BD walk r4: the veil rides the card's live pose — the drag's slide, the
            // rotation and the distance fade all read off the card view at draw time (the
            // sheet's pump keeps this view invalidated while the card moves).
            float srcAlpha = 1f;
            float tx = 0f;
            float ty = 0f;
            float rot = 0f;
            float cw = getWidth();
            float ch = getHeight();
            float cr = cornerRadius;
            if (veilSource != null) {
                srcAlpha = veilSource.getAlpha();
                // §BG walk r1: the FULL pose — layout offsets + translations. The dock lays
                // this view at the docked bar's centre, full height, not over the card; the
                // veil's rect must ride the card's own rect through the exit slide whatever
                // box this view sits in (the over-the-card arrangement reads the same offsets
                // as zero — the reader's r1 report: the veil showed at the top middle of the
                // canvas section while the slide ran).
                tx = veilSource.getLeft() - getLeft() + veilSource.getTranslationX();
                ty = veilSource.getTop() - getTop() + veilSource.getTranslationY();
                rot = veilSource.getRotation();
                // §BH: the veil is the card's stand-in — its rect is the CARD's size and
                // its corners the card's LIVE radius. The old shape drew this view's own
                // box (the dock lays it full-height: the veil ran past the card's bottom
                // to the screen's edge — the reader's "below it, touches the bottom") with
                // a width-derived radius rebuilt only on this view's relayout, so the
                // card's radius morph left the corners behind ("not the same rounded
                // corners as the cover sometimes").
                if (veilSource instanceof CoverImage) {
                    cr = ((CoverImage) veilSource).getRadius();
                }
                cw = veilSource.getWidth();
                ch = veilSource.getHeight();
            }
            if (cr != veilRectRadius || veilRect.width() != cw || veilRect.height() != ch) {
                veilRectRadius = cr;
                veilPath.rewind();
                veilRect.set(0f, 0f, cw, ch);
                veilPath.addRoundRect(veilRect, cr, cr, Path.Direction.CW);
            }
            if (srcAlpha > 0f) {
                veilPaint.setAlpha(Math.round(255f * VEIL_ALPHA * shown * srcAlpha));
                int save = canvas.save();
                canvas.translate(tx, ty);
                if (rot != 0f) {
                    // The pivot is the card's own centre in this view's space.
                    canvas.rotate(rot, tx + cw / 2f, ty + ch / 2f);
                }
                canvas.clipPath(veilPath);
                veilRect.set(0f, 0f, cw, ch);
                canvas.drawRect(veilRect, veilPaint);
                canvas.restoreToCount(save);
            }
        }
        super.dispatchDraw(canvas);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        // While faded out nothing here consumes: the down that shows the controls again falls
        // through to the cover (the reader's decision 2), and with them showing the buttons are
        // the only consumers — the empty areas keep reaching the cover's own gestures (:607).
        if (shown <= 0.01f) {
            return false;
        }
        return super.dispatchTouchEvent(ev);
    }

    /** True when the point (in this view's coordinates) is on one of the slot buttons: the
     *  sheet's tap-to-hide must not fire over a button touch. */
    public boolean hitsButton(float x, float y) {
        for (GlyphButton b : buttons) {
            if (x >= b.getLeft() && x < b.getLeft() + b.getWidth()
                    && y >= b.getTop() && y < b.getTop() + b.getHeight()) {
                return true;
            }
        }
        return false;
    }

    /**
     * One transport button, the app's {@code PressableGlyph} (LyricsControls.kt:1011-1065) drawn
     * on a Canvas instead of Compose: the glyph shrinks to 0.9 over 175 ms on press
     * (cubic-bezier(0.37, 0, 0.63, 1)), release plays the 600 ms seven-stop bounce with CSS ease
     * per step, a VirtualKey haptic lands on the tap (:1044), and the skips move on and play
     * morphs to pause per {@code TransportGlyphs.kt}. All clocks are read at draw time — no
     * animators, no invalidation loops beyond the frames a moving value needs.
     */
    private static final class GlyphButton extends View {

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path glyphPath;
        private final Path altPath;
        private final Path workPath = new Path();
        private final float designW;
        private final float designH;
        private final boolean stroked;
        private final boolean morphs;
        private final boolean moveOnOnTap;
        private final Runnable onClick;
        /** The glyph's on colour: the palette primary on the stateful Row A pair (the audit's
         *  P8 treatment), plain white on the transport — never an off state. */
        private int activeColor = 0xFFFFFFFF;
        /** The repeat-one state: a "1" in a tint circle at the glyph's corner, drawn here. */
        private boolean badge;
        private final Paint badgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint badgeTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int touchHeight;
        private float glyphWidth;
        private boolean rotated;
        private boolean active;
        // Press state: the shrink from the scale at the down to 0.9, then the bounce back.
        private boolean pressing;
        private long pressAt;
        private long bounceAt = -1L;
        // The skip's move-on: 0 → 1 over SKIP_MOVE_MS, then back to 0.
        private long moveAt = -1L;
        // The play↔pause morph: from → to over MORPH_MS (the frame is the pause glyph's).
        private float morphFrom;
        private float morphTo = -1f;
        private long morphAt = -1L;
        // §BD Part 2: the pill's state — the backdrop (the stage's pixels), the two
        // carriers, the fill (glass styles), and its own paint/offset pair. The fill is
        // built once at the backdrop hand-off (setPillBackdrop, the portrait precedent)
        // — never in the draw path.
        private GlassBackdrop pillBackdrop;
        private GlassFillDrawable pillFill;
        private int pillTintBg;
        private int pillPlainBg;
        private final Paint pillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int[] pillRootOffset = new int[2];
        /** The pill's radius morph (the like button's model): 0 = the full-round capsule at
         *  rest, 1 = the active 12 dp rectangle. The like morph's own spring — MorphButton's
         *  active, ported verbatim (0, 600, 1, 0.002). Queue never activates, so its target
         *  stays 0 and the capsule never sharpens; the transport's pill is transparent. */
        private final Spring shape = new Spring(0, 600f, 1f, 0.002f);
        /** The press half of the shape morph — the other buttons' press behaviour (the
         *  reader's 2026-11-27 addendum): holding the pill squishes it toward the square
         *  while the finger is down, the way the ES buttons' press runs. The nested lerp
         *  and the spring are ExpressiveStateDrawable's shape pair, verbatim. */
        private final Spring pressShape = new Spring(0, 800f, 0.6f, 0.002f);
        private long shapeFrame;

        GlyphButton(Context context, String path, String alt, float dw, float dh, boolean stroked,
                    boolean morphs, boolean moveOnOnTap, Runnable onClick) {
            super(context);
            this.designW = dw;
            this.designH = dh;
            this.stroked = stroked;
            this.morphs = morphs;
            this.moveOnOnTap = moveOnOnTap;
            this.glyphPath = PathParser.createPathFromPathData(path);
            this.altPath = alt == null ? null : PathParser.createPathFromPathData(alt);
            this.onClick = onClick;
            if (stroked) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeJoin(Paint.Join.ROUND);
            } else {
                paint.setStyle(Paint.Style.FILL);
            }
            paint.setColor(0xFFFFFFFF);
        }

        void setTouchHeight(int h) {
            touchHeight = h;
        }

        void setGlyphWidth(float w) {
            glyphWidth = w;
        }

        void setRotated(boolean value) {
            rotated = value;
        }

        void setActiveColor(int color) {
            if (activeColor != color) {
                activeColor = color;
                if (active) {
                    invalidate();
                }
            }
        }

        /** The badge numeral's family under the Full font scope (Phase 99); null clears back
         *  to the paint's default. The fake-bold flag is drawn in per draw and survives. */
        void setCustomTypeface(Typeface family) {
            if (badgeTextPaint.getTypeface() != family) {
                badgeTextPaint.setTypeface(family);
                invalidate();
            }
        }

        /** Row A's active state: the palette primary against the opaque white rest — the app
         *  has no state pair here, ours speaks the plugin's tint language. The pill's radius
         *  carries the state the like button's way: a full-round capsule at rest, the 12 dp
         *  rectangle when on, morphing on the flip with the like morph's own spring. */
        void setActive(boolean value, boolean animated) {
            if (active != value) {
                active = value;
                if (animated) {
                    shape.target = value ? 1f : 0f;
                } else {
                    shape.snap(value ? 1f : 0f);
                }
                invalidate();
            }
        }

        void setBadge(boolean value) {
            if (badge != value) {
                badge = value;
                invalidate();
            }
        }

        /** §BD Part 2: the pill's refraction source — a null clears the fill (the
         *  ladder's floor draws the MD3 pill instead). Walk r2: the fill is built once
         *  here at the hand-off and registered with the backdrop — the portrait
         *  precedent (MorphButton.attachGlass: fill built at construction +
         *  backdrop.add()), never built in the draw path. */
        void setPillBackdrop(GlassBackdrop backdrop) {
            pillBackdrop = backdrop;
            pillFill = null;
            if (backdrop != null) {
                pillFill = new GlassFillDrawable(backdrop);
                backdrop.add(pillFill);
            }
            invalidate();
        }

        /** §BD Part 2: the pill's two carriers, pushed from the sheet's pass. */
        void setPillColors(int tint, int plain) {
            pillTintBg = tint;
            pillPlainBg = plain;
            invalidate();
        }



        private int currentColor() {
            return active ? activeColor : INACTIVE_COLOR;
        }

        void setPaused(boolean paused) {
            float target = paused ? 1f : 0f;
            if (morphTo == target) {
                return;
            }
            morphFrom = pauseProgress();
            morphTo = target;
            morphAt = System.currentTimeMillis();
            invalidate();
            postInvalidateOnAnimation();
        }

        void startMoveOn() {
            moveAt = System.currentTimeMillis();
            invalidate();
            postInvalidateOnAnimation();
        }

        private float pauseProgress() {
            if (morphAt < 0L) {
                return morphTo;
            }
            float t = (System.currentTimeMillis() - morphAt) / (float) MORPH_MS;
            if (t >= 1f) {
                morphAt = -1L;
                return morphTo;
            }
            return morphFrom + (morphTo - morphFrom) * LyricsMotion.CubicBezier.evaluate(FAST_OUT_SLOW_IN, t);
        }

        private float moveOnProgress() {
            if (moveAt < 0L) {
                return 0f;
            }
            float t = (System.currentTimeMillis() - moveAt) / (float) SKIP_MOVE_MS;
            if (t >= 1f) {
                moveAt = -1L;
                return 0f;
            }
            return LyricsMotion.CubicBezier.evaluate(FAST_OUT_SLOW_IN, t);
        }

        /** §BD Part 2: the pill behind the glyph — the reader's Row A restyle (decision 9),
         *  per glass_style: MD3 draws the opaque tinted pill (the sheet's other MD3 buttons'
         *  round), Liquid the plain LG material (no tint by decision), Frosted the
         *  frosted-blur pill with the tint switch's wash. §AQ's drop folds into the MD3/
         *  Frosted tinted read — the tinted pills untint while the canvas draws. The radius
         *  carries the active state the like button's way (the reader's 2026-11-27 walk):
         *  a full-round capsule at rest, the 12 dp rectangle when on, morphing on the flip —
         *  and the press squishes it toward the square while held, the ES's nested lerp.
         *  No backdrop (below API 31, or before the sheet's hand-off) falls to the MD3
         *  pill — the ladder's floor. */
        private void drawPill(Canvas canvas) {
            float pw = glyphWidth + dp(PILL_PAD_DP) * 2f;
            float ph = dp(PILL_HEIGHT_DP);
            float px = (getWidth() - pw) / 2f;
            float py = (getHeight() - ph) / 2f;
            // The stateful radius, the ES's nested lerp (ExpressiveStateDrawable.getCornerRadius):
            // the active spring drives the like morph between the rest capsule (half the box's
            // smaller side) and the 12 dp rectangle, then the press spring squishes the result
            // toward the square while the finger is down.
            float rest = Math.min(pw, ph) / 2f;
            float sq = Math.min(dpf2(PILL_RADIUS_DP), rest);
            float base = rest + (sq - rest) * Math.max(0f, Math.min(1f, shape.value));
            float rl = base + (sq - base) * Math.max(0f, Math.min(1f, pressShape.value));
            int style = pillBackdrop != null
                    ? PlayerConfig.effectiveGlassStyle() : PlayerConfig.GLASS_MD3;
            if (style == PlayerConfig.GLASS_MD3) {
                boolean tinted = PlayerConfig.isGlassTintEnabled()
                        && !GlassFillDrawable.isTintDropActive();
                pillPaint.setColor(tinted ? pillTintBg : pillPlainBg);
                canvas.drawRoundRect(px, py, px + pw, py + ph, rl, rl, pillPaint);
                return;
            }
            // The fill is already built — setPillBackdrop constructs it with the backdrop
            // (the portrait precedent), so this branch only runs when pillBackdrop != null.
            pillFill.setLiquidStyle(style == PlayerConfig.GLASS_LIQUID);
            pillFill.setShape(Math.round(px), Math.round(py), Math.round(px + pw),
                    Math.round(py + ph), rl, rl);
            boolean tinted = style == PlayerConfig.GLASS_FROSTED
                    && PlayerConfig.isGlassTintEnabled()
                    && !GlassFillDrawable.isTintDropActive();
            pillFill.setTintGovernor(tinted ? Boolean.TRUE : Boolean.FALSE);
            // The colour always rides: the governor zeroes the uniform in the record (the
            // Phase 146 plain path) — an alpha-0 setTint would trip the fill's draw
            // early-return and kill the untinted pill's glass body.
            pillFill.setTint(pillTintBg, GlassFillDrawable.TINT_ALPHA);
            pillBackdrop.registerOwner(this);
            pillBackdrop.offsetOf(this, pillRootOffset);
            pillFill.setSourceOffset(pillRootOffset[0], pillRootOffset[1]);
            pillFill.draw(canvas);
        }

        private float scale() {
            long now = System.currentTimeMillis();
            if (pressing) {
                float t = Math.min(1f, (now - pressAt) / (float) PRESS_MS);
                return 1f + (SHRINK - 1f) * LyricsMotion.CubicBezier.evaluate(PRESS_CURVE, t);
            }
            if (bounceAt >= 0L) {
                float ms = now - bounceAt;
                if (ms >= BOUNCE_MS) {
                    bounceAt = -1L;
                    return 1f;
                }
                // The seven stops, CSS-eased per step (:1070-1080); after the last stop (528 ms)
                // the keyframe spec holds 1 to the full 600.
                float delta = 1f - SHRINK;
                for (int i = 0; i < BOUNCE_TIMES.length - 1; i++) {
                    if (ms <= BOUNCE_TIMES[i + 1]) {
                        float u = (ms - BOUNCE_TIMES[i]) / (float) (BOUNCE_TIMES[i + 1] - BOUNCE_TIMES[i]);
                        float ka = 1f - delta * BOUNCE_K[i];
                        float kb = 1f - delta * BOUNCE_K[i + 1];
                        return ka + (kb - ka) * LyricsMotion.CubicBezier.evaluate(CSS_EASE, u);
                    }
                }
                return 1f;
            }
            return 1f;
        }

        private boolean animating() {
            return pressing || bounceAt >= 0L || moveAt >= 0L || morphAt >= 0L;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), touchHeight);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    pressing = true;
                    bounceAt = -1L;
                    pressAt = System.currentTimeMillis();
                    pressShape.target = 1f;
                    getParent().requestDisallowInterceptTouchEvent(true);
                    postInvalidateOnAnimation();
                    return true;
                case MotionEvent.ACTION_UP:
                    pressing = false;
                    bounceAt = System.currentTimeMillis();
                    pressShape.target = 0f;
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    if (moveOnOnTap) {
                        startMoveOn();
                    }
                    onClick.run();
                    postInvalidateOnAnimation();
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    // A cancelled gesture still releases the glyph (:1040-1041 — the bounce runs
                    // whatever the up said); only the click waits for a real release.
                    pressing = false;
                    bounceAt = System.currentTimeMillis();
                    pressShape.target = 0f;
                    postInvalidateOnAnimation();
                    return true;
            }
            return super.onTouchEvent(event);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (glyphWidth <= 0f) {
                return;
            }
            // The radius morph's frame clock, MorphButton's shape (lastFrame zeroed at rest so
            // a re-armed morph never inherits a stale dt).
            long now = SystemClock.elapsedRealtime();
            float dt = shapeFrame == 0 ? 0.016f : (now - shapeFrame) / 1000f;
            shapeFrame = now;
            boolean moving = shape.step(dt);
            moving |= pressShape.step(dt);
            drawPill(canvas);
            paint.setColor(currentColor());
            float s = scale();
            canvas.save();
            canvas.translate(getWidth() / 2f, getHeight() / 2f);
            canvas.scale(s, s);
            if (rotated) {
                canvas.rotate(180f);
            }
            if (morphs) {
                drawPlayPause(canvas, pauseProgress());
            } else {
                drawSkip(canvas, moveOnProgress());
            }
            if (badge) {
                drawBadge(canvas);
            }
            canvas.restore();
            moving |= animating();
            if (moving) {
                postInvalidateOnAnimation();
            } else {
                shapeFrame = 0;
            }
        }

        /** The glyph box for a drawn width: the design box's aspect carries the height. */
        private float boxHeight(float boxW) {
            return boxW * (designH / designW);
        }

        /**
         * The skip at rest and mid-move-on (TransportGlyphs.kt:22-48): at 0 it is the plain
         * glyph; from 0 to 1 the front triangle shrinks away ahead, the back one slides into its
         * place, and a new one grows in behind. The triangle is the skip glyph's own half — the
         * rounded Play path — drawn in the 35 x 20 frame's unit space.
         */
        private void drawSkip(Canvas canvas, float p) {
            float unit = glyphWidth / designW;
            if (stroked) {
                paint.setStrokeWidth(2f);
            }
            if (p <= 0f) {
                canvas.save();
                canvas.translate(-glyphWidth / 2f, -boxHeight(glyphWidth) / 2f);
                canvas.scale(unit, unit);
                canvas.drawPath(glyphPath, paint);
                canvas.restore();
                return;
            }
            float half = 17.475f;
            float leaveShift = 7f;
            float triW = 17.9f;
            canvas.save();
            canvas.translate(-glyphWidth / 2f, -designH * unit / 2f);
            canvas.scale(unit, unit);
            triangle(canvas, altPath, lerp(0f, half, p), 1f, 1f, triW);
            triangle(canvas, altPath, half + leaveShift * p, 1f - p, 1f - p, triW);
            if (p > 0f) {
                triangle(canvas, altPath, 0f, p, p, triW);
            }
            canvas.restore();
        }

        /** One triangle at [x] in the glyph's 35 x 20 frame, scaled about its own centre. */
        private void triangle(Canvas canvas, Path triangle, float x, float scale, float alpha, float triW) {
            if (scale <= 0f || alpha <= 0f) {
                return;
            }
            canvas.save();
            canvas.translate(x, 0f);
            canvas.scale(scale, scale, triW / 2f, designH / 2f);
            paint.setAlpha(Math.round(255f * alpha * Color.alpha(currentColor()) / 255f));
            canvas.drawPath(triangle, paint);
            paint.setAlpha(Color.alpha(currentColor()));
            canvas.restore();
        }

        /**
         * Play turning into pause and back (TransportGlyphs.kt:79-116): the frame is the pause
         * glyph's (15 x 20); the play triangle sits in it at its own unit as it always has. The
         * morph lerps the triangle's two halves corner-for-corner into the two bars, with the
         * corner path effect keeping the rounded shape at the two units' mix. At rest the real
         * glyphs draw — the morph's halves would show a seam down the triangle.
         */
        private void drawPlayPause(Canvas canvas, float t) {
            float frameW = glyphWidth;
            float frameH = frameW * (20f / 15f);
            float pauseUnit = frameW / 15f;
            float playUnit = frameW / 18f;
            if (t <= 0f) {
                // The plain play glyph, at its own unit and vertically centred (the frame's
                // playTop placement, TransportGlyphs.kt:90).
                float glyphH = 20f * playUnit;
                canvas.save();
                canvas.translate(-frameW / 2f, -glyphH / 2f);
                canvas.scale(playUnit, playUnit);
                canvas.drawPath(glyphPath, paint);
                canvas.restore();
                return;
            }
            if (t >= 1f) {
                canvas.save();
                canvas.translate(-frameW / 2f, -frameH / 2f);
                canvas.scale(pauseUnit, pauseUnit);
                canvas.drawPath(altPath, paint);
                canvas.restore();
                return;
            }
            // The play triangle's top offset inside the frame (TransportGlyphs' playTop): the
            // frame's top-left sits at (-frameW/2, -frameH/2), and the triangle is centred in it.
            float playTop = (designH * pauseUnit - designH * playUnit) / 2f;
            // The triangle split down the middle, each half as four corners (top left, top right,
            // bottom right, bottom left); the left half reaches a little past the middle so the
            // two overlap and no seam shows while they move (TransportGlyphs.kt:134-142).
            float[] play = {
                    0.1f, 0f, 9.6f, 5.4f, 9.6f, 14.6f, 0.1f, 20f,
                    9f, 5.1f, 17.9f, 10f, 17.9f, 10f, 9f, 14.9f,
            };
            float[] pause = {
                    0f, 0f, 6.06f, 0f, 6.06f, 20f, 0f, 20f,
                    8.95f, 0f, 15f, 0f, 15f, 20f, 8.95f, 20f,
            };
            float corner = 1.6f * (playUnit + (pauseUnit - playUnit) * t);
            canvas.save();
            canvas.translate(-frameW / 2f, -frameH / 2f);
            // One effect per radius, rebuilt only when the morph moves it (allocation in the
            // draw path is a bug).
            if (cornerEffect == null || cornerEffectAt != corner) {
                cornerEffect = new CornerPathEffect(corner);
                cornerEffectAt = corner;
            }
            paint.setPathEffect(cornerEffect);
            for (int half = 0; half < 2; half++) {
                workPath.rewind();
                for (int c = 0; c < 4; c++) {
                    float px = play[half * 8 + c * 2] * playUnit;
                    float py = playTop + play[half * 8 + c * 2 + 1] * playUnit;
                    float bx = pause[half * 8 + c * 2] * pauseUnit;
                    float by = pause[half * 8 + c * 2 + 1] * pauseUnit;
                    float x = px + (bx - px) * t;
                    float y = py + (by - py) * t;
                    if (c == 0) {
                        workPath.moveTo(x, y);
                    } else {
                        workPath.lineTo(x, y);
                    }
                }
                workPath.close();
                canvas.drawPath(workPath, paint);
            }
            paint.setPathEffect(null);
            canvas.restore();
        }

        private CornerPathEffect cornerEffect;
        private float cornerEffectAt = -1f;

        /** The portrait row's repeat-one badge: a light "1" on the tint circle - the FULL
         *  background (the reader's 2026-11-01 call, restoring the pre-1.12.197 pair), while
         *  the glyphs' active carrier stays the semi-transparent disc. The circle sits fully
         *  inside this button, so nothing overflows and nothing can clip. */
        private void drawBadge(Canvas canvas) {
            float r = glyphWidth * 0.2f;
            float cx = glyphWidth * 0.5f - r - dp(1);
            float cy = -boxHeight(glyphWidth) * 0.5f + r + dp(1);
            badgePaint.setColor(activeColor);
            badgePaint.setAlpha(0xE6);
            canvas.drawCircle(cx, cy, r, badgePaint);
            badgeTextPaint.setColor(0xFFFFFFFF);
            badgeTextPaint.setTextSize(r * 1.3f);
            badgeTextPaint.setTextAlign(Paint.Align.CENTER);
            badgeTextPaint.setFakeBoldText(true);
            float ty = cy + (badgeTextPaint.descent() - badgeTextPaint.ascent()) / 2f - badgeTextPaint.descent();
            canvas.drawText("1", cx, ty, badgeTextPaint);
        }
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }
}
