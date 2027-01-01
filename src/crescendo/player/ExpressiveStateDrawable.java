package crescendo.player;

import static org.telegram.messenger.AndroidUtilities.dpf2;

import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.RippleDrawable;
import android.os.SystemClock;
import android.view.View;

import androidx.core.graphics.ColorUtils;

import org.telegram.messenger.AndroidUtilities;

/**
 * The 13.1.1 app's ExpressiveStateDrawable (player/ui/ExpressiveStateDrawable.java), ported — the
 * class ships only in the new player's own package and our 12.x-era compile jar has neither it
 * nor the Material3Tokens it springs on, so like MarqueeTextView this is a port, not a jar
 * reference. Its tokens land on our Spring(stiffness, dampingRatio, epsilon): press shape
 * (800, 0.6), select shape (800, 0.6), select container (1600, 1.0), epsilon 0.002 for the app's
 * minVisibleChange.
 *
 * "Expressive" here is a corner-radius morph of a plain rounded rect, no M3 shape families: the
 * shape rests at the max radius (pill or circle) and lerps toward selectedRadius when selected
 * and pressedRadius while pressed, each on its own spring. It draws only the state layers behind
 * a button's content — container, selected container, ripple clipped to the morphing path,
 * outline, dot — never the content itself, so the wearing view keeps painting its own glyph.
 */
public class ExpressiveStateDrawable extends Drawable implements Drawable.Callback {

    private static final int STATE_PRESSED = 16842919;
    private static final int STATE_ENABLED = 16842910;

    private boolean alwaysShowContainer;
    private int containerColor;
    private int contentColor;
    private int dotColor;
    private float dotOffset;
    private float innerRadius;
    private float inset;
    private int outlineColor;
    private float pressShape;
    private boolean pressed;
    private final float pressedRadius;
    private final RippleDrawable ripple;
    private float selectContainer;
    private float selectShape;
    private boolean selected;
    private int selectedContainerColor;
    private float selectedRadius;
    // insetY < 0 means "use inset for both axes" (the app's single-arg setInset convention).
    private float insetY = -1f;
    // 1 = the LEFT corner pair carries innerRadius, 2 = the RIGHT pair (segmented buttons).
    private int innerSide;
    private int alpha = 255;
    private long lastFrame;
    private Runnable onProgressChanged;
    // Phase 121: the glass fill that stands in for the state layers when the sheet attaches
    // the shared backdrop. The tint is the surface's call — the walk's tonal-family rest
    // colour (the content colour is the icon/text tone, which read as white pills), blending
    // toward the selected colour as the select spring runs, so a liked heart's glass warms to
    // the accent exactly like its glyph does.
    private GlassBackdrop glassBackdrop;
    private GlassFillDrawable glassFill;
    private int glassTint;
    private int glassTintSelected;
    // Phase 146: the main-screen capsules' wash died in both toggle states — the wearing
    // sheet pins this true and the fill draws plain (the governor's FALSE) no matter what
    // tint the treatment computes; with the sheet's setGlassTint feeds retired the treatment
    // would otherwise fall back to a contentColor wash, and a white wash is not plain. The
    // queue sheet's pills never set it and keep their own switch-gated feeds.
    private boolean capsulePlain;
    private final int[] glassOffset = new int[2];

    private final Spring pressShapeSpring = new Spring(0, 800f, 0.6f, 0.002f);
    private final Spring selectShapeSpring = new Spring(0, 800f, 0.6f, 0.002f);
    private final Spring selectContainerSpring = new Spring(0, 1600f, 1f, 0.002f);
    private final Paint containerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint outlinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final Path shapePath = new Path();
    private final float[] radii = new float[8];
    private final Rect rippleBounds = new Rect();

    public ExpressiveStateDrawable(float pressRadiusDp) {
        // The constructor arg is both the press and the default selected radius (the app's ctor
        // sets the pair); a toggle sharpens its rest shape afterwards via setSelectedRadius.
        pressedRadius = dpf2(pressRadiusDp);
        selectedRadius = pressedRadius;
        // The app's maskless ripple: a plain white ColorDrawable mask confines the blob to the
        // bounds, and draw() clips it to the morphing path, so the feedback follows the shape.
        ripple = new RippleDrawable(ColorStateList.valueOf(0), null, new ColorDrawable(-1));
        ripple.setCallback(this);
    }

    public ExpressiveStateDrawable setOnProgressChanged(Runnable listener) {
        onProgressChanged = listener;
        return this;
    }

    public float getPressProgress() {
        return pressShape;
    }

    public float getSelectProgress() {
        return selectContainer;
    }

    public int getContentColor() {
        return contentColor;
    }

    public boolean isSelected() {
        return selected;
    }

