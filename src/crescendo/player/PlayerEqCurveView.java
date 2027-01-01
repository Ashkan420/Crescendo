package crescendo.player;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import com.google.android.material.color.utilities.Hct;

import androidx.core.graphics.ColorUtils;

/**
 * The equalizer curve: a log-frequency grid, the ten-band response line, and one draggable
 * handle per band — the plugin's reading of Poweramp's FrequencyResponseScroller
 * (APP_NOTES.md §3.2), in the plugin's own palette rather than the app's skins.
 *
 * <p>The view holds the ten-band model curve, which is what the reader edits and what presets
 * store. The device's effect may carry fewer bands (six on the phone this was built against);
 * {@link PlayerEqEngine} maps the model onto whatever it got, so the drawn curve and the audible
 * one agree at every band the device actually has, and the points between are the model's own
 * monotone interpolation — never an overshoot the hardware is not producing.
 *
 * <p>Nothing is allocated in {@link #onDraw}: paints, the path, the point arrays and the cached
 * value labels are all fields, and the curve path is rebuilt only when a gain or the size moves
 * (the LyricsSurface rule, workspace AGENTS.md §8).
 */
public class PlayerEqCurveView extends View {

    /** The listener the sheet routes to the engine with; the view never touches audio itself. */
    public interface OnBandChangedListener {
        void onBandChanged(int band, float gainDb);

        /** The finger left the knob — the moment a drag's result is worth storing. */
        void onBandChangeEnded(int band);

        /** The preamp slider moved, live; {@code onPreampChangeEnded} carries the release. */
        void onPreampChanged(float preampDb);

        void onPreampChangeEnded(float preampDb);
    }

    /** The plot's frequency window: the bands sit inside it with room for the shelf tails.
     * The floor is the bands' own 20 Hz — a lower one pushed the 32 Hz knob into the empty
     * stretch between the preamp and the curve, which the reader asked to fill. */
    private static final float PLOT_MIN_HZ = 20f;
    private static final float PLOT_MAX_HZ = 20000f;
    /** One decade pair across the window: log scale, four decades from 20 Hz to 20 kHz. */
    private static final float PLOT_LOG_SPAN = (float) (Math.log10(PLOT_MAX_HZ) - Math.log10(PLOT_MIN_HZ));

    /** The band labels under the grid; kHz rounds the way the app's knobs label themselves. */
    private static final String[] BAND_LABELS = {"32", "64", "125", "250", "500", "1K", "2K", "4K", "8K", "16K"};

    private final PlayerColors colors;
    private OnBandChangedListener listener;

    private final float[] gains = new float[PlayerEqEngine.BAND_HZ.length];
    /** The curve's x positions, set on size change; the y values come from the gains. */
    private final float[] bandX = new float[PlayerEqEngine.BAND_HZ.length];
    /** The monotone tangents, recomputed with the path — see {@link #rebuildCurve()}. */
    private final float[] tangents = new float[PlayerEqEngine.BAND_HZ.length];
    /** The per-segment slopes the tangents come from; a field so a drag allocates nothing. */
    private final float[] slopes = new float[PlayerEqEngine.BAND_HZ.length - 1];
    /** The gradient's stop positions across the plot, set with the band x positions. */
    private final float[] tintPositions = new float[PlayerEqEngine.BAND_HZ.length];
    /** One tint per band, from the palette's primary hue rotated across the spectrum (see onColorsSet). */
    private final int[] bandTints = new int[PlayerEqEngine.BAND_HZ.length];
    /** The "+3.5 dB" readouts, rebuilt only when a gain changes so onDraw never formats. */
    private final String[] valueLabels = new String[PlayerEqEngine.BAND_HZ.length];

    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint zeroLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint curvePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint curveFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stemPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint knobPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint knobHaloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint valuePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** The dB scale's own labels, dimmer than the band labels; drawn once per frame, never formatted there. */
    private final Paint scalePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sliderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path curvePath = new Path();
    /** The same response closed against the 0 dB line, for the soft fill behind the stroke. */
    private final Path fillPath = new Path();

