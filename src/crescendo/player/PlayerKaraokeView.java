package crescendo.player;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.TextPaint;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.View.MeasureSpec;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.LayoutHelper;

import static org.telegram.messenger.AndroidUtilities.dp;

/**
 * The karaoke popup, as its own entry in the player's menu beside the equalizer: three pills
 * across the top — the Lite pill on the left (this song's filter shape — the gentler two-pole
 * crossover), the On/Off pill in the middle (the EQ's power switch shape, per-song instead of
 * stored), and the Advanced pill on the right (Phase 91, the reader's design: the cutoff row's
 * whole existence) — then the strength bar in the lyric-delay slider's style with the number
 * under it (0 on the left, 100 full vocal removal on the right), then — only when Advanced is
 * on — the cutoff row: the frequency map and its control are one surface, the 24 bars as the
 * rail's texture, the thumb the cutoff marker, the tint right of it the removal band, the bold
 * Hz value under it; and, on a mono track, the small dim note explaining why the switch is
 * dead. Every write goes to the per-song statics through {@link PlayerHook}; nothing here
 * touches a stored config.
 *
 * <p>Advanced carries the session (it survives track binds — an untouched advanced slider is
 * audibly identical to the presets, which is why the reader let it carry) but toggling it
 * resets both shapes' cutoffs to the defaults: an off→on is a fresh tune, and off is the
 * shipped presets exactly. The row hides when Advanced is off, and the popup expands and
 * shrinks around the toggle — the row slides out under the shrinking window. Phase 96 gave
 * the mono note the same idiom and retired the reserved footer: the popup ends flush with
 * the bars, one uniform 6 dp gap separates every row, and the note expands in below the last
 * row only when the open stream turns out mono (the same 220 ms curve; it appears instantly
 * when the popup opens on an already-mono track). Switching on always starts at 100: a fresh
 * activation is a full removal first, and the slider adjusts from there. The mono state
 * arrives with the open stream, so until it does the popup assumes capable; when it lands,
 * the switch animates off, the controls grey (their 180 ms idiom) and the note expands in.
 */
public class PlayerKaraokeView extends FrameLayout {

    private final PlayerColors colors;
    private final PowerButton litePill;
    private final PowerButton pill;
    private final PowerButton advancedPill;
    private final KaraokeBar bar;
    private final CutoffBar cutoff;
    private final TextView note;

    /** The popup's own copy of the Advanced state, 0..1 — the expand/shrink animation drives it. */
    private float advancedProgress;

    /** The running expand/shrink, cancelled and restarted if the pill flips mid flight. */
    private ValueAnimator advancedAnim;

    /** The mono note's own progress, 0..1 — Phase 96's expand drives it like the Advanced one. */
    private float noteProgress;

    /** The running note expand/collapse, cancelled and restarted if mono flips mid flight. */
    private ValueAnimator noteAnim;

    /** Set while the popup is on screen; the processor's configure reports mono through it. */
    private boolean monoBlocked;

