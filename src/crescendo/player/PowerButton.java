package crescendo.player;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.TextPaint;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.View.MeasureSpec;

import androidx.core.graphics.ColorUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.Components.CubicBezierInterpolator;

import static org.telegram.messenger.AndroidUtilities.dp;

/**
 * The small On/Off pill with the status dot — the EQ sheet's power switch, extracted so the
 * karaoke popup can carry the same control. The state colours are fixed on purpose: on/off is
 * a state, not a palette entry.
 *
 * <p>The no-argument-state constructor keeps the EQ sheet's wiring (it reads the stored config
 * and the eq strings); the full one lets a caller own the state, which is what the per-song
 * karaoke flag needs — it is never a stored pref.
 */
final class PowerButton extends View {

    /** Status colors, fixed on purpose: on/off is a state, not a palette entry. */
    private static final int DOT_OFF = 0xffef5350;
    private static final int DOT_ON = 0xff66bb6a;

    private final PlayerColors colors;
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final RectF bounds = new RectF();

    private final String onText;
    private final String offText;

    /** Whether the state dot draws; the karaoke popup's Lite pill runs without one. */
    private final boolean dot;

    private Listener listener;
    private boolean on;
    private float progress;
    private ValueAnimator animator;
    private String text;

    interface Listener {
        void onPowerChanged(boolean on);
    }

    /** The EQ sheet's shape: the state is the stored config, the labels are the eq strings. */
    PowerButton(Context context, PlayerColors colors) {
        this(context, colors, PlayerConfig.isEqEnabled(),
                PlayerStrings.get("eq_on"), PlayerStrings.get("eq_off"));
    }

    PowerButton(Context context, PlayerColors colors, boolean initial, String onText, String offText) {
        this(context, colors, initial, onText, offText, true);
    }

    /**
     * The full constructor. {@code dot} false is the Lite pill's shape: the same pill, the same
     * colour turn for on and off, but no circle — the state reads from the background alone.
     */
    PowerButton(Context context, PlayerColors colors, boolean initial, String onText, String offText,
            boolean dot) {
        super(context);
        this.colors = colors;
        this.on = initial;
        this.progress = on ? 1f : 0f;
        this.onText = onText;
        this.offText = offText;
        this.text = on ? onText : offText;
        this.dot = dot;

        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(dp(1));
        textPaint.setTextSize(dp(13));
        textPaint.setTypeface(AndroidUtilities.bold());

        setOnClickListener(v -> {
            setOn(!on);
            try {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            } catch (Throwable ignored) {
            }
        });
    }

    void setListener(Listener listener) {
        this.listener = listener;
    }

    void setOn(boolean next) {
        if (next == on) {
            return;
        }
        on = next;
        text = next ? onText : offText;
        if (listener != null) {
            listener.onPowerChanged(next);
        }
        if (animator != null) {
            animator.cancel();
        }
        animator = ValueAnimator.ofFloat(progress, next ? 1f : 0f);
        animator.setDuration(220);
        animator.setInterpolator(CubicBezierInterpolator.DEFAULT);
        animator.addUpdateListener(a -> {
            progress = (float) a.getAnimatedValue();
            invalidate();
        });
        animator.start();
    }

    /** The pill's current state, without firing the listener — for the mono force-off. */
    boolean isOn() {
        return on;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = (int) (dp(14) * 2 + (dot ? dp(8) + dp(6) : 0) + textPaint.measureText(text));
        // An EXACTLY spec wins (the karaoke popup's three equal 80 dp pills — unequal pill
        // widths put the popup-centred On/Off right of the gap's centre); wrap parents keep
        // the content width with the 76 dp floor.
        setMeasuredDimension(MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY
                ? MeasureSpec.getSize(widthMeasureSpec) : Math.max(w, dp(76)), dp(32));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float h = getHeight();
        bounds.set(dp(1), dp(1), w - dp(1), h - dp(1));
        float r = bounds.height() / 2f;

        bgPaint.setColor(ColorUtils.blendARGB(Color.TRANSPARENT, colors.tonal, progress));
        canvas.drawRoundRect(bounds, r, r, bgPaint);

        strokePaint.setColor(ColorUtils.blendARGB(colors.divider, Color.TRANSPARENT, progress));
        canvas.drawRoundRect(bounds, r, r, strokePaint);

        textPaint.setColor(ColorUtils.blendARGB(colors.textSecondary, colors.onTonal, progress));

        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float textY = (h - fm.bottom - fm.top) / 2f;
        if (dot) {
            dotPaint.setColor(ColorUtils.blendARGB(DOT_OFF, DOT_ON, progress));
            float dotR = dp(4);
            float group = dp(8) + dp(6) + textPaint.measureText(text);
            float x = (w - group) / 2f;
            canvas.drawCircle(x + dotR, h / 2f, dotR, dotPaint);
            canvas.drawText(text, x + dp(8) + dp(6), textY, textPaint);
        } else {
            // The no-dot pill centres its label — the default left align would start it at the
            // middle and read as shoved right.
            textPaint.setTextAlign(Paint.Align.CENTER);
            canvas.drawText(text, w / 2f, textY, textPaint);
            textPaint.setTextAlign(Paint.Align.LEFT);
        }
    }
}