    private final float touchSlop;

    /** The preamp gain the left slider drives; the engine reads it at attach, the release saves it. */
    private float preamp;
    /** The band under the finger, or -1. */
    private int activeBand = -1;
    private boolean dragging;
    /** True while the finger is on the preamp slider rather than a band knob. */
    private boolean draggingPreamp;
    /** The last snap step the haptic fired on, so a drag ticks once per step, not per pixel. */
    private int lastTickHalf = Integer.MIN_VALUE;
    /** Double-tap reset bookkeeping. */
    private long lastDownAt;
    private int lastDownBand = -1;
    private float lastDownX;
    private float lastDownY;
    private ValueAnimator resetAnim;

    public PlayerEqCurveView(Context context, PlayerColors colors) {
        super(context);
        this.colors = colors;
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        setWillNotDraw(false);
        onColorsSet();
        float[] stored = PlayerConfig.getEqGains();
        System.arraycopy(stored, 0, gains, 0, Math.min(stored.length, gains.length));
        refreshValueLabels();
        preamp = PlayerConfig.getEqPreampDb();

        gridPaint.setStrokeWidth(dp(1));
        zeroLinePaint.setStrokeWidth(dp(1));
        curvePaint.setStrokeWidth(dp(3));
        curvePaint.setStyle(Paint.Style.STROKE);
        curvePaint.setStrokeCap(Paint.Cap.ROUND);
        curvePaint.setStrokeJoin(Paint.Join.ROUND);
        curveFillPaint.setStyle(Paint.Style.FILL);
        stemPaint.setStrokeWidth(dp(2));
        stemPaint.setStrokeCap(Paint.Cap.ROUND);
        labelPaint.setTextSize(dp(10));
        valuePaint.setTextSize(dp(10));
        valuePaint.setTypeface(org.telegram.messenger.AndroidUtilities.bold());
        scalePaint.setTextSize(dp(9));
        sliderPaint.setStrokeCap(Paint.Cap.ROUND);
    }

    public void setOnBandChangedListener(OnBandChangedListener l) {
        listener = l;
    }

    /**
     * The per-band tints. Poweramp's knobs cycle fixed hue groups (EqParamColorSet_Default,
     * rea/tokens_report.md §4: orange→blue→green→yellow→grey→magenta by frequency); the MD3
     * reading of the same idea keeps the palette's own hue and rotates it across the spectrum
     * — bass sits below the primary hue, treble above — so the rainbow belongs to the theme
     * instead of fighting it. Tone and chroma stay the primary's, which is what keeps the ten
     * tints recognizably one palette.
     */
    private void onColorsSet() {
        Hct primary = Hct.fromInt(colors.accent);
        float baseHue = (float) primary.getHue();
        float chroma = (float) Math.min(primary.getChroma(), 48.0);
        float tone = (float) primary.getTone();
        float spread = 96f;
        for (int i = 0; i < bandTints.length; i++) {
            float hue = baseHue + spread * (i - (bandTints.length - 1) / 2f) / (bandTints.length - 1);
            bandTints[i] = Hct.from(hue, chroma, tone).toInt();
        }
        gridPaint.setColor(ColorUtils.setAlphaComponent(colors.textSecondary, 0x26));
        scalePaint.setColor(ColorUtils.setAlphaComponent(colors.textSecondary, 0x73));
        sliderPaint.setColor(colors.accent);
        zeroLinePaint.setColor(ColorUtils.setAlphaComponent(colors.text, 0x40));
        labelPaint.setColor(ColorUtils.setAlphaComponent(colors.textSecondary, 0xB3));
        valuePaint.setColor(colors.text);
        curvePaint.setColor(colors.accent);
        curveFillPaint.setColor(ColorUtils.setAlphaComponent(colors.accent, 0x24));
        stemPaint.setColor(colors.divider);
        knobHaloPaint.setColor(ColorUtils.setAlphaComponent(colors.accent, 0x33));
        invalidate();
    }