    public PlayerKaraokeView(Context context, PlayerColors colors) {
        super(context);
        this.colors = colors;

        // The Lite pill rides the row's left edge — the same pill without the circle: its
        // state reads from the background colour alone. All per-song; nothing here touches
        // a stored config.
        litePill = new PowerButton(context, colors, PlayerHook.isKaraokeLite(),
                PlayerStrings.get("karaoke_lite"), PlayerStrings.get("karaoke_lite"), false);
        // Three equal 80 dp pills, 8 dp apart (12+80+8+80+8+80+12 = 280): unequal widths put
        // the popup-centred On/Off right of the gap's centre — the reader's first walk note.
        litePill.setListener(this::applyLite);
        addView(litePill, LayoutHelper.createFrame(80, 32, Gravity.TOP, 12, 12, 0, 0));

        pill = new PowerButton(context, colors, PlayerHook.isKaraokeOn(),
                PlayerStrings.get("karaoke_on"), PlayerStrings.get("karaoke_off"));
        pill.setListener(this::applySwitch);
        // Phase 91 moved the On/Off pill to the middle: Lite left, Advanced right.
        addView(pill, LayoutHelper.createFrame(80, 32, Gravity.TOP | Gravity.CENTER_HORIZONTAL, 0, 12, 0, 0));

        // Advanced rides the right edge in Lite's shape — a state pill, no dot. It is the
        // cutoff row's whole existence: off, the presets' defaults rule and the row is not
        // there; on, the cutoff is a live control starting from the defaults.
        advancedPill = new PowerButton(context, colors, PlayerHook.isKaraokeAdvanced(),
                PlayerStrings.get("karaoke_advanced"), PlayerStrings.get("karaoke_advanced"), false);
        advancedPill.setListener(this::applyAdvanced);
        addView(advancedPill, LayoutHelper.createFrame(80, 32, Gravity.TOP | Gravity.END, 0, 12, 12, 0));

        bar = new KaraokeBar(context, colors);
        addView(bar, LayoutHelper.createFrame(-1, 64, Gravity.TOP, 0, 50, 0, 0));

        // The cutoff row (82b) slots under the strength bar, the same 64 dp rhythm (~30 dp bar
        // field + ~30 dp label zone) with the uniform 6 dp gap (Phase 96). Advanced off, it
        // lives translated below the window: the popup measures its collapsed height and the
        // window clips the row away — the expand and shrink is this translation plus the
        // measured height.
        cutoff = new CutoffBar(context, colors);
        addView(cutoff, LayoutHelper.createFrame(-1, 64, Gravity.TOP, 0, 120, 0, 0));

        // The mono note rides the same idiom as the cutoff row (Phase 96, the reader's ask):
        // no reserved footer any more — the popup ends flush with the bars, and the note
        // expands in below the last row only when the open stream turns out mono. Its top
        // follows the Advanced progress (it slots under the last row), its height is a fixed
        // 16 dp so the animation's numbers are known, and alpha + a short rise carry the
        // reveal while the window grows.
        advancedProgress = PlayerHook.isKaraokeAdvanced() ? 1f : 0f;
        noteProgress = PlayerHook.karaokeMono() ? 1f : 0f;
        note = new TextView(context);
        note.setText(PlayerStrings.get("karaoke_stereo"));
        note.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11);
        note.setGravity(Gravity.CENTER);
        note.setTextColor((colors.textSecondary & 0x00ffffff) | 0x8c000000);
        addView(note, LayoutHelper.createFrame(-1, 16, Gravity.TOP, 12,
                120 + 64 * advancedProgress, 12, 0));
        note.setAlpha(noteProgress);
        note.setTranslationY(dp(6) * (1f - noteProgress));

