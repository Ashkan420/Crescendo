package crescendo.player;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.SoundEffectConstants;

import androidx.core.graphics.ColorUtils;

import org.telegram.messenger.AndroidUtilities;

public class MorphButton extends android.view.View {

    public interface PressListener {
        void onPressChanged(MorphButton button, boolean pressed);
    }

    /**
     * The transport's hold gesture (Phase 104, the app's PlayerControlsView): the threshold
     * runnable arms on a down and fires once — the listener does the haptic and starts the
     * rewind — and the release reports the end so the sheet can restore. A held press is never
     * a click.
     */
    public interface HoldListener {
        void onHoldStart(MorphButton button);

        void onHoldEnd(MorphButton button);
    }

    final Spring width = new Spring(0, 700f, 1f, 0.5f);
    private final Spring radiusLeft = new Spring(0, 520f, 0.55f, 0.3f);
    private final Spring radiusRight = new Spring(0, 520f, 0.55f, 0.3f);
    private final Spring alt = new Spring(0, 520f, 0.6f, 0.002f);
    private final Spring active = new Spring(0, 600f, 1f, 0.002f);
    private final Spring badge = new Spring(0, 600f, 1f, 0.002f);
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint badgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint badgeTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final Path path = new Path();
    private final float[] radii = new float[8];
    private PlayerIcon icon;
    private PlayerIcon altIcon;
    // A live drawable drawn where the glyph would be (Phase 104: the play pill's
    // PlayPauseDrawable, the skips' shipped lottie, the buffering spinner) — its invalidations
    // ride View's own Drawable.Callback impl, no plumbing needed here.
    private Drawable content;
    // When set it owns the background: the rounded-rect draw stands down and selection rides
    // the ES springs, the content tint blending toward accentColor as the select runs.
    private ExpressiveStateDrawable expressive;
    // Phase 121: the glass fill that replaces the flat capsule when the effective style wants
    // it. The ES mode forwards the backdrop to its own treatment instead — a MorphButton draws
    // one background, never both. Null (and the landscape look) keeps today's flat draw.
    private GlassBackdrop glassBackdrop;
    private GlassFillDrawable glassFill;
    private final int[] glassOffset = new int[2];
    private int accentColor;
    // The ES mode's per-frame container colour (0 = the app's bare treatment; the lyrics/queue
    // segments keep a surfaceContainer fill under their morph).
    private int esContainerColor;
    // The ES mode's content tint blend (the app's applyToggle icon→accent) — the reader's
    // toggles keep the dark glyph and let only the dot carry the bright state.
    private boolean blendContent = true;
    // When set, the ES mode tints its content drawable with the blended fg (the heart's webps).
    private boolean tintContent;
    private int contentTint;
    // A non-zero base turns the ES outline on, blending base→accent with the select progress
    // at the app's 1.5 dp (the speed button's ring, applySpeedColors).
    private int outlineBase;
    private String text;
    private String badgeText;
    private int bgColor;
    private int fgColor;
    private int activeBgColor;
    private int activeFgColor;
    private int badgeBg;
    private int badgeFg;
    private long lastFrame;
    private PressListener pressListener;
    // The hold gesture (Phase 104): armed only when a listener is set — every other button
    // keeps the plain View touch path untouched.
    private static final long HOLD_THRESHOLD_MS = 300;
    private HoldListener holdListener;
    private Runnable holdRunnable;
    private boolean holding;
    float baseHeight;
    float scale = 1f;