    public ExpressiveStateDrawable setInnerCorners(int side, float radiusDp) {
        innerSide = side;
        innerRadius = dpf2(radiusDp);
        invalidateSelf();
        return this;
    }

    public ExpressiveStateDrawable setDot(int color, float offsetYDp) {
        float offset = dpf2(offsetYDp);
        if (dotColor == color && dotOffset == offset) {
            return this;
        }
        dotColor = color;
        dotOffset = offset;
        invalidateSelf();
        return this;
    }

    public ExpressiveStateDrawable setSelectedContainerColor(int color) {
        if (selectedContainerColor != color) {
            selectedContainerColor = color;
            invalidateSelf();
        }
        return this;
    }

    public ExpressiveStateDrawable setSelectedRadius(float radiusDp) {
        selectedRadius = dpf2(radiusDp);
        invalidateSelf();
        return this;
    }

    public ExpressiveStateDrawable setInset(float dp) {
        inset = Math.max(0f, dpf2(dp));
        insetY = -1f;
        updateRippleBounds();
        invalidateSelf();
        return this;
    }

    public ExpressiveStateDrawable setInset(float dpX, float dpY) {
        inset = Math.max(0f, dpf2(dpX));
        insetY = Math.max(0f, dpf2(dpY));
        updateRippleBounds();
        invalidateSelf();
        return this;
    }

    public ExpressiveStateDrawable setOutline(int color, float widthDp) {
        float width = dpf2(widthDp);
        if (outlineColor == color && outlinePaint.getStrokeWidth() == width) {
            return this;
        }
        outlineColor = color;
        outlinePaint.setStyle(Paint.Style.STROKE);
        outlinePaint.setStrokeWidth(width);
        invalidateSelf();
        return this;
    }

    public ExpressiveStateDrawable setColors(int content, int container) {
        if (contentColor == content && containerColor == container) {
            return this;
        }
        contentColor = content;
        containerColor = container;
        // The ripple is the content colour at a tenth of its own alpha (the app's setColors) —
        // a container at 0 leaves a bare icon whose only press feedback is this blob.
        ripple.setColor(ColorStateList.valueOf(
                ColorUtils.setAlphaComponent(content, (int) (Color.alpha(content) * 0.1f))));
        invalidateSelf();
        return this;
    }

    /**
     * Phase 121: the sheet's shared backdrop; null keeps the flat state layers. Idempotent —
     * applyColors hands the same backdrop on every palette pass.
     */
    public void setGlass(GlassBackdrop backdrop) {
        if (glassBackdrop == backdrop) {
            return;
        }
        glassBackdrop = backdrop;
        glassFill = backdrop != null ? new GlassFillDrawable(backdrop) : null;
        if (glassFill != null) {
            backdrop.add(glassFill);
        }
        invalidateSelf();
    }

    /**
     * The glass capsule's tint: the rest colour, and the colour it blends toward as the
     * select spring runs (0 = no selected tint — the rest colour holds). 0 rest falls back to
     * the content colour.
     */
    public void setGlassTint(int rest, int selected) {
        if (glassTint != rest || glassTintSelected != selected) {
            glassTint = rest;
            glassTintSelected = selected;
            invalidateSelf();
        }
    }

    /**
     * Pins the glass capsule plain in every state (Phase 146) — the sheet sets it once per
     * pass on the main-screen treatments. The queue's pills never call it.
     */
    public void setCapsulePlain(boolean plain) {
        if (capsulePlain != plain) {
            capsulePlain = plain;
            invalidateSelf();
        }
    }

    public ExpressiveStateDrawable setAlwaysShowContainer(boolean value) {
        if (alwaysShowContainer != value) {
            alwaysShowContainer = value;
            invalidateSelf();
        }
        return this;
    }

    public void setSelected(boolean value, boolean animated) {
        if (selected == value) {
            if (animated) {
                return;
            }
            if (selectShape == (value ? 1f : 0f)) {
                return;
            }
        }
        selected = value;
        float target = value ? 1f : 0f;
        if (animated) {
            selectShapeSpring.target = target;
            selectContainerSpring.target = target;
        } else {
            selectShapeSpring.snap(target);
            selectContainerSpring.snap(target);
            selectShape = target;
            selectContainer = target;
            notifyProgress();
        }
        invalidateSelf();
    }

    public void setPressedState(boolean value) {
        if (pressed == value) {
            return;
        }
        pressed = value;
        pressShapeSpring.target = value ? 1f : 0f;
        invalidateSelf();
    }

    private void notifyProgress() {
        if (onProgressChanged != null) {
            onProgressChanged.run();
        }
    }

    private static float clamp01(float v) {
        return Math.max(0f, Math.min(1f, v));
    }