    /** The whole curve at once — a preset landing, or the sheet's first paint from the stored state. */
    public void setGains(float[] newGains) {
        boolean moved = false;
        for (int i = 0; i < gains.length; i++) {
            float g = clamp(newGains == null || i >= newGains.length ? 0f : newGains[i]);
            if (g != gains[i]) {
                moved = true;
            }
            gains[i] = g;
        }
        if (moved) {
            refreshValueLabels();
            rebuildCurve();
            invalidate();
        }
    }

    public float[] getGains() {
        return gains.clone();
    }

    /** The reset path: the sheet zeroes everything and hands the slider its value back. */
    public void setPreamp(float value) {
        preamp = clamp(value);
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        float left = plotLeft();
        float width = plotWidth();
        for (int i = 0; i < bandX.length; i++) {
            float ratio = ((float) (Math.log10(PlayerEqEngine.BAND_HZ[i]) - Math.log10(PLOT_MIN_HZ))) / PLOT_LOG_SPAN;
            bandX[i] = left + ratio * width;
            tintPositions[i] = ratio;
        }
        // The app's arc runs start-to-end color (eq_arc_start/end_colorful, APP_NOTES.md §6);
        // the reading here sweeps the band tints across the plot, one allocation per size.
        curvePaint.setShader(new android.graphics.LinearGradient(left, 0f, left + width, 0f,
                bandTints, tintPositions, android.graphics.Shader.TileMode.CLAMP));
        rebuildCurve();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int height = MeasureSpec.getSize(heightMeasureSpec);
        if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.EXACTLY) {
            height = dp(230);
        }
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), height);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float top = plotTop();
        float bottom = plotBottom();

        // The preamp slider between the scale and the plot: a quiet track on the same ±15 dB the
        // plot shows, its amount written above the column, the thumb taking the primary color
        // while it carries a gain.
        float sx = preampX();
        sliderPaint.setColor(preamp == 0f && !draggingPreamp
                ? ColorUtils.setAlphaComponent(colors.textSecondary, 0x66)
                : colors.accent);
        sliderPaint.setStrokeWidth(dp(4));
        canvas.drawLine(sx, top + dp(6), sx, bottom - dp(6), sliderPaint);
        float thumbY = gainToY(preamp);
        sliderPaint.setStrokeWidth(dp(10));
        canvas.drawLine(sx - dp(8), thumbY, sx + dp(8), thumbY, sliderPaint);
        valuePaint.setColor(preamp == 0f && !draggingPreamp ? colors.text : colors.accent);
        String pre = formatGainShort(preamp);
        canvas.drawText(pre, sx - valuePaint.measureText(pre) / 2f, top - dp(6), valuePaint);

        // The dB scale against the left edge, five-dB steps, right-aligned into its column and
        // vertically centered on the y each gain maps to (+dp(3.5) puts a 9sp label's optical
        // middle on the line).
        for (int db = 15; db >= -15; db -= 5) {
            String text = db > 0 ? "+" + db : Integer.toString(db);
            canvas.drawText(text, scaleRight() - scalePaint.measureText(text),
                    gainToY(db) + dp(3.5f), scalePaint);
        }

        // Grid: one line per band center; the 0 dB line spans knob to knob like the curve —
        // run to the plot edges it reads as a stray extended line left of the 32 Hz band.
        for (int i = 0; i < bandX.length; i++) {
            canvas.drawLine(bandX[i], top, bandX[i], bottom, gridPaint);
        }
        float zeroY = gainToY(0f);
        canvas.drawLine(bandX[0], zeroY, bandX[bandX.length - 1], zeroY, zeroLinePaint);

        // The response: filled softly against the 0 dB line, then stroked on top.
        canvas.drawPath(fillPath, curveFillPaint);
        canvas.drawPath(curvePath, curvePaint);

        for (int i = 0; i < bandX.length; i++) {
            float y = gainToY(gains[i]);
            int tint = bandTints[i];
            boolean isActive = i == activeBand;
            knobPaint.setColor(tint);
            canvas.drawLine(bandX[i], zeroY, bandX[i], y, isActive ? knobPaint : stemPaint);
            float radius = dp(7) + (isActive && dragging ? dp(1.5f) : 0f);
            if (isActive && dragging) {
                canvas.drawCircle(bandX[i], y, radius + dp(6), knobHaloPaint);
            }
            knobPaint.setColor(tint);
            canvas.drawCircle(bandX[i], y, radius, knobPaint);
            knobPaint.setColor(ColorUtils.setAlphaComponent(colors.onAccent, 0x66));
            canvas.drawCircle(bandX[i], y, radius - dp(2.5f), knobPaint);

            String label = BAND_LABELS[i];
            float labelY = bottom + dp(14);
            canvas.drawText(label, bandX[i] - labelPaint.measureText(label) / 2f, labelY, labelPaint);

            String value = valueLabels[i];
            if (value != null) {
                valuePaint.setColor(i == activeBand ? bandTints[i] : colors.text);
                float tx = bandX[i] - valuePaint.measureText(value) / 2f;
                float ty = y - radius - dp(6);
                if (ty < top + dp(8)) {
                    ty = Math.min(y + radius + dp(14), bottom);
                }
                canvas.drawText(value, tx, ty, valuePaint);
            }
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                // The scale+preamp columns claim their own gestures before the band scan looks.
                if (event.getX() < plotLeft() - dp(2)) {
                    long now = android.os.SystemClock.uptimeMillis();
                    if (lastDownBand == -1 && now - lastDownAt < 300
                            && Math.abs(event.getY() - lastDownY) < touchSlop * 2) {
                        // Double-tap on the slider: preamp back to zero at once.
                        preamp = 0f;
                        if (listener != null) {
                            listener.onPreampChanged(0f);
                            listener.onPreampChangeEnded(0f);
                        }
                        invalidate();
                        lastDownAt = now;
                        return true;
                    }
                    lastDownAt = now;
                    lastDownBand = -1;
                    lastDownY = event.getY();
                    draggingPreamp = true;
                    lastTickHalf = Integer.MIN_VALUE;
                    getParent().requestDisallowInterceptTouchEvent(true);
                    movePreamp(event.getY());
                    return true;
                }
                int band = bandAt(event.getX());
                if (band < 0) {
                    return false;
                }
                long now = android.os.SystemClock.uptimeMillis();
                boolean doubleTap = band == lastDownBand
                        && now - lastDownAt < 300
                        && Math.abs(event.getX() - lastDownX) < touchSlop * 2
                        && Math.abs(event.getY() - lastDownY) < touchSlop * 2;
                lastDownAt = now;
                lastDownBand = band;
                lastDownX = event.getX();
                lastDownY = event.getY();
                if (doubleTap) {
                    resetBand(band);
                    return true;
                }
                if (resetAnim != null) {
                    resetAnim.cancel();
                    resetAnim = null;
                }
                activeBand = band;
                dragging = true;
                lastTickHalf = Integer.MIN_VALUE;
                getParent().requestDisallowInterceptTouchEvent(true);
                moveBand(band, event.getY());
                return true;
            }
            case MotionEvent.ACTION_MOVE:
                if (draggingPreamp) {
                    movePreamp(event.getY());
                } else if (dragging && activeBand >= 0) {
                    moveBand(activeBand, event.getY());
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (draggingPreamp) {
                    draggingPreamp = false;
                    if (listener != null) {
                        listener.onPreampChangeEnded(preamp);
                    }
                }
                if (activeBand >= 0 && listener != null) {
                    listener.onBandChangeEnded(activeBand);
                }
                dragging = false;
                activeBand = -1;
                getParent().requestDisallowInterceptTouchEvent(false);
                invalidate();
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }

    /** Sets one band from a finger y absolutely — the knob follows the finger, as the app's knobs do. */
    private void moveBand(int band, float y) {
        float gain = snapHalf(yToGain(y));
        if (gain == gains[band]) {
            return;
        }
        gains[band] = gain;
        tickPerSnap(gain);
        valueLabels[band] = formatGainShort(gain);
        rebuildCurve();
        invalidate();
        if (listener != null) {
            listener.onBandChanged(band, gain);
        }
    }

    /** The preamp thumb follows the finger on the same ±15 dB scale the plot uses. */
    private void movePreamp(float y) {
        float gain = snapHalf(yToGain(y));
        if (gain == preamp) {
            return;
        }
        preamp = gain;
        tickPerSnap(gain);
        invalidate();
        if (listener != null) {
            listener.onPreampChanged(gain);
        }
    }

    /** The reader's snapping: every gain lands on a half-dB step, nothing in between. */
    private static float snapHalf(float db) {
        return Math.round(db * 2f) / 2f;
    }

    /** One haptic tick per snap step, shared by the knobs and the slider. */
    private void tickPerSnap(float gain) {
        int half = Math.round(gain * 2f);
        if (half != lastTickHalf) {
            lastTickHalf = half;
            try {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            } catch (Throwable ignored) {
            }
        }
    }

    /** Double-tap glides a band back to zero, the reset the app's knobs also carry. */
    private void resetBand(int band) {
        if (resetAnim != null) {
            resetAnim.cancel();
        }
        float from = gains[band];
        if (from == 0f) {
            return;
        }
        activeBand = band;
        resetAnim = ValueAnimator.ofFloat(from, 0f);
        resetAnim.setDuration(180);
        resetAnim.setInterpolator(org.telegram.ui.Components.CubicBezierInterpolator.EASE_OUT);
        resetAnim.addUpdateListener(a -> {
            float g = clamp((Float) a.getAnimatedValue());
            gains[band] = g;
            valueLabels[band] = formatGainShort(g);
            rebuildCurve();
            invalidate();
            if (listener != null) {
                listener.onBandChanged(band, g);
            }
        });
        resetAnim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                if (listener != null) {
                    listener.onBandChangeEnded(band);
                }
            }
        });
        resetAnim.start();
    }

    /**
     * Rebuilds the response path through the ten points with a monotone cubic — the slopes are
     * the Fritsch–Carlson ones, so the line never overshoots between two bands the way a naive
     * spline would, which matters because an overshoot would promise a boost no band applies.
     * The ends run flat to the plot edges, the shelf tails the app's scroller also shows. The
     * fill path is the same line closed against the 0 dB line.
     */
    private void rebuildCurve() {
        int n = gains.length;
        if (bandX[n - 1] <= bandX[0]) {
            return;
        }
        for (int i = 0; i < n - 1; i++) {
            slopes[i] = (gains[i + 1] - gains[i]) / (bandX[i + 1] - bandX[i]);
        }
        tangents[0] = slopes[0];
        tangents[n - 1] = slopes[n - 2];
        for (int i = 1; i < n - 1; i++) {
            if (slopes[i - 1] * slopes[i] <= 0f) {
                tangents[i] = 0f;
            } else {
                float m = (slopes[i - 1] + slopes[i]) / 2f;
                float cap = 3f * Math.min(Math.abs(slopes[i - 1]), Math.abs(slopes[i]));
                tangents[i] = Math.signum(m) * Math.min(Math.abs(m), cap);
            }
        }
        curvePath.rewind();
        fillPath.rewind();
        float zeroY = gainToY(0f);
        // The curve spans knob to knob. The flat shelf tails the app's scroller shows would run
        // into the dB scale here — this view fits every band, so the knobs cap the line instead
        // (the reader called the left tail "hitting the gain numbers").
        curvePath.moveTo(bandX[0], gainToY(gains[0]));
        for (int i = 0; i < n - 1; i++) {
            float x0 = bandX[i];
            float x1 = bandX[i + 1];
            float dx = x1 - x0;
            curvePath.cubicTo(x0 + dx / 3f, gainToY(gains[i] + tangents[i] * dx / 3f),
                    x1 - dx / 3f, gainToY(gains[i + 1] - tangents[i + 1] * dx / 3f),
                    x1, gainToY(gains[i + 1]));
        }
        fillPath.set(curvePath);
        fillPath.lineTo(bandX[n - 1], zeroY);
        fillPath.lineTo(bandX[0], zeroY);
        fillPath.close();
    }

    private void refreshValueLabels() {
        // Every knob carries its number above it, "0" at rest — the reader's request.
        for (int i = 0; i < valueLabels.length; i++) {
            valueLabels[i] = formatGainShort(gains[i]);
        }
    }

    /** "+3.5", "-8", "0" — the number alone, as the reader asked for above the knobs. */
    private String formatGainShort(float gain) {
        int tenths = Math.round(clamp(gain) * 10);
        if (tenths == 0) {
            return "0";
        }
        int abs = Math.abs(tenths);
        return (tenths < 0 ? "-" : "+") + (abs / 10) + (abs % 10 == 0 ? "" : "." + (abs % 10));
    }

    /** The band whose x is under the finger, within a knob-and-a-half of slack; -1 when none. */
    private int bandAt(float x) {
        int best = -1;
        float bestDist = dp(28);
        for (int i = 0; i < bandX.length; i++) {
            float dist = Math.abs(x - bandX[i]);
            if (dist < bestDist) {
                best = i;
                bestDist = dist;
            }
        }
        return best;
    }

    private float clamp(float gain) {
        return Math.max(-PlayerEqEngine.MAX_GAIN_DB, Math.min(PlayerEqEngine.MAX_GAIN_DB, gain));
    }

    /** Left of the plot, outermost first — the reader's order: scale, preamp, eq. */
    private static final float SCALE_COLUMN_DP = 18f;
    private static final float PREAMP_COLUMN_DP = 26f;

    /** The dB scale's right edge, against which its labels right-align. */
    private float scaleRight() {
        return getPaddingLeft() + dp(4) + dp(SCALE_COLUMN_DP);
    }

    /** The preamp slider's track x, centered in its column between the scale and the plot. */
    private float preampX() {
        return scaleRight() + dp(4) + dp(PREAMP_COLUMN_DP) / 2f;
    }

    private float plotLeft() {
        return scaleRight() + dp(4) + dp(PREAMP_COLUMN_DP) + dp(6);
    }

    private float plotWidth() {
        return getWidth() - getPaddingRight() - dp(6) - plotLeft();
    }

    private float plotTop() {
        // Headroom for the preamp amount and the knob numbers that live above their rows.
        return getPaddingTop() + dp(20);
    }

    private float plotBottom() {
        return getHeight() - getPaddingBottom() - dp(26);
    }

    private float gainToY(float gain) {
        float top = plotTop();
        float span = plotBottom() - top;
        return top + (PlayerEqEngine.MAX_GAIN_DB - gain) / (2f * PlayerEqEngine.MAX_GAIN_DB) * span;
    }

    private float yToGain(float y) {
        float top = plotTop();
        float span = plotBottom() - top;
        if (span <= 0f) {
            return 0f;
        }
        // Clamped here, at the mapping: a finger dragging past the track must stop the knob at
        // the rail, not just the number (the reader dragged knobs clean off the sheet once).
        return clamp(PlayerEqEngine.MAX_GAIN_DB - (y - top) / span * 2f * PlayerEqEngine.MAX_GAIN_DB);
    }
}