        cutoff.setTranslationY(dp(64) * (1f - advancedProgress));
        applyMonoState(PlayerHook.karaokeMono(), false);
        bar.setEnabled(PlayerHook.isKaraokeOn() && !monoBlocked);
        cutoff.setEnabled(PlayerHook.isKaraokeAdvanced() && PlayerHook.isKaraokeOn() && !monoBlocked);
    }

    /**
     * The delay view sets its own measured size and so must this popup: a wrap-content
     * FrameLayout measures from whatever the children agree on, and the first cut's floating
     * measurement made the window clip the bar's number and sit on the wrong side of the
     * screen. The size goes through super with EXACTLY specs — FrameLayout's own measure is
     * what sizes the children; a bare setMeasuredDimension left them all at 0×0 and drew an
     * empty window. The height is content-driven now (Phase 96): the bars' rhythm ends at
     * 114, the cutoff row adds 70 (its 6 gap + 64) and the mono note 34 (its 6 gap + 16 +
     * the 12 bottom margin) — each riding its own 0..1 progress, so the window sits flush
     * with whatever is on show and expands only when something needs the room.
     */
    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        super.onMeasure(MeasureSpec.makeMeasureSpec(dp(280), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(dp(114) + Math.round(dp(70) * advancedProgress)
                        + Math.round(dp(34) * noteProgress), MeasureSpec.EXACTLY));
    }

    /** The pill's listener: the per-song statics and the processor target move together. */
    private void applySwitch(boolean on) {
        if (monoBlocked && on) {
            // A mono track's switch is dead; this should not be reachable, but the state
            // stays off if it ever is.
            pill.setOn(false);
            return;
        }
        // Activation resumes the strength the slider last set — the reader's call after the
        // first walk ("once set to on it resets to 100 again" read as a bug). A fresh song
        // still starts at 100, because the per-bind clear resets the stored strength.
        int strength = PlayerHook.karaokeStrength();
        PlayerHook.setKaraokeEnabled(on, strength);
        if (on) {
            bar.setStrength(strength);
        }
        bar.setEnabled(on && !monoBlocked);
        cutoff.setEnabled(PlayerHook.isKaraokeAdvanced() && on && !monoBlocked);
    }

    /**
     * The Lite pill: this song's filter shape, per-song like the switch itself. The flip also
     * restores the flipped shape's own cutoff (82a's per-mode memory), so the marker rides it —
     * the hook wrote the processor target, this re-reads the value for the bar.
     */
    private void applyLite(boolean lite) {
        PlayerHook.setKaraokeLite(lite);
        cutoff.setLowHz(PlayerHook.karaokeLowHz());
    }

    /**
     * The Advanced pill (Phase 91): the hook resets both shapes' cutoffs to the defaults — a
     * fresh tune every time it turns on, the shipped presets exactly when it is off — and this
     * expands or shrinks the popup around the cutoff row. The row slides out under the
     * shrinking window rather than vanishing: the bar's own grey idiom stays untouched.
     */
    private void applyAdvanced(boolean next) {
        PlayerHook.setKaraokeAdvanced(next);
        cutoff.setEnabled(next && PlayerHook.isKaraokeOn() && !monoBlocked);
        if (advancedAnim != null) {
            advancedAnim.cancel();
        }
        advancedAnim = ValueAnimator.ofFloat(advancedProgress, next ? 1f : 0f);
        advancedAnim.setDuration(220);
        advancedAnim.setInterpolator(CubicBezierInterpolator.DEFAULT);
        advancedAnim.addUpdateListener(a -> {
            advancedProgress = (float) a.getAnimatedValue();
            applyAdvancedProgress();
        });
        advancedAnim.start();
    }

    /**
     * One animation frame: the cutoff row's translation carries it below the window as the
     * measured height shrinks, the note's slot travels between its collapsed y (120) and its
     * expanded one (190), and {@link #onMeasure} picks the new height up through requestLayout.
     */
    private void applyAdvancedProgress() {
        cutoff.setTranslationY(dp(64) * (1f - advancedProgress));
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) note.getLayoutParams();
        lp.topMargin = dp(120) + Math.round(dp(64) * advancedProgress);
        note.setLayoutParams(lp);
        requestLayout();
    }

    /**
     * The mono arrival: switch off, the controls greyed, and the note expands in under the
     * last row — the Phase 91 expand idiom (220 ms, the same curve) driving the popup's
     * height while the note fades and rises the last few dp. The greys keep their own 180.
     */
    private void applyMonoState(boolean mono, boolean animate) {
        monoBlocked = mono;
        if (noteAnim != null) {
            noteAnim.cancel();
        }
        if (animate) {
            noteAnim = ValueAnimator.ofFloat(noteProgress, mono ? 1f : 0f);
            noteAnim.setDuration(220);
            noteAnim.setInterpolator(CubicBezierInterpolator.DEFAULT);
            noteAnim.addUpdateListener(a -> {
                noteProgress = (float) a.getAnimatedValue();
                applyNoteProgress();
            });
            noteAnim.start();
        } else {
            noteProgress = mono ? 1f : 0f;
            applyNoteProgress();
        }
        if (mono) {
            if (pill.isOn()) {
                // The effect does nothing on a mono track (the processor passes it through),
                // so the state follows what the ears hear: off.
                pill.setOn(false);
            }
            pill.setEnabled(false);
            litePill.setEnabled(false);
            advancedPill.setEnabled(false);
            bar.setEnabled(false);
            cutoff.setEnabled(false);
            pill.animate().alpha(0.35f).setDuration(animate ? 180 : 0).start();
            litePill.animate().alpha(0.35f).setDuration(animate ? 180 : 0).start();
            advancedPill.animate().alpha(0.35f).setDuration(animate ? 180 : 0).start();
            bar.animate().alpha(0.35f).setDuration(animate ? 180 : 0).start();
            cutoff.animate().alpha(0.35f).setDuration(animate ? 180 : 0).start();
        } else {
            boolean on = PlayerHook.isKaraokeOn();
            pill.setEnabled(true);
            litePill.setEnabled(true);
            advancedPill.setEnabled(true);
            bar.setEnabled(on);
            cutoff.setEnabled(PlayerHook.isKaraokeAdvanced() && on);
            pill.animate().alpha(1f).setDuration(animate ? 180 : 0).start();
            litePill.animate().alpha(1f).setDuration(animate ? 180 : 0).start();
            advancedPill.animate().alpha(1f).setDuration(animate ? 180 : 0).start();
            bar.animate().alpha(on ? 1f : 0.35f).setDuration(animate ? 180 : 0).start();
            cutoff.animate().alpha(on ? 1f : 0.35f).setDuration(animate ? 180 : 0).start();
        }
    }

    /** One note animation frame: fade + a short rise, and the measured height follows. */
    private void applyNoteProgress() {
        note.setAlpha(noteProgress);
        note.setTranslationY(dp(6) * (1f - noteProgress));
        requestLayout();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        KaraokeController.setMonoListener(() -> applyMonoState(true, true));
    }

    @Override
    protected void onDetachedFromWindow() {
        KaraokeController.setMonoListener(null);
        super.onDetachedFromWindow();
    }

    /**
     * The strength bar: the delay view's drag bar, left-anchored — the rail, the fill from the
     * left edge out to the thumb, and the thumb — with the bold number under it. Touch is the
     * delay's shape: a down in the band arms a drag resolved on move, taps outside do nothing.
     */
    private static final class KaraokeBar extends View {

        private final PlayerColors colors;
        private final RectF bounds = new RectF();

        private final Paint railPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint valueTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);

        /** The value label, rebuilt only when the strength it stands for changes. */
        private String valueLabel;

        KaraokeBar(Context context, PlayerColors colors) {
            super(context);
            this.colors = colors;
            valueLabel = label(PlayerHook.karaokeStrength());

            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(dp(2));
            valueTextPaint.setTextSize(dp(13));
            valueTextPaint.setTypeface(AndroidUtilities.bold());
            valueTextPaint.setTextAlign(Paint.Align.CENTER);
        }

        void setStrength(int strength) {
            valueLabel = label(strength);
            invalidate();
        }

        @Override
        public void setEnabled(boolean enabled) {
            super.setEnabled(enabled);
            setAlpha(enabled ? 1f : 0.35f);
            valueLabel = label(PlayerHook.karaokeStrength());
            invalidate();
        }

        private static String label(int strength) {
            return strength + "%";
        }

        private int value() {
            return PlayerHook.karaokeStrength();
        }

        private void applyValue(int v) {
            int clamped = Math.max(0, Math.min(100, v));
            if (clamped == value()) {
                return;
            }
            PlayerHook.setKaraokeStrength(clamped);
            valueLabel = label(clamped);
            invalidate();
        }

        private boolean maybeDrag;
        private boolean dragging;

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (!isEnabled()) {
                return false;
            }
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    maybeDrag = inTrackBand(e.getY());
                    dragging = false;
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (maybeDrag) {
                        dragging = true;
                        int before = value();
                        updateFromX(e.getX());
                        if (value() != before) {
                            tick();
                        }
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    releaseIntercept();
                    dragging = false;
                    maybeDrag = false;
                    return dragging;
                case MotionEvent.ACTION_CANCEL:
                    releaseIntercept();
                    dragging = false;
                    maybeDrag = false;
                    return true;
            }
            return super.onTouchEvent(e);
        }

        private void releaseIntercept() {
            if (getParent() != null) {
                getParent().requestDisallowInterceptTouchEvent(false);
            }
        }

        private boolean inTrackBand(float y) {
            return y >= railTop - dp(12) && y < railTop + dp(18);
        }

        /** Sets the strength from a finger x: full deflection is 0..100. */
        private void updateFromX(float x) {
            float rail = getWidth() - 2 * pad;
            float frac = Math.max(0f, Math.min(1f, (x - pad) / rail));
            applyValue(Math.round(frac * 100f));
        }

        private void tick() {
            try {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            } catch (Throwable ignored) {
            }
        }

        // The rail sits 14 dp into this 64 dp block, the number 30 dp below the rail — the
        // delay view's bar rhythm with the boxes traded for the live number. The block is tall
        // enough that the number's descenders stay inside its own bounds: a first cut drew the
        // baseline past the block's bottom edge and the popup clipped it.
        private final int pad = dp(16);
        private final int railTop = dp(14);

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int content = w - 2 * pad;
            float frac = value() / 100f;

            // The rail, the fill from the left edge out to the thumb (0 left, 100 right), the thumb.
            railPaint.setColor(colors.divider);
            bounds.set(pad, railTop, pad + content, railTop + dp(4));
            canvas.drawRoundRect(bounds, dp(2), dp(2), railPaint);
            fillPaint.setColor(colors.accent);
            float thumbX = pad + dp(12) + frac * (content - dp(24));
            bounds.set(pad, railTop, thumbX, railTop + dp(4));
            canvas.drawRoundRect(bounds, dp(2), dp(2), fillPaint);
            thumbPaint.setColor(colors.onAccent);
            ringPaint.setColor(colors.accent);
            float thumbY = railTop + dp(2);
            canvas.drawCircle(thumbX, thumbY, dp(10), ringPaint);
            canvas.drawCircle(thumbX, thumbY, dp(8.5f), thumbPaint);

            // The number under the bar: the removal amount, bold like the delay's value box.
            valueTextPaint.setColor(colors.text);
            float textY = railTop + dp(30) - (valueTextPaint.ascent() + valueTextPaint.descent()) / 2f;
            canvas.drawText(valueLabel, w / 2f, textY, valueTextPaint);
        }
    }

    /**
     * The cutoff bar (82b, re-axled by Phase 91): the frequency map and the control are one
     * surface. The 24 bars ARE the rail's texture, the drag thumb IS the cutoff marker, the
     * tint right of it is the removal band, and the bold "120 Hz" under the rail is the
     * strength bar's number idiom — zero extra height over the plain slider 82a needed.
     *
     * <p>The axis is the control range itself — 60–400 Hz, log, across the full rail. Phase 82
     * drew the bars at their true frequency positions on a 20 Hz–20 kHz window, which left
     * only the left stretch of the rail draggable (60 Hz ~16%, 400 Hz ~43% across) and read as
     * dead to the reader; Phase 91 traded the frequency-true positions for a full-width
     * control. The bars are now an evenly spaced decorative texture claiming no frequency
     * positions — the information is the region tint + marker + label, exactly as 82b planned
     * (the bars must never read as live audio: fixed decorative heights, karaoke on/off
     * changes nothing, intensity is not encoded anywhere). The wash still runs from the marker
     * to the plot's right edge, and that is the other half of the truth: the removal band
     * reaches Nyquist, so the drawing must never imply 400 Hz is the top of the targeted band.
     * The tint is drawn as regions BETWEEN boundaries — one boundary today (the marker);
     * the deferred high cutoff would add a second one and a parameter, not a redesign.
     *
     * <p>Drag writes round to 5 Hz — the strength bar's step density over the now full-width
     * rail — and every documented probe value (80/120/150/200/250) sits on that grid.
     *
     * <p>Nothing is allocated in {@link #onDraw} (AGENTS §8): the paints, the bar positions
     * and the cached label are fields; the positions are set once on size change.
     */
    private static final class CutoffBar extends View {

        /** The slider's axis is the control range itself: 60–400 Hz, log — 0.824 decades. */
        private static final float AXIS_LOG_SPAN =
                (float) (Math.log10(KaraokeProcessor.MAX_LOW_HZ / (double) KaraokeProcessor.MIN_LOW_HZ));

        /** The map's bars: evenly spaced decorative texture, fixed heights. */
        private static final int BAR_COUNT = 24;
        private static final float[] BAR_HEIGHTS = {
                0.55f, 0.63f, 0.70f, 0.76f, 0.80f, 0.83f, 0.84f, 0.82f,
                0.78f, 0.74f, 0.70f, 0.66f, 0.62f, 0.59f, 0.56f, 0.54f,
                0.52f, 0.50f, 0.48f, 0.47f, 0.45f, 0.44f, 0.43f, 0.42f,
        };

        private final PlayerColors colors;
        private final RectF bounds = new RectF();

        /** One paint per role, built in the constructor — nothing is created in onDraw. */
        private final Paint washPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint protectedPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint targetPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint valueTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);

        /** The bars' log positions across the rail, set once on size change. */
        private final float[] barX = new float[BAR_COUNT];

        /** The value label, rebuilt only when the cutoff it stands for changes. */
        private String valueLabel;

        private final int pad = dp(16);
        private final int railTop = dp(14);
        /** Half the bar width (6 dp) and half the tallest bar (26 dp) — the field's span. */
        private final float barHalf = dp(3);
        private final float maxHalf = dp(13);

        CutoffBar(Context context, PlayerColors colors) {
            super(context);
            this.colors = colors;
            valueLabel = label(PlayerHook.karaokeLowHz());

            washPaint.setColor((colors.accent & 0x00ffffff) | 0x24000000);
            protectedPaint.setColor(colors.divider);
            targetPaint.setColor((colors.accent & 0x00ffffff) | 0x80000000);
            thumbPaint.setColor(colors.onAccent);
            ringPaint.setColor(colors.accent);
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(dp(2));
            valueTextPaint.setTextSize(dp(13));
            valueTextPaint.setTypeface(AndroidUtilities.bold());
            valueTextPaint.setTextAlign(Paint.Align.CENTER);
        }

        /** An external cutoff write (the pill flip's mode restore): the marker rides it. */
        void setLowHz(int hz) {
            valueLabel = label(hz);
            invalidate();
        }

        @Override
        public void setEnabled(boolean enabled) {
            super.setEnabled(enabled);
            setAlpha(enabled ? 1f : 0.35f);
            valueLabel = label(PlayerHook.karaokeLowHz());
            invalidate();
        }

        private static String label(int hz) {
            return hz + " Hz";
        }

        private int value() {
            return PlayerHook.karaokeLowHz();
        }

        private void applyValue(int hz) {
            if (hz == value()) {
                return;
            }
            PlayerHook.setKaraokeLowHz(hz);
            valueLabel = label(hz);
            invalidate();
        }

        private boolean maybeDrag;
        private boolean dragging;

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (!isEnabled()) {
                return false;
            }
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    maybeDrag = inTrackBand(e.getY());
                    dragging = false;
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (maybeDrag) {
                        dragging = true;
                        int before = value();
                        updateFromX(e.getX());
                        if (value() != before) {
                            tick();
                        }
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    releaseIntercept();
                    dragging = false;
                    maybeDrag = false;
                    return dragging;
                case MotionEvent.ACTION_CANCEL:
                    releaseIntercept();
                    dragging = false;
                    maybeDrag = false;
                    return true;
            }
            return super.onTouchEvent(e);
        }

        private void releaseIntercept() {
            if (getParent() != null) {
                getParent().requestDisallowInterceptTouchEvent(false);
            }
        }

        private boolean inTrackBand(float y) {
            return y >= railTop - dp(12) && y < railTop + dp(18);
        }

        /**
         * Sets the cutoff from a finger x: the full rail IS the control range now (Phase 91),
         * so the thumb follows the finger everywhere — the value maps through the 60–400 log
         * axis, rounds to 5 Hz (the strength bar's step density) and clamps at the ends.
         */
        private void updateFromX(float x) {
            float rail = getWidth() - 2 * pad;
            float frac = Math.max(0f, Math.min(1f, (x - pad) / rail));
            double hz = KaraokeProcessor.MIN_LOW_HZ * Math.pow(10.0, frac * AXIS_LOG_SPAN);
            applyValue(Math.max(KaraokeProcessor.MIN_LOW_HZ,
                    Math.min(KaraokeProcessor.MAX_LOW_HZ, (int) Math.round(hz / 5.0) * 5)));
        }

        private void tick() {
            try {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            } catch (Throwable ignored) {
            }
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            float content = w - 2 * pad;
            for (int i = 0; i < BAR_COUNT; i++) {
                barX[i] = pad + (i + 0.5f) * content / BAR_COUNT;
            }
        }

        /** The cutoff's position across the rail, on the control axis's log scale. */
        private float fracOf(int hz) {
            return (float) ((Math.log10(hz) - Math.log10(KaraokeProcessor.MIN_LOW_HZ)) / AXIS_LOG_SPAN);
        }

        // The rail line sits where the strength bar's does (railTop + 2 = the thumb's centre);
        // the bars breathe around it, the Hz number 30 dp below — the same rhythm, the boxes
        // traded for the live value.
        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            float content = w - 2 * pad;
            float markerX = pad + fracOf(value()) * content;
            float cy = railTop + dp(2);

            // The removal band's wash, from the marker to the plot's right edge: the band
            // reaches Nyquist past the drawing, so the tint runs to the edge and never stops
            // at the last bar — the drawing must not imply 400 Hz is the band's top.
            bounds.set(markerX, cy - maxHalf - dp(2), pad + content + barHalf, cy + maxHalf + dp(2));
            canvas.drawRoundRect(bounds, dp(2), dp(2), washPaint);

            // The bars: left of the marker protected (below the cutoff), right of it the
            // removal target — regions between boundaries, one boundary today.
            for (int i = 0; i < BAR_COUNT; i++) {
                float half = maxHalf * BAR_HEIGHTS[i];
                bounds.set(barX[i] - barHalf, cy - half, barX[i] + barHalf, cy + half);
                canvas.drawRoundRect(bounds, dp(2), dp(2), barX[i] >= markerX ? targetPaint : protectedPaint);
            }

            // The thumb is the cutoff marker — the strength bar's thumb idiom.
            canvas.drawCircle(markerX, cy, dp(10), ringPaint);
            canvas.drawCircle(markerX, cy, dp(8.5f), thumbPaint);

            // The Hz value under the rail: which frequency the boundary sits on.
            valueTextPaint.setColor(colors.text);
            float textY = railTop + dp(30) - (valueTextPaint.ascent() + valueTextPaint.descent()) / 2f;
            canvas.drawText(valueLabel, w / 2f, textY, valueTextPaint);
        }
    }
}