    public float getCornerRadius() {
        Rect bounds = getBounds();
        float insetY = this.insetY < 0f ? inset : this.insetY;
        float max = Math.max(0f, Math.min(bounds.width() - inset * 2f, bounds.height() - insetY * 2f) / 2f);
        // Rest shape → selected shape → pressed shape, each clamped to what the bounds allow.
        return Math.max(0f, Math.min(max, AndroidUtilities.lerp(
                AndroidUtilities.lerp(max, Math.min(selectedRadius, max), selectShape),
                Math.min(pressedRadius, max), pressShape)));
    }

    @Override
    public boolean onStateChange(int[] state) {
        boolean hasPressed = false;
        boolean hasEnabled = false;
        for (int s : state) {
            if (s == STATE_PRESSED) {
                hasPressed = true;
            } else if (s == STATE_ENABLED) {
                hasEnabled = true;
            }
        }
        // Press feedback needs pressed AND enabled (the app's onStateChange) — a disabled
        // button must not ripple.
        setPressedState(hasPressed && hasEnabled);
        return ripple.setState(state);
    }

    @Override
    public void setHotspot(float x, float y) {
        ripple.setHotspot(x, y);
    }

    @Override
    public boolean setVisible(boolean visible, boolean restart) {
        ripple.setVisible(visible, restart);
        return super.setVisible(visible, restart);
    }

    @Override
    protected void onBoundsChange(Rect bounds) {
        super.onBoundsChange(bounds);
        updateRippleBounds();
    }

    private void updateRippleBounds() {
        Rect bounds = getBounds();
        int insetX = Math.round(inset);
        int insetY = Math.round(this.insetY < 0f ? inset : this.insetY);
        rippleBounds.set(bounds.left + insetX, bounds.top + insetY, bounds.right - insetX, bounds.bottom - insetY);
        if (rippleBounds.width() < 0 || rippleBounds.height() < 0) {
            rippleBounds.setEmpty();
        }
        ripple.setBounds(rippleBounds);
    }

    @Override
    public void jumpToCurrentState() {
        pressShapeSpring.snap(pressed ? 1f : 0f);
        ripple.jumpToCurrentState();
        notifyProgress();
        invalidateSelf();
    }

    private boolean prepareShape(Rect bounds) {
        rect.set(bounds);
        float insetY = this.insetY < 0f ? inset : this.insetY;
        rect.inset(inset, insetY);
        return !rect.isEmpty();
    }

    // The inner pair relaxes back to the full radius as the selection completes (the app's
    // getInnerRadius): at rest a segment's seam reads 8 dp, fully selected it reads as one pill.
    private float getInnerRadius(float corner) {
        if (innerSide == 0) {
            return corner;
        }
        return Math.max(0f, Math.min(corner,
                AndroidUtilities.lerp(Math.min(innerRadius, corner), corner, selectShape)));
    }

    @Override
    public void invalidateDrawable(Drawable who) {
        invalidateSelf();
    }

    @Override
    public void scheduleDrawable(Drawable who, Runnable what, long when) {
        scheduleSelf(what, when);
    }

    @Override
    public void unscheduleDrawable(Drawable who, Runnable what) {
        unscheduleSelf(what);
    }

