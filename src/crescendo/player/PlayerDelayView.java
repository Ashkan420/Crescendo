package crescendo.player;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.TextPaint;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import org.telegram.messenger.AndroidUtilities;

/**
 * The lyric delay block, as its own entry in the player's menu: the scope pair (every song or
 * this one), the drag bar, and the stepper boxes — SongDelays.kt's DelayControl with a bar the
 * settings SDK never had.
 *
 * <p>The two scopes never interfere: they are separate stores (the global delay and the playing
 * song's own) applied together as {@code position − global − song}. The chip only switches
 * which one the bar edits, and a write goes to exactly one of them — every step re-aims the
 * open panel live, without reloading its document.
 */
public class PlayerDelayView extends View {

    // SettingsPages.kt's own steps: the small nudge either side of the value, the big one outside.
    private static final int STEP_MS = 10;
    private static final int BIG_STEP_MS = 100;
    // How close to the centre the bar has to come before it reads as zero — the soft magnet of
    // the approved mockup, so a near-zero drag lands still.
    private static final int MAGNET_MS = 25;
    // The four fixed box labels; the middle one is the live value and is cached apart.
    private static final String[] BOX_LABELS = {"-100", "-10", null, "+10", "+100"};
    private static final int[] BOX_DELTAS = {-BIG_STEP_MS, -STEP_MS, 0, STEP_MS, BIG_STEP_MS};

    private final PlayerColors colors;
    private final RectF bounds = new RectF();

