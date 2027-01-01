package crescendo.player;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.os.Handler;
import android.os.Looper;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.View;
import android.widget.TextView;

/**
 * A single-line label that scrolls like the app's header when its text does not fit, ported from
 * Spicy Lyrics Mobile's {@code HeaderMarquee.kt} + {@code MarqueeLine} (CompactNowPlayingHeader.kt:502).
 * The whole thing there is CSS transcribed into Kotlin, constants included, so the constants below
 * carry their CSS inline.
 *
 * <p>The model: a span wider than its block translates by {@code min(-100% + 100cqw, 0px) * phase} —
 * the span's own width (text plus its paddings) against the block's; when the text fits the shift
 * is 0 and nothing moves. {@code phase} runs {@code 25s linear infinite alternate}: each pass
 * holds still for its first and last 10%, slides linearly between, and every second pass runs
 * backwards. The span carries its own breathing room ({@code padding: 0 3cqw 0 2.5cqw}), and the
 * block is edge-masked so the text fades instead of clipping.
 *
 * <p>When the text fits this view is literally a plain label — no mask, no loop, no frames — the
 * same draw the TextView call sites had before the swap. The scroll loop runs only while the text
 * overflows, the view is shown and power saving is off (Phase 65's gate), and it idles through a
 * pass's 10% holds, where the offset is constant; the app's CSS animation runs straight through,
 * which is invisible on screen and this phase's one deliberate cut in Phase 65's spirit.
 *
 * <p>Phase 114: the class extends {@link TextView} — the host's
 * {@code AudioPlayerAlert.ClippingTextViewSwitcher} (the mini's title rows) types its slots as
 * TextView and dedupes its swap against {@link #getText()}, so an empty TextView text would have
 * silently disabled the swap animation. The extension is typing only: TextView's own text
 * machinery is never driven (no super.setText, no super.onDraw — this view still draws itself),
 * and {@link #onMeasure} honours an EXACTLY height spec so the switcher's fixed-height slots
 * fill while the old wrap-content call sites measure exactly as before.
 */
public class MarqueeTextView extends TextView {

    /** `animation: 25s linear infinite alternate` — one slide from edge to edge. */
    private static final long PASS_MS = 25_000L;

    /** Share of a pass spent holding still at each end before the slide covers it. */
    private static final float HOLD = 0.1f;

    /** `.SongName span { padding: 0 3cqw 0 2.5cqw }` against the text block's width. */
    private static final float SPAN_START_PAD = 0.025f;
    private static final float SPAN_END_PAD = 0.03f;

    /**
     * The edge mask (`mask-image: linear-gradient(90deg, transparent 0, #fff 2.5cqw, #000 2.5cqw,
     * #000 calc(100% - 3.75cqw), transparent 100%)`) as fractions of the block's width — the
     * masked element is the span clamped to the block, which while scrolling is the block itself.
     */
    private static final float MASK_START = 0.025f;
    private static final float MASK_END_INSET = 0.0375f;

    private final TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    private final Paint maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private CharSequence text = "";
    private StaticLayout layout;
    /** The span (text plus its paddings) is wider than this view, so the marquee runs. */
    private boolean overflow;
    /** When the current text's marquee started; phase() reads the elapsed time against it. */
    private long passStartMs;
    /** The pass position 0..1 the next draw uses; the frame loop keeps it current. */
    private float marqueePhase;
    /**
     * The Effects group's gate: off, the view is the static ellipsized label the TextView call
     * sites had before the swap — the same fallback layout the old single line + END ellipsize
     * produced, no loop, no mask.
     */
    private boolean enabled = true;
    private StaticLayout ellipsized;
    /**
     * The landscape dock's centred text (Phase 97, the audit's P3): the app renders its
     * landscape metadata centred under the cover (CompactNowPlayingHeader's centered = true),
     * while this view's draw path is left-anchored. A fitting (or ellipsized) name draws
     * centred; a scrolling name keeps the marquee's left flow — the app's dock does not
     * scroll at all, so the overflow case stays our Phase 70 behaviour.
     */
    private boolean centered;