    @Override
    public void draw(Canvas canvas) {
        long now = SystemClock.elapsedRealtime();
        float dt = lastFrame == 0 ? 0.016f : (now - lastFrame) / 1000f;
        lastFrame = now;
        // The app's springs choreograph themselves and notify per tick; ours step in draw — a
        // frame-granular notify carries the same information to a wearing view. The progress
        // fields read the stepped values here: the app's spring callbacks write them per tick,
        // and without this copy they freeze at the last non-animated set (the walk's
        // stuck-bright toggle, the never-morphing shape, the never-drawing dot).
        boolean stepped = pressShapeSpring.step(dt);
        stepped |= selectShapeSpring.step(dt);
        stepped |= selectContainerSpring.step(dt);
        pressShape = pressShapeSpring.value;
        selectShape = selectShapeSpring.value;
        selectContainer = clamp01(selectContainerSpring.value);
        if (stepped) {
            notifyProgress();
        }

        if (!prepareShape(getBounds())) {
            return;
        }
        float corner = getCornerRadius();
        float inner = getInnerRadius(corner);
        int glassStyle = glassFill != null && !GlassBackdrop.landscapeLook
                ? PlayerConfig.effectiveGlassStyle() : PlayerConfig.GLASS_MD3;
        if (glassStyle != PlayerConfig.GLASS_MD3) {
            // The glass stands in for both state layers: one tinted, refracting fill shaped by
            // the same morphing corner the flat draws use (no segment shape wears glass —
            // innerSide has no callers). Ripple, outline and dot draw over it below unchanged.
            glassFill.setLiquidStyle(glassStyle == PlayerConfig.GLASS_LIQUID);
            glassFill.setShape(Math.round(rect.left), Math.round(rect.top),
                    Math.round(rect.right), Math.round(rect.bottom), corner, corner);
            int rest = glassTint != 0 ? glassTint : contentColor;
            int tint = glassTintSelected != 0
                    ? ColorUtils.blendARGB(rest, glassTintSelected, selectContainer) : rest;
            glassFill.setTint(tint, GlassFillDrawable.TINT_ALPHA);
            // Phase 146: the pinned-plain capsules draw the body with the uniform zeroed no
            // matter what the treatment's tint computes (the setGlassTint feeds on the main
            // screen retired, so this also stops the contentColor fallback from washing the
            // capsule white). The per-draw call is free — the setter's changed-check only
            // marks a re-record when the state actually moved.
            glassFill.setTintGovernor(capsulePlain ? Boolean.FALSE : null);
            if (glassBackdrop != null && getCallback() instanceof View) {
                // Walk r4: the wearing view joins the backdrop's owner registry (the record's
                // owner invalidates redraw this treatment through it) — the ES is always worn
                // as a background, so the callback is the view whose draw runs this drawable.
                glassBackdrop.registerOwner((View) getCallback());
                glassBackdrop.offsetOf((View) getCallback(), glassOffset);
                glassFill.setSourceOffset(glassOffset[0], glassOffset[1]);
            }
            glassFill.draw(canvas);
        } else {
            float containerShare = alwaysShowContainer ? 1f : selectContainer;
            if (containerShare > 0f && containerColor != 0) {
                containerPaint.setColor(containerColor);
                containerPaint.setAlpha((int) (containerPaint.getAlpha() * containerShare * alpha / 255f));
                drawShape(canvas, corner, inner, containerPaint);
            }
            if (selectContainer > 0f && selectedContainerColor != 0) {
                containerPaint.setColor(selectedContainerColor);
                containerPaint.setAlpha((int) (containerPaint.getAlpha() * selectContainer * alpha / 255f));
                drawShape(canvas, corner, inner, containerPaint);
            }
        }
        if (contentColor != 0) {
            int saved = canvas.save();
            canvas.clipPath(buildShape(corner, inner));
            ripple.draw(canvas);
            canvas.restoreToCount(saved);
        }
        if (outlineColor != 0) {
            float halfStroke = outlinePaint.getStrokeWidth() / 2f;
            rect.inset(halfStroke, halfStroke);
            outlinePaint.setColor(outlineColor);
            outlinePaint.setAlpha((int) (Color.alpha(outlineColor) * alpha / 255f));
            float r = Math.max(0f, corner - halfStroke);
            canvas.drawRoundRect(rect, r, r, outlinePaint);
            rect.inset(-halfStroke, -halfStroke);
        }
        if (dotColor != 0 && selectContainer > 0f) {
            dotPaint.setColor(dotColor);
            dotPaint.setAlpha((int) (Color.alpha(dotColor) * selectContainer * alpha / 255f));
            canvas.drawCircle(rect.centerX(), rect.centerY() + dotOffset,
                    dpf2(2f) * (selectContainer * 0.5f + 0.5f), dotPaint);
        }

        boolean animating = !pressShapeSpring.settled() || !selectShapeSpring.settled()
                || !selectContainerSpring.settled();
        if (animating) {
            // Keep asking for frames until the springs settle, exactly like MorphButton's loop.
            if (getCallback() instanceof View) {
                ((View) getCallback()).postInvalidateOnAnimation();
            }
        } else {
            lastFrame = 0;
        }
    }

    private void drawShape(Canvas canvas, float corner, float inner, Paint paint) {
        if (innerSide == 0 || inner == corner) {
            canvas.drawRoundRect(rect, corner, corner, paint);
        } else {
            canvas.drawPath(buildShape(corner, inner), paint);
        }
    }

    private Path buildShape(float corner, float inner) {
        float left = innerSide == 1 ? inner : corner;
        float right = innerSide == 2 ? inner : corner;
        radii[0] = radii[1] = radii[6] = radii[7] = left;
        radii[2] = radii[3] = radii[4] = radii[5] = right;
        shapePath.rewind();
        shapePath.addRoundRect(rect, radii, Path.Direction.CW);
        return shapePath;
    }

    @Override
    public void setAlpha(int value) {
        alpha = value;
        ripple.setAlpha(value);
        invalidateSelf();
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
        // The app's is a no-op too — colours arrive through setColors, not a filter.
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }

    @Override
    public boolean isStateful() {
        return true;
    }
}