    // One final paint per role; nothing is created in onDraw.
    private final Paint railPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint boxStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint chipStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint valueTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);

    /** 0 edits every song's delay, 1 edits the playing song's own. */
    private int scope;
    private final int maxMs;
    private int globalMs;
    private int songMs;
    private final boolean songAvailable;
    /** The value box's label, rebuilt only when the value it stands for changes. */
    private String valueLabel;

    // The touch: a down in the track band starts a drag on the first move; anything else is a
    // tap resolved on up. The intercept is released on both UP and CANCEL, always.
    private boolean maybeDrag;
    private boolean dragging;

    public PlayerDelayView(Context context, PlayerColors colors) {
        super(context);
        this.colors = colors;
        this.maxMs = PlayerHook.maxLyricsDelay();
        this.globalMs = PlayerHook.getLyricsDelay();
        this.songMs = PlayerHook.getSongLyricsDelay();
        this.songAvailable = PlayerHook.currentSongKey() != null;
        this.valueLabel = PlayerStrings.signedMs(globalMs);
        setClickable(true);

        textPaint.setTextSize(dp(13));
        valueTextPaint.setTextSize(dp(13));
        valueTextPaint.setTypeface(AndroidUtilities.bold());
        boxStroke.setStyle(Paint.Style.STROKE);
        boxStroke.setStrokeWidth(dp(1));
        chipStroke.setStyle(Paint.Style.STROKE);
        chipStroke.setStrokeWidth(dp(1));
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(dp(2));
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        // Wide enough that the value box holds "-5000 ms" without squeezing its neighbours —
        // the reader asked for the whole menu a little bigger after the first look.
        setMeasuredDimension(dp(280), dp(150));
    }

    /** The value the bar edits right now: this scope's own store, never the other one's. */
    private int value() {
        return scope == 1 ? songMs : globalMs;
    }

    private void applyValue(int v, boolean fromDrag) {
        int clamped = Math.max(-maxMs, Math.min(maxMs, v));
        if (fromDrag && Math.abs(clamped) < MAGNET_MS) {
            clamped = 0;
        }
        if (clamped == value()) {
            return;
        }
        if (scope == 1) {
            songMs = clamped;
            PlayerHook.setSongLyricsDelay(clamped);
        } else {
            globalMs = clamped;
            PlayerHook.setLyricsDelay(clamped);
        }
        valueLabel = PlayerStrings.signedMs(clamped);
        invalidate();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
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
                if (dragging) {
                    dragging = false;
                    maybeDrag = false;
                    return true;
                }
                maybeDrag = false;
                handleTap(e.getX(), e.getY());
                return true;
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
        return y >= chipTop + chipHeight + dp(5) && y < stepTop - dp(5);
    }

    /** Sets the value from a finger x: full deflection is ±max, snapped to the 10 ms step. */
    private void updateFromX(float x) {
        float rail = getWidth() - 2 * pad;
        float half = Math.max(0f, Math.min(1f, (x - pad) / rail));
        int raw = Math.round((half * 2f - 1f) * maxMs / (float) STEP_MS) * STEP_MS;
        applyValue(raw, true);
    }

    private void handleTap(float x, float y) {
        int w = getWidth();
        // The scope chips: two halves of the content width. This song does nothing while no
        // song is playing — its store belongs to the track that is not there. Switching scope
        // reloads the label too: the bar reads the store live, and the box must follow it or
        // the two disagree, which is what the reader caught.
        if (y >= chipTop && y <= chipTop + chipHeight) {
            int chipW = (w - 2 * pad - dp(8)) / 2;
            if (x >= pad && x <= pad + chipW) {
                if (scope != 0) {
                    scope = 0;
                    valueLabel = PlayerStrings.signedMs(value());
                    invalidate();
                }
            } else if (x >= pad + chipW + dp(8) && x <= w - pad && songAvailable && scope != 1) {
                scope = 1;
                valueLabel = PlayerStrings.signedMs(value());
                invalidate();
            }
            return;
        }
        // The stepper boxes across the content width; the value in the middle resets.
        if (y >= stepTop && y <= stepTop + stepHeight) {
            for (int i = 0; i < 5; i++) {
                if (x >= boxLeft(i) && x <= boxLeft(i) + boxWidth(i)) {
                    if (i == 2) {
                        applyValue(0, false);
                    } else {
                        applyValue(value() + BOX_DELTAS[i], false);
                    }
                    tick();
                    return;
                }
            }
        }
    }

    private void tick() {
        try {
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        } catch (Throwable ignored) {
        }
    }

    // Laid-out geometry as fixed dp offsets: chips 12..44, the 28 dp track band 55..83 with
    // its 4 dp rail centred at 69, the boxes 94..136 — 150 dp tall in all.
    private int pad = dp(16);
    private final int chipTop = dp(12);
    private final int chipHeight = dp(32);
    private final int railTop = dp(67);
    private final int stepTop = dp(94);
    private final int stepHeight = dp(42);

    /** The value box is the widest of the five: "-5000 ms" has to fit without shrinking. */
    private static float boxWidth(int index) {
        return index == 2 ? dp(64) : dp(40);
    }

    private static float boxLeft(int index) {
        float left = dp(16);
        for (int i = 0; i < index; i++) {
            left += boxWidth(i) + dp(6);
        }
        return left;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int content = w - 2 * pad;

        // The scope pair.
        int chipW = (content - dp(8)) / 2;
        drawChip(canvas, pad, chipTop, chipW, chipHeight, 0);
        drawChip(canvas, pad + chipW + dp(8), chipTop, chipW, chipHeight, 1);

        // The drag bar: the rail, the fill from the centre out to the thumb, and the thumb.
        float centre = pad + content / 2f;
        float frac = value() / (float) maxMs;
        railPaint.setColor(colors.divider);
        bounds.set(pad, railTop, pad + content, railTop + dp(4));
        canvas.drawRoundRect(bounds, dp(2), dp(2), railPaint);
        fillPaint.setColor(colors.accent);
        float edge = centre + frac * content / 2f;
        bounds.set(Math.min(centre, edge), railTop, Math.max(centre, edge), railTop + dp(4));
        canvas.drawRoundRect(bounds, dp(2), dp(2), fillPaint);
        float thumbX = centre + frac * (content / 2f - dp(12));
        thumbPaint.setColor(colors.onAccent);
        ringPaint.setColor(colors.accent);
        canvas.drawCircle(thumbX, railTop + dp(2), dp(10), ringPaint);
        canvas.drawCircle(thumbX, railTop + dp(2), dp(8.5f), thumbPaint);

        // The stepper boxes, the value one bold and widest in the middle.
        for (int i = 0; i < 5; i++) {
            float left = boxLeft(i);
            float width = boxWidth(i);
            boxStroke.setColor(colors.divider);
            bounds.set(left, stepTop, left + width, stepTop + stepHeight);
            canvas.drawRoundRect(bounds, dp(9), dp(9), boxStroke);
            boolean isValue = i == 2;
            String label = isValue ? valueLabel : BOX_LABELS[i];
            TextPaint p = isValue ? valueTextPaint : textPaint;
            p.setColor(isValue ? colors.text : colors.textSecondary);
            float textY = stepTop + stepHeight / 2f - (p.ascent() + p.descent()) / 2f;
            canvas.drawText(label, left + width / 2f - p.measureText(label) / 2f, textY, p);
        }
    }

    private void drawChip(Canvas canvas, int left, int top, int width, int height, int which) {
        bounds.set(left, top, left + width, top + height);
        boolean active = scope == which;
        // While nothing plays, this song's chip dims and says why, and it takes no taps.
        boolean dead = which == 1 && !songAvailable;
        if (active && !dead) {
            fillPaint.setColor(colors.tonal);
            canvas.drawRoundRect(bounds, height / 2f, height / 2f, fillPaint);
        } else {
            chipStroke.setColor(colors.divider);
            canvas.drawRoundRect(bounds, height / 2f, height / 2f, chipStroke);
        }
        String label = dead ? PlayerStrings.get("delay_nothing_playing")
                : PlayerStrings.get(which == 0 ? "delay_scope_every" : "delay_scope_song");
        if (dead) {
            textPaint.setTextSize(dp(11));
        }
        textPaint.setColor(dead ? colors.textSecondary
                : active ? colors.onTonal : colors.textSecondary);
        if (dead) {
            textPaint.setAlpha(0x99);
        }
        float textY = top + height / 2f - (textPaint.ascent() + textPaint.descent()) / 2f;
        canvas.drawText(label, left + width / 2f - textPaint.measureText(label) / 2f, textY, textPaint);
        if (dead) {
            textPaint.setTextSize(dp(13));
            textPaint.setAlpha(0xFF);
        }
    }
}