    private LinearGradient maskGradient;
    private int maskWidth;

    private boolean attached;
    /** True while the last visibility aggregate said the view can be seen (LyricsSurface's flag). */
    private boolean visible;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable holdWake = this::wake;

    private final Choreographer.FrameCallback frameCallback = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            if (!shouldRun()) {
                return;
            }
            long elapsed = SystemClock.uptimeMillis() - passStartMs;
            marqueePhase = phase(elapsed);
            // The offset only moves inside the slide. Through a hold it is constant, so the loop
            // sleeps until the hold ends instead of spending frames on an unmoving draw; the
            // absolute passStartMs keeps phase() drift-free across the sleep.
            float local = (elapsed % PASS_MS) / (float) PASS_MS;
            invalidate();
            if (local > HOLD && local < 1f - HOLD) {
                Choreographer.getInstance().postFrameCallback(this);
            } else {
                float wait = (local < HOLD ? HOLD - local : 1f - local) * PASS_MS;
                handler.removeCallbacks(holdWake);
                handler.postDelayed(holdWake, (long) Math.ceil(wait));
            }
        }
    };

    public MarqueeTextView(Context context) {
        super(context);
        paint.setTypeface(Typeface.DEFAULT);
        paint.density = context.getResources().getDisplayMetrics().density;
        maskPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
    }

    /** The switcher's dedupe reads this: a real text change is what triggers its swap animation. */
    @Override
    public CharSequence getText() {
        return text == null ? "" : text;
    }

    /**
     * The one TextView-shaped setter the call sites use; a newline collapses like singleLine
     * did. TextView.setText(CharSequence) is final - it is a thin wrapper that routes here
     * (the overridable core), so the switcher's own setText calls land in this body too.
     */
    @Override
    public void setText(CharSequence value, BufferType type) {
        if (paint == null) {
            // The super constructor's window: nothing to lay out with yet, and TextView
            // carries no text we care about.
            return;
        }
        CharSequence next = value == null ? "" : value.toString().replace('\n', ' ');
        if (TextUtils.equals(next, text)) {
            return;
        }
        text = next;
        rebuildLayout();
        // A song change restarts the marquee from the forward pass, the app's swap behaviour
        // without its fade-out polish (deliberate: the plugin's track-change handling owns that).
        passStartMs = SystemClock.uptimeMillis();
        marqueePhase = 0f;
        refreshOverflow();
        wake();
    }

    public void setTextSize(int unit, float size) {
        if (paint == null) {
            return;
        }
        float px = TypedValue.applyDimension(unit, size, getResources().getDisplayMetrics());
        if (px != paint.getTextSize()) {
            paint.setTextSize(px);
            rebuildLayout();
            refreshOverflow();
            wake();
        }
    }

    /**
     * The face the paint draws with, for the font scope's base capture (Phase 99). TextView's
     * own constructor calls this before our field initializers have run - paint is still null
     * there, and an NPE inside {@code new MarqueeTextView()} took both the sheet (its title
     * rows) and the mini (the switcher's slots) down at once, the walk's "the plugin isn't
     * even on". Null is the safe "unset" answer for the super constructor.
     */
    @Override
    public Typeface getTypeface() {
        return paint != null ? paint.getTypeface() : null;
    }

    public void setTypeface(Typeface typeface) {
        // The pre-init guard skips only the super-constructor window; the change test stays
        // the original "set when different" - the first 249 cut inverted it and every face
        // write no-oped (the walk's black-regular-everywhere).
        if (paint == null || typeface == paint.getTypeface()) {
            return;
        }
        paint.setTypeface(typeface);
        rebuildLayout();
        refreshOverflow();
        wake();
    }

    public void setTextColor(int color) {
        // Same shape as setTypeface: the 249 cut returned when the colour DIFFERED, so the
        // paint kept its constructed default - black - everywhere.
        if (paint == null || color == paint.getColor()) {
            return;
        }
        paint.setColor(color);
        invalidate();
    }

    /** The Effects group's Scrolling titles gate; flipping it live swaps the draw and the loop. */
    public void setMarqueeEnabled(boolean on) {
        if (enabled != on) {
            enabled = on;
            wake();
        }
    }

    /** Centres a fitting (or ellipsized) name in the box; the marquee path stays left-anchored. */
    public void setCentered(boolean on) {
        if (centered != on) {
            centered = on;
            invalidate();
        }
    }

    @Override
    public void setVisibility(int visibility) {
        super.setVisibility(visibility);
        // titleRow is flipped VISIBLE/INVISIBLE by the sheet's own transitions; the aggregated
        // callback usually carries it, but a wake here costs nothing and catches every path.
        wake();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        wake();
    }

    @Override
    protected void onDetachedFromWindow() {
        attached = false;
        handler.removeCallbacks(holdWake);
        Choreographer.getInstance().removeFrameCallback(frameCallback);
        super.onDetachedFromWindow();
    }

    @Override
    public void onVisibilityAggregated(boolean isVisible) {
        super.onVisibilityAggregated(isVisible);
        visible = isVisible;
        if (isVisible) {
            // Back on screen: the loop may have been stopped while nothing could see the sheet
            // (the sheet survives minimize/screen-off by design). Same re-arm as LyricsSurface.
            wake();
        } else {
            handler.removeCallbacks(holdWake);
            Choreographer.getInstance().removeFrameCallback(frameCallback);
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        // The paddings, the span and the mask all key off the block width, which is this view's;
        // the ellipsized fallback is built against it too.
        rebuildEllipsized(w);
        refreshOverflow();
        wake();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int fontHeight = layout != null ? layout.getHeight() : (int) Math.ceil(paint.getFontSpacing());
        // A fixed-height slot (the mini's switcher rows, EXACTLY from the FrameLayout's -1
        // child spec) fills it so the draw's vertical centring has room; the old wrap-content
        // call sites keep the font height, the AT_MOST clamp only bites when a parent is
        // genuinely tighter than the text, which the old code overflowed anyway.
        int height = fontHeight;
        int mode = MeasureSpec.getMode(heightMeasureSpec);
        if (mode == MeasureSpec.EXACTLY) {
            height = MeasureSpec.getSize(heightMeasureSpec);
        } else if (mode == MeasureSpec.AT_MOST) {
            height = Math.min(fontHeight, MeasureSpec.getSize(heightMeasureSpec));
        }
        setMeasuredDimension(getDefaultSize(getSuggestedMinimumWidth(), widthMeasureSpec), height);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (layout == null || text.length() == 0) {
            return;
        }
        // A view taller than its text (the switcher's fixed-height slots) centres the line the
        // way the old gravity-CENTER_VERTICAL TextView did; the wrap-content users measure to
        // the font height, so this is a no-op there. No save needed: the framework restores
        // the canvas around onDraw itself.
        int dy = (getHeight() - layout.getHeight()) / 2;
        if (dy > 0) {
            canvas.translate(0f, dy);
        }
        int width = getWidth();
        if (!enabled) {
            // The switch is off: the static ellipsized label the TextView produced, cut at the
            // same END marker the call sites used to set.
            StaticLayout staticLayout = ellipsized != null ? ellipsized : layout;
            drawCenteredOrPlain(canvas, staticLayout, width);
            return;
        }
        if (!overflow || width <= 0) {
            // A fitting name draws exactly as the TextView did: one static label, no mask.
            drawCenteredOrPlain(canvas, layout, width);
            return;
        }
        // The edge mask rides saveLayer + DST_IN (Phase 61's technique) because the backdrop is
        // the blurred cover field, not a flat colour a fade rect could fake.
        int layer = canvas.saveLayer(0f, 0f, width, getHeight(), null);
        float span = spanWidth(width);
        float textLeft = width * SPAN_START_PAD + Math.min(width - span, 0f) * marqueePhase;
        canvas.save();
        canvas.translate(textLeft, 0f);
        layout.draw(canvas);
        canvas.restore();
        maskPaint.setShader(maskGradient(width));
        canvas.drawRect(0f, 0f, width, getHeight(), maskPaint);
        maskPaint.setShader(null);
        canvas.restoreToCount(layer);
    }

    /** The static draw with the centred flag applied (the landscape dock's centred text). */
    private void drawCenteredOrPlain(Canvas canvas, StaticLayout staticLayout, int width) {
        if (staticLayout == null) {
            return;
        }
        if (!centered || width <= 0) {
            staticLayout.draw(canvas);
            return;
        }
        float dx = Math.max(0f, (width - staticLayout.getLineWidth(0)) / 2f);
        canvas.save();
        canvas.translate(dx, 0f);
        staticLayout.draw(canvas);
        canvas.restore();
    }

    // --- Marquee -----------------------------------------------------------------------------

    /** Everything the loop needs at once: on, attached, seen, overflowing, power saving off. */
    private boolean shouldRun() {
        return enabled && attached && visible && overflow && isShown() && !PlayerConfig.powerSaving();
    }

    private void wake() {
        handler.removeCallbacks(holdWake);
        if (shouldRun()) {
            Choreographer.getInstance().removeFrameCallback(frameCallback);
            Choreographer.getInstance().postFrameCallback(frameCallback);
        } else {
            Choreographer.getInstance().removeFrameCallback(frameCallback);
        }
        invalidate();
    }

    /** The span's own width: the text plus the CSS paddings, both against the block's width. */
    private float spanWidth(int width) {
        return width * SPAN_START_PAD + layout.getLineWidth(0) + width * SPAN_END_PAD;
    }

    private void refreshOverflow() {
        int width = getWidth();
        boolean next = width > 0 && layout != null && text.length() > 0 && spanWidth(width) > width;
        if (next != overflow) {
            overflow = next;
            // Crossing into view starts (or ends) the marquee; crossing back is a plain label.
            passStartMs = SystemClock.uptimeMillis();
            marqueePhase = 0f;
        }
    }

    /**
     * `translateX(min(-100% + 100cqw, 0px) * phase)` — HeaderMarquee.offsetPx verbatim. The phase
     * runs 25s alternate: hold for the first and last 10%, slide linearly between, every second
     * pass backwards (HeaderMarquee.phase, its constants inlined with the CSS above).
     */
    private static float phase(long elapsedMs) {
        long t = Math.max(elapsedMs, 0L);
        long pass = t / PASS_MS;
        float local = (t % PASS_MS) / (float) PASS_MS;
        float forward;
        if (local <= HOLD) {
            forward = 0f;
        } else if (local >= 1f - HOLD) {
            forward = 1f;
        } else {
            forward = (local - HOLD) / (1f - 2f * HOLD);
        }
        return pass % 2L == 0L ? forward : 1f - forward;
    }

    private Shader maskGradient(int width) {
        if (maskGradient == null || maskWidth != width) {
            // While scrolling the masked element is the block itself, so the CSS's cqw stops are
            // direct fractions of this view's width: opaque from 2.5cqw to 100% - 3.75cqw. Only
            // alpha matters under DST_IN.
            maskGradient = new LinearGradient(0f, 0f, width, 0f, new int[]{
                            0x00000000, 0xFF000000, 0xFF000000, 0x00000000},
                    new float[]{0f, MASK_START, 1f - MASK_END_INSET, 1f}, Shader.TileMode.CLAMP);
            maskWidth = width;
        }
        return maskGradient;
    }

    private void rebuildLayout() {
        String s = text.toString();
        // Built against an unbounded width so it can never wrap; a single line is the view's job.
        layout = new StaticLayout(s, paint, Math.max(1, Integer.MAX_VALUE / 4),
                Layout.Alignment.ALIGN_NORMAL, 1f, 0f, false);
        rebuildEllipsized(getWidth());
    }

    /** The off-switch's fallback: the text ellipsized at END against the view's own width. */
    private void rebuildEllipsized(int width) {
        if (width <= 0 || layout == null) {
            return;
        }
        CharSequence cut = TextUtils.ellipsize(text, paint, width, TextUtils.TruncateAt.END);
        ellipsized = new StaticLayout(cut, paint, Math.max(1, width),
                Layout.Alignment.ALIGN_NORMAL, 1f, 0f, false);
    }
}