    public MorphButton(Context context, PlayerIcon icon) {
        super(context);
        this.icon = icon;
        textPaint.setTypeface(AndroidUtilities.bold());
        textPaint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15, getResources().getDisplayMetrics()));
        textPaint.setFontFeatureSettings("tnum");
        badgeTextPaint.setTypeface(AndroidUtilities.bold());
        badgeTextPaint.setTextSize(dp(10));
        badgeTextPaint.setTextAlign(Paint.Align.CENTER);
        setClickable(true);
        setFocusable(true);
    }

    public void setPressListener(PressListener listener) {
        pressListener = listener;
    }

    public void setHoldListener(HoldListener listener) {
        holdListener = listener;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (holdListener != null) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    holding = false;
                    holdRunnable = () -> {
                        holding = true;
                        // The app's threshold haptic: LONG_PRESS fires with the hold's start.
                        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                        holdListener.onHoldStart(this);
                    };
                    postDelayed(holdRunnable, HOLD_THRESHOLD_MS);
                    break;
                case MotionEvent.ACTION_MOVE:
                    // Sliding out before the threshold cancels both the hold and the press;
                    // once the hold runs, the app keeps it alive wherever the finger goes.
                    if (!holding && outside(event)) {
                        cancelHold();
                        setPressed(false);
                    }
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    boolean wasHolding = holding;
                    cancelHold();
                    holding = false;
                    if (wasHolding) {
                        holdListener.onHoldEnd(this);
                        if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                            // A hold is not a click: clear the press here and swallow the
                            // framework's PerformClick, exactly the app's own gating.
                            setPressed(false);
                            return true;
                        }
                    }
                    break;
                }
            }
        }
        return super.onTouchEvent(event);
    }

    private void cancelHold() {
        if (holdRunnable != null) {
            removeCallbacks(holdRunnable);
            holdRunnable = null;
        }
    }

    private boolean outside(MotionEvent event) {
        return event.getX() < 0f || event.getX() > getWidth() || event.getY() < 0f || event.getY() > getHeight();
    }

    /** Detach-time cleanup (the app's PlayerControlsView.onDetachedFromWindow): a pending hold
     * dies; an active one reports its end so the sheet's rewind state can never stick. */
    public void abortHold() {
        boolean wasHolding = holding;
        cancelHold();
        holding = false;
        if (wasHolding && holdListener != null) {
            holdListener.onHoldEnd(this);
        }
    }

    public void setIcon(PlayerIcon icon) {
        this.icon = icon;
        invalidate();
    }

    public void setAltIcon(PlayerIcon altIcon) {
        this.altIcon = altIcon;
        invalidate();
    }

    public void setContentDrawable(Drawable drawable) {
        if (content == drawable) {
            return;
        }
        content = drawable;
        contentTint = 0;
        if (content != null) {
            content.setCallback(this);
        }
        invalidate();
    }

    public Drawable getContentDrawable() {
        return content;
    }

    public void setExpressive(ExpressiveStateDrawable es) {
        expressive = es;
        setBackground(es);
        invalidate();
    }

    /**
     * Phase 121: the sheet's shared backdrop. An ES-wearing button forwards it to its
     * treatment; a flat button builds its own fill. Idempotent — applyColors hands the same
     * backdrop on every palette pass.
     */
    public void attachGlass(GlassBackdrop backdrop) {
        if (glassBackdrop == backdrop) {
            return;
        }
        glassBackdrop = backdrop;
        glassFill = null;
        if (expressive != null) {
            expressive.setGlass(backdrop);
        } else if (backdrop != null) {
            glassFill = new GlassFillDrawable(backdrop);
            backdrop.add(glassFill);
        }
        invalidate();
    }

    public ExpressiveStateDrawable getExpressive() {
        return expressive;
    }

    /** The blend target the ES mode's content tint rides toward (the palette's accent role). */
    public void setAccent(int color) {
        accentColor = color;
        invalidate();
    }

    /** Whether the ES mode's content tint blends toward the accent as select runs. */
    public void setBlendContent(boolean value) {
        blendContent = value;
        invalidate();
    }

    /** The ES mode's always-drawn container colour (the lyrics/queue segments' surface fill). */
    public void setEsContainerColor(int color) {
        esContainerColor = color;
        invalidate();
    }

    /** Tints the content drawable with the ES mode's blended fg (the heart's webps). */
    public void setTintContent(boolean value) {
        tintContent = value;
        contentTint = 0;
        invalidate();
    }

    /** A non-zero base turns the ES outline on, blending toward the accent as select runs. */
    public void setOutlineBase(int color) {
        outlineBase = color;
        invalidate();
    }

    // The transport's disabled look (Phase 104 Part E, PCV's drawPlay): the pill's container at
    // 0.6 alpha while the track's file is not ready — the content's 153 alpha rides setPlayEnabled.
    private boolean dimmed;

    // The glass capsule's tint role (Phase 146, walk r1 redefined the plain role). GLOBAL
    // keeps today's behaviour — the wash rides the global tint switch at the full multiplier,
    // the fallback any consumer the sheet never told about keeps. PLAIN is the bottom rows'
    // capsule: plain glass at rest in every state (activation changes no colour — the radius
    // morph is the base indicator), and under the buttons' tint the ACTIVATION adds the play
    // pill's own subtle accent wash, fading with the blend. PILL is the play pill: the one
    // constant tint — the buttons' flag governs it and its wash runs at the reduced amount,
    // the reader's "a little less".
    static final int CAPSULE_GLOBAL = 0;
    static final int CAPSULE_PLAIN = 1;
    static final int CAPSULE_PILL = 2;
    private int capsuleRole = CAPSULE_GLOBAL;

    /** The glass capsule's tint role (Phase 146); the sheet sets it once, at construction. */
    public void setGlassCapsuleRole(int role) {
        capsuleRole = role;
    }

    public void setDimmed(boolean value) {
        if (dimmed != value) {
            dimmed = value;
            invalidate();
        }
    }

    public void setText(String value) {
        if (!TextUtils.equals(text, value)) {
            text = value;
            invalidate();
        }
    }

    /**
     * Swaps the label's and the badge numeral's family for the Full font scope (Phase 99): the
     * bold weight, both sizes and the tnum feature stay as built, only the family moves. Null
     * restores the constructor's face. The draw re-reads the label's width from the paint, so
     * one invalidate is the whole re-measure.
     */
    public void setCustomTypeface(Typeface family) {
        Typeface target = family == null ? AndroidUtilities.bold() : family;
        if (textPaint.getTypeface() != target) {
            textPaint.setTypeface(target);
            badgeTextPaint.setTypeface(target);
            invalidate();
        }
    }

    public void setColors(int bg, int fg, int activeBg, int activeFg) {
        bgColor = bg;
        fgColor = fg;
        activeBgColor = activeBg;
        activeFgColor = activeFg;
        invalidate();
    }

    public void setBadgeColors(int bg, int fg) {
        badgeBg = bg;
        badgeFg = fg;
        invalidate();
    }

    public void setRadius(float left, float right, boolean animated) {
        if (animated) {
            radiusLeft.target = left;
            radiusRight.target = right;
        } else {
            radiusLeft.snap(left);
            radiusRight.snap(right);
        }
        invalidate();
    }

    public void setRadius(float r, boolean animated) {
        setRadius(r, r, animated);
    }

    public void setAlt(boolean value, boolean animated) {
        if (animated) {
            alt.target = value ? 1f : 0f;
        } else {
            alt.snap(value ? 1f : 0f);
        }
        invalidate();
    }

    public void setActive(boolean value, boolean animated) {
        if (expressive != null) {
            // Selection is the ES's morph (the app's setSelected): the shape/container springs
            // run and the tint blend follows the progress they report.
            expressive.setSelected(value, animated);
            invalidate();
            return;
        }
        if (animated) {
            active.target = value ? 1f : 0f;
        } else {
            active.snap(value ? 1f : 0f);
        }
        invalidate();
    }

    public void setBadge(String value, boolean animated) {
        if (value != null) {
            badgeText = value;
        }
        if (animated) {
            badge.target = value != null ? 1f : 0f;
        } else {
            badge.snap(value != null ? 1f : 0f);
        }
        invalidate();
    }

    @Override
    public void setPressed(boolean pressed) {
        boolean changed = pressed != isPressed();
        super.setPressed(pressed);
        if (changed && pressListener != null) {
            pressListener.onPressChanged(this, pressed);
        }
    }

    @Override
    public boolean performClick() {
        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        playSoundEffect(SoundEffectConstants.CLICK);
        return super.performClick();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        long now = SystemClock.elapsedRealtime();
        float dt = lastFrame == 0 ? 0.016f : (now - lastFrame) / 1000f;
        lastFrame = now;
        boolean animating = radiusLeft.step(dt);
        animating |= radiusRight.step(dt);
        animating |= alt.step(dt);
        animating |= active.step(dt);
        animating |= badge.step(dt);

        float w = getWidth();
        float h = getHeight();
        float a = Math.max(0f, Math.min(1f, active.value));
        int fg;
        if (expressive != null) {
            // The ES background owns the shape; the tint rides its select spring toward the
            // accent (the app's applyToggle blends icon→accent on every spring tick — the
            // guarded refresh here also keeps the ripple colour in step with the blend).
            float sel = Math.max(0f, Math.min(1f, expressive.getSelectProgress()));
            fg = blendContent ? ColorUtils.blendARGB(fgColor, accentColor, sel) : fgColor;
            expressive.setColors(fg, esContainerColor);
            applyContentTint(fg);
            if (outlineBase != 0) {
                expressive.setOutline(ColorUtils.blendARGB(outlineBase, accentColor, sel), 1.5f);
            }
        } else {
            int bg = ColorUtils.blendARGB(bgColor, activeBgColor, a);
            fg = ColorUtils.blendARGB(fgColor, activeFgColor, a);
            float half = Math.min(w, h) / 2f;
            float rl = Math.max(0f, Math.min(half, radiusLeft.value * scale));
            float rr = Math.max(0f, Math.min(half, radiusRight.value * scale));
            int glassStyle = glassFill != null && !GlassBackdrop.landscapeLook
                    ? PlayerConfig.effectiveGlassStyle() : PlayerConfig.GLASS_MD3;
            if (glassStyle != PlayerConfig.GLASS_MD3) {
                // The glass capsule: same morphing shape and the same blended tint the flat
                // draw computes, at the glass multiplier (the disabled look dims it with the
                // glyph's 0.6). The morph's per-frame shape and offset ride the springs.
                // Walk r4: this button joins the backdrop's owner registry so the record's
                // owner invalidates redraw the capsule through a traversal that drew it.
                if (glassBackdrop != null) {
                    glassBackdrop.registerOwner(this);
                }
                glassFill.setLiquidStyle(glassStyle == PlayerConfig.GLASS_LIQUID);
                glassFill.setShape(0, 0, Math.round(w), Math.round(h), rl, rr);
                // Phase 146: the capsule's wash resolves by role — PLAIN never reaches the
                // uniform (the fill's governor zeroes it, the body keeps drawing), PILL is
                // the one live tint at the reduced amount with the buttons' flag as its
                // governor, GLOBAL keeps today's full-multiplier switch-gated wash.
                Boolean governed = null;
                float alpha = dimmed
                        ? GlassFillDrawable.TINT_ALPHA * 0.6f : GlassFillDrawable.TINT_ALPHA;
                // §AQ: the canvas drop reads the buttons' switch OFF while a canvas is up —
                // the exact settings-off look, the sheet's flag flip re-inking these draws.
                boolean tinted = PlayerConfig.isGlassTintEnabled()
                        && !GlassFillDrawable.isTintDropActive();
                if (capsuleRole == CAPSULE_PLAIN) {
                    // The bottom rows' capsules (Phase 146 walk r1): plain glass at rest in
                    // BOTH toggle states — activation changes no colour, the radius morph is
                    // the base indicator. Under the buttons' tint the activation adds the
                    // play pill's own subtle accent wash, fading in with the blend (the
                    // reader: "on tint on it will have the subtle tint"). The skips never
                    // activate, so they stay plain through every frame.
                    governed = tinted && a > 0f ? Boolean.TRUE : Boolean.FALSE;
                    if (governed) {
                        // The wash rides the activation blend; the 1/255 floor keeps the
                        // fill's alpha-0 early-return (which would kill the whole glass
                        // body) from firing at the blend's start.
                        alpha = Math.max(1 / 255f, GlassFillDrawable.PILL_TINT_ALPHA * a);
                    }
                } else if (capsuleRole == CAPSULE_PILL) {
                    governed = tinted;
                    alpha = dimmed
                            ? GlassFillDrawable.PILL_TINT_ALPHA * 0.6f
                            : GlassFillDrawable.PILL_TINT_ALPHA;
                }
                glassFill.setTintGovernor(governed);
                glassFill.setTint(bg, alpha);
                if (glassBackdrop != null) {
                    glassBackdrop.offsetOf(this, glassOffset);
                    glassFill.setSourceOffset(glassOffset[0], glassOffset[1]);
                }
                glassFill.draw(canvas);
            } else if ((bg >>> 24) != 0) {
                bgPaint.setColor(bg);
                if (dimmed) {
                    bgPaint.setAlpha((int) (Color.alpha(bg) * 0.6f));
                }
                rect.set(0, 0, w, h);
                radii[0] = radii[1] = radii[6] = radii[7] = rl;
                radii[2] = radii[3] = radii[4] = radii[5] = rr;
                path.rewind();
                path.addRoundRect(rect, radii, Path.Direction.CW);
                canvas.drawPath(path, bgPaint);
            }
        }

        float contentWidth = 0;
        int iconSize = content != null ? content.getIntrinsicWidth()
                : icon != null ? icon.getIntrinsicWidth() : 0;
        if (text != null) {
            contentWidth = iconSize + dp(8) + textPaint.measureText(text);
        }
        float iconCx = text != null ? (w - contentWidth) / 2f + iconSize / 2f : w / 2f;
        float cy = h / 2f;
        if (content != null) {
            drawContent(canvas, content, iconCx, cy);
        } else if (altIcon == null) {
            drawIcon(canvas, icon, iconCx, cy, fg, 1f, 1f);
        } else {
            float t = alt.value;
            drawIcon(canvas, icon, iconCx, cy, fg, 1f - t, 1f - 0.4f * t);
            drawIcon(canvas, altIcon, iconCx, cy, fg, t, 0.6f + 0.4f * t);
        }
        if (text != null) {
            textPaint.setColor(fg);
            float tx = iconCx + iconSize / 2f + dp(8);
            float ty = cy - (textPaint.descent() + textPaint.ascent()) / 2f;
            canvas.drawText(text, tx, ty, textPaint);
        }
        float b = Math.max(0f, Math.min(1f, badge.value));
        if (b > 0f && badgeText != null) {
            float r = dp(7.5f) * (0.6f + 0.4f * b);
            float bx = w - dp(3) - dp(7.5f);
            float by = dp(3) + dp(7.5f);
            badgePaint.setColor(ColorUtils.setAlphaComponent(badgeBg, (int) (255 * b)));
            canvas.drawCircle(bx, by, r, badgePaint);
            badgeTextPaint.setColor(ColorUtils.setAlphaComponent(badgeFg, (int) (255 * b)));
            canvas.drawText(badgeText, bx, by - (badgeTextPaint.descent() + badgeTextPaint.ascent()) / 2f, badgeTextPaint);
        }

        if (animating) {
            postInvalidateOnAnimation();
        } else {
            lastFrame = 0;
        }
    }

    private void drawIcon(Canvas canvas, PlayerIcon drawable, float cx, float cy, int color, float alpha, float s) {
        if (drawable == null) {
            return;
        }
        alpha = Math.max(0f, Math.min(1f, alpha));
        if (alpha <= 0f) {
            return;
        }
        int size = drawable.getIntrinsicWidth();
        drawable.setColor(color);
        drawable.setAlpha((int) (255 * alpha));
        drawable.setBounds((int) (cx - size / 2f), (int) (cy - size / 2f), (int) (cx + size / 2f), (int) (cy + size / 2f));
        canvas.save();
        canvas.scale(s * scale, s * scale, cx, cy);
        drawable.draw(canvas);
        canvas.restore();
    }

    // A live drawable centers on the glyph slot and draws itself — its own colour and frame
    // state, no cross-fade (the play/pause morph and the lottie replay manage themselves).
    private void drawContent(Canvas canvas, Drawable drawable, float cx, float cy) {
        int w = drawable.getIntrinsicWidth();
        int h = drawable.getIntrinsicHeight();
        drawable.setBounds((int) (cx - w / 2f), (int) (cy - h / 2f), (int) (cx + w / 2f), (int) (cy + h / 2f));
        canvas.save();
        canvas.scale(scale, scale, cx, cy);
        drawable.draw(canvas);
        canvas.restore();
    }

    private void applyContentTint(int color) {
        if (!tintContent || content == null || contentTint == color) {
            return;
        }
        contentTint = color;
        content.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN));
    }
}
