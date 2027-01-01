package crescendo.player;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RecordingCanvas;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.view.View;

import com.exteragram.messenger.GlassOutlineStyle;

import org.telegram.messenger.AndroidUtilities;

import java.lang.ref.WeakReference;

/**
 * Phase 121's glass fill: the app's {@code BlurredBackgroundDrawableRenderNode} reduced to the
 * surfaces we wear. Two RenderNodes — the fill node samples the shared {@link GlassBackdrop}
 * (its RenderEffect is the {@link LiquidGlassEffect} refraction when liquid is allowed, or a
 * plain tint over the blurred backdrop for the Frosted tier, exactly the app's own
 * {@code liquidGlassEffect == null} branch), the main node clips the result to the shape and
 * draws the rim strokes on top — GLARE (the app's default rim, boosted for the soft backdrop:
 * top white 30%, bottom white 20%, 1.1 dp),
 * SOLID (one full divider ring) or none, following exteraGram's own glass-edge setting
 * ({@code ExteraConfig.getGlassOutlineStyle()}, walk r4; HIDDEN additionally puts a compositing
 * layer on the fill node like the app's {@code updateFillCompositingLayer}). The nine-patch,
 * bitmap-source and provider machinery the
 * app's 938-line drawable drags along are dropped: our colours arrive directly, our shapes are
 * the left/right radius pair every button already carries.
 *
 * <p>Fallback ladder, each drawn by this class without a crash path: no liquid effect (below
 * API 33, or {@link #shaderBroken} once a RuntimeShader was refused) → Frosted; a software
 * canvas → the flat tint fill (a RenderNode composite is impossible there — the
 * {@code KawarpField.draw} lesson). The MD3 stop never constructs this drawable at all.
 */
final class GlassFillDrawable extends Drawable {

    /**
     * Session-wide: one RuntimeShader refusal (a driver without AGSL ray-tracing support, say)
     * demotes every glass surface to Frosted for the process — constructing the shader again
     * would only throw again. Read by {@code PlayerConfig.effectiveGlassStyle} for the §6 ladder.
     */
    static boolean shaderBroken;

    /**
     * The glass multiplier the tint rides. The app's provider uses 0.85 — calibrated for its
     * sharp backdrop content (page text, chat bubbles); our backdrop is the warp's soft
     * gradient. The walk's history: 0.55 (the r2 pick — 0.85 erased the field's motion
     * entirely), then 0.3 on the r15 walk's call ("turn its effect down a little more so the
     * actual background is more visible") — the tint is a wash over the field, and the
     * field is the show. A recorded divergence from the reference's constant, measured twice.
     */
    static final float TINT_ALPHA = 0.3f;
    // The play pill's wash (Phase 146): the tinted state's accent wash on the pill and the
    // trio's activation. The reader's "a little less" landed at 0.22 and walked fully back
    // to the glass multiplier (walk r2: "increase the alpha on the button colors back up") —
    // the constant stays the dial, now riding TINT_ALPHA's own value.
    static final float PILL_TINT_ALPHA = 0.30f;
    // The active dots' reduced accent (Phase 146): the tinted state's shuffle/repeat dot at
    // the same "a little less"; the untinted state draws the dot in the icon role instead.
    static final float DOT_TINT_ALPHA = 0.85f;

    /**
     * §AQ: the canvas tint drop's live state, driven by the sheet's ambient frames. While a
     * canvas is up with the drop option on, the tint is deactivated "in like the settings
     * do temporarily" — the switch reads OFF (the exact off-path look, the washes' governor
     * zero included), and everything returns when the canvas stops drawing. Static: the
     * governor computations read it inside their owners' draw passes.
     */
    private static volatile boolean tintDropActive;

    static boolean isTintDropActive() {
        return tintDropActive;
    }

    static void setTintDropActive(boolean active) {
        tintDropActive = active;
    }
    /** The app's refraction band default, clamped to a fifth of the shorter side at draw. */
    private static final int DEFAULT_THICKNESS_DP = 11;
    private static final float INTENSITY = 0.75f;
    private static final float INDEX = 1.5f;
    /**
     * The GLARE rim: the app's shadow depth plus the glare lines, on the reader's trial call
     * (r15 — "keep the glare lines, let's try it out"). The walk's arc: the app's rim reads
     * against sharp PDF content; on our soft field the boosted lines alone read as a hard
     * white line (r13 took the top, r14's walk flagged the bottom) — what the app's edge
     * actually carries besides the lines is the shadow layer (2.667 dp blur, 0.85 dp drop,
     * 12.5% black), which is depth, not a line. The shadow ports as a blurred stroke band
     * drawn under the fill (setShadowLayer is text-only on a hardware canvas); the bands
     * ride at the r11 boost and the trial decides their fate. SOLID keeps its divider ring;
     * HIDDEN stays bare.
     */
    private static final float GLARE_TOP_ALPHA = 0.30f;
    private static final float GLARE_BOTTOM_ALPHA = 0.20f;
    private static final float GLARE_WIDTH_DP = 1.1f;
    /** The app's shadow layer, as a blurred stroke band: radius 2.667 dp, drop 0.85 dp, 12.5% black. */
    private static final float GLARE_SHADOW_RADIUS_DP = 2.667f;
    private static final float GLARE_SHADOW_DROP_DP = 0.85f;
    private static final int GLARE_SHADOW_COLOR = 0x20000000;
    private static final float GLARE_SHADOW_STROKE_DP = 4f;
    /**
     * The Frosted tier's blur (walk r15, r18): the backdrop's 2 dp pre-blur was lost with the
     * shared node (r6), which left Frosted drawing the raw field — near-identical to Liquid,
     * the reader's "they all look the same". The blur lives on the fill node itself, at the
     * top of the app's simple-path range (8..24 dp): the field is already a soft gradient,
     * so only a heavy smear separates the tier from Liquid's sharp refraction — and even
     * then the two converge over the field's quiet areas, where there is no structure for
     * either to treat differently (the walk's physics note).
     */
    private static final float FROSTED_BLUR_DP = 24f;
    /**
     * The differentiation base (walk r18): the hand-drawn Glass capsule's dark track
     * (0x1A000000) scaled down — a whisper of dark inside every engine surface, so the
     * buttons and the bar read as their own objects against the field (the reader's "just a
     * little to differentiate everything"). Drawn over the backdrop sample, under the tint;
     * the loaded-amount indicator draws after it and is untouched by it.
     *
     * <p>Phase 137's final shape (walk r1, 2026-11-16): the computed flat-state body the
     * first cut shipped — Apple's polarity law behind a busyness gate — is OUT on the
     * reader's live verdict ("the buttons just look gray… i dont want anything that snaps on
     * when the song is paused"): the body is this one constant, raised from the r18 4% to 8%
     * so it reads a touch more visible in every situation the physics allow (the dark veil
     * defines the pill against the field and on light surfaces; over pure black nothing can
     * show without being gray, so the rim keeps that case). No state terms, no polarity
     * terms — nothing ties to pause/play, and this alpha is the walk's dial.
     */
    private static final int GLASS_BASE_COLOR = 0x14000000;
    /**
     * Phase 137 walk r2 (2026-11-16, the reader's pick): a faint constant white veil beside
     * the black one, for the case the black whisper cannot reach — pure black. A white veil
     * is self-gating by compositing physics: over a backdrop brighter than its own result it
     * is invisible, over a darker one it lifts the pixels toward itself — so on Amoled the
     * buttons gain a faint dark-glass body (≈rgb(15) over pure black, far fainter than the
     * rgb(38–48) fill the reader rejected as gray), on the bright surfaces the look the
     * reader just approved is untouched (≈+1 step over white), and a colourful field only
     * takes a whisper of milk in its darkest patches. No state, no gates — the same
     * never-snaps law as the whisper. The alpha is the walk's dial next to 0x14.
     */
    private static final int GLASS_LIFT_COLOR = 0x0FFFFFFF;
    /**
     * Phase 137 Part C: the soft wide shadow — the material's own fourth layer (the Cusick
     * teardown; Apple "increases its shadow to maintain legibility" over plain backgrounds).
     * Wide and quiet where the GLARE band is tight and dark: ≈7 dp blur at ≈19% black, 2 dp
     * drop (the plan's 6–8 dp / 18–22% band, glasswork's shadow layer and Apple's regular
     * variant agreeing). Constant on GLARE rims — walk r1 stripped the first cut's
     * flat/light/tint-off gates with the body's state machinery (the reader wants changes
     * that help "in all situations", never one that switches with playback); the rim gate
     * stays, because the edges selector's Off/Solid still means bare edges.
     */
    private static final float WIDE_SHADOW_RADIUS_DP = 7f;
    private static final float WIDE_SHADOW_DROP_DP = 2f;
    private static final int WIDE_SHADOW_COLOR = 0x30000000;
    private static final float WIDE_SHADOW_STROKE_DP = 4f;
    /**
     * The host's own glass-edge setting (exteraGram Appearance → glass outline: GLARE / SOLID /
     * HIDDEN), re-read per record so a live flip lands on the next frame. Both compile jars
     * carry {@code com.exteragram.messenger.ExteraConfig.getGlassOutlineStyle} and
     * {@code GlassOutlineStyle} at the same FQN (javap-verified on the frozen 12 jar and the
     * 13.1.1 target — the compat pass would fail an absent class, so the direct reference is
     * safe); the catch only keeps an unexpected host on GLARE, the pre-r4 look.
     */
    private static GlassOutlineStyle outlineStyle = GlassOutlineStyle.GLARE;

    private static GlassOutlineStyle outlineStyle() {
        // The reader's own override (walk r19): Off/Solid/Glare pin the rim; Follow reads
        // extera's own glass-edge setting — the pre-r19 behaviour, the catch's GLARE fallback.
        int edges = PlayerConfig.getGlassEdges();
        if (edges == PlayerConfig.EDGES_OFF) {
            return GlassOutlineStyle.HIDDEN;
        }
        if (edges == PlayerConfig.EDGES_SOLID) {
            return GlassOutlineStyle.SOLID;
        }
        if (edges == PlayerConfig.EDGES_GLARE) {
            return GlassOutlineStyle.GLARE;
        }
        try {
            GlassOutlineStyle style = com.exteragram.messenger.ExteraConfig.getGlassOutlineStyle();
            if (style != null) {
                outlineStyle = style;
            }
        } catch (Throwable ignored) {
        }
        return outlineStyle;
    }

    /**
     * How far beyond the button the fill samples the backdrop (the app's blur-outset idea).
     * The rim's refraction pulls backdrop from past the button's own edge — without the
     * fringe it would read the node's boundary instead of the field behind it.
     */
    private static final int SAMPLE_OUTSET_DP = 8;

    private final GlassBackdrop source;
    private final RenderNodeHolder nodes = new RenderNodeHolder();
    private LiquidGlassEffect liquidGlassEffect;
    /** Whether the effective style is Liquid — a Frosted stop never builds the effect. */
    private boolean liquidStyle;
    /**
     * The per-fill tint governor (Phase 146): {@code null} rides the global tint switch
     * exactly as before — the queue sheet's pills keep today's switch-gated wash through it.
     * A set value is the caller's own flag: {@code FALSE} pins the fill plain in every state
     * (the main-screen capsules whose wash died, the bar's tint-Off capsule), {@code TRUE}
     * draws the tint (the bar's tint-On capsule). The plain state rides the same
     * uniform-zeroing path the global off uses — never the alpha-0 early-return in draw,
     * which would kill the glass body the plain state must keep showing.
     */
    private Boolean tintGovernor;
    private boolean renderNodeInvalidated = true;
    /** The sample fringe, in pixels. */
    private final int pad;
    /**
     * Background mode: when attached to a view the drawable follows its bounds (the view's
     * background machinery calls {@link #onBoundsChange}) and derives its own backdrop offset
     * from the owner's live position — the pill needs no per-frame help. Surfaces that morph
     * per frame (MorphButton, the ES treatments) drive {@link #setShape} themselves instead.
     */
    private WeakReference<View> owner;
    private float cornerLeft = -1f;
    private float cornerRight = -1f;
    private final int[] ownerOffset = new int[2];

    private final Rect bounds = new Rect();
    /** Corner radii in the MorphButton/ES order: TL, TR, BR, BL — always the left/right pair. */
    private final float[] radii = new float[8];
    /** The button's own shape, at (0,0) — the glare rides it inside the padded node. */
    private final Path outlinePath = new Path();
    /** The same shape seated {@link #pad} into the padded node — the main node's outline clip. */
    private final Path nodeOutlinePath = new Path();
    private final Outline outline = new Outline();
    private final Paint glareTop = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glareBottom = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** The SOLID rim: one full ring in the theme's divider colour, at the GLARE width. */
    private final Paint glareFull = new Paint(Paint.ANTI_ALIAS_FLAG);
    /**
     * The GLARE depth band: the app's shadow layer as a blurred stroke (setShadowLayer is
     * text-only on a hardware canvas, and the band needs to render). Fixed radius, built once.
     */
    private final Paint glareShadow = new Paint(Paint.ANTI_ALIAS_FLAG);
    /**
     * Phase 137 Part C: the wide soft shadow, the same blurred-stroke idiom at Part C's own
     * constants — built once here, drawn in the main record beside the GLARE band, gated to
     * flat light backdrops with the tint off (see the constant's javadoc for the gate's why).
     */
    private final Paint wideShadow = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** The differentiation base: the Glass capsule's dark track at a whisper (walk r18). */
    private final Paint glassBase = new Paint(Paint.ANTI_ALIAS_FLAG);
    /**
     * The white lift veil (walk r2): the self-gating counterpart to {@code glassBase} —
     * both constants, drawn in that order, so the bright look the reader approved rides
     * the black whisper alone and pure black gains the faint body.
     */
    private final Paint glassLift = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint flatPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int backgroundColor;
    private float sourceOffsetX;
    private float sourceOffsetY;

    GlassFillDrawable(GlassBackdrop source) {
        this.source = source;
        pad = AndroidUtilities.dp(SAMPLE_OUTSET_DP);
        glareTop.setStyle(Paint.Style.STROKE);
        glareTop.setStrokeWidth(AndroidUtilities.dpf2(GLARE_WIDTH_DP));
        glareTop.setColor(Color.WHITE);
        glareTop.setAlpha(Math.round(255f * GLARE_TOP_ALPHA));
        glareBottom.setStyle(Paint.Style.STROKE);
        glareBottom.setStrokeWidth(AndroidUtilities.dpf2(GLARE_WIDTH_DP));
        glareBottom.setColor(Color.WHITE);
        glareBottom.setAlpha(Math.round(255f * GLARE_BOTTOM_ALPHA));
        glareFull.setStyle(Paint.Style.STROKE);
        glareFull.setStrokeWidth(AndroidUtilities.dpf2(GLARE_WIDTH_DP));
        glareFull.setColor(Color.WHITE);
        glareShadow.setStyle(Paint.Style.STROKE);
        glareShadow.setStrokeWidth(AndroidUtilities.dpf2(GLARE_SHADOW_STROKE_DP));
        glareShadow.setColor(GLARE_SHADOW_COLOR);
        glareShadow.setMaskFilter(new android.graphics.BlurMaskFilter(
                AndroidUtilities.dpf2(GLARE_SHADOW_RADIUS_DP),
                android.graphics.BlurMaskFilter.Blur.NORMAL));
        wideShadow.setStyle(Paint.Style.STROKE);
        wideShadow.setStrokeWidth(AndroidUtilities.dpf2(WIDE_SHADOW_STROKE_DP));
        wideShadow.setColor(WIDE_SHADOW_COLOR);
        wideShadow.setMaskFilter(new android.graphics.BlurMaskFilter(
                AndroidUtilities.dpf2(WIDE_SHADOW_RADIUS_DP),
                android.graphics.BlurMaskFilter.Blur.NORMAL));
        glassBase.setColor(GLASS_BASE_COLOR);
        glassLift.setColor(GLASS_LIFT_COLOR);
    }

    /** The view's root-space offset; the shape's own offset rides {@code bounds} at record time. */
    void setSourceOffset(float x, float y) {
        if (sourceOffsetX != x || sourceOffsetY != y) {
            sourceOffsetX = x;
            sourceOffsetY = y;
            renderNodeInvalidated = true;
        }
    }

    /**
     * The shape, in the drawing view's local coordinates. Every surface is a left/right radius
     * pair — the pill morph, the ES shapes and the uniform pill alike — so one pair is the
     * whole shape API; the shader clamps a side's pair to the height itself.
     */
    void setShape(int left, int top, int right, int bottom, float radiusLeft, float radiusRight) {
        if (bounds.left == left && bounds.top == top && bounds.right == right
                && bounds.bottom == bottom && radii[0] == radiusLeft && radii[2] == radiusRight) {
            return;
        }
        bounds.set(left, top, right, bottom);
        radii[0] = radii[1] = radiusLeft;
        radii[2] = radii[3] = radiusRight;
        radii[4] = radii[5] = radiusRight;
        radii[6] = radii[7] = radiusLeft;
        int width = bounds.width();
        int height = bounds.height();
        outlinePath.rewind();
        outlinePath.addRoundRect(0f, 0f, width, height, radii, Path.Direction.CW);
        nodeOutlinePath.rewind();
        nodeOutlinePath.addRoundRect(pad, pad, pad + width, pad + height, radii, Path.Direction.CW);
        nodes.shape(width + pad * 2, height + pad * 2, nodeOutlinePath, outline);
        renderNodeInvalidated = true;
    }

    /** The control tint at the glass multiplier; a zero alpha surface keeps its flat look. */
    void setTint(int color, float alphaMultiplier) {
        int tint = (color & 0x00FFFFFF)
                | (Math.max(0, Math.min(255, Math.round(255f * alphaMultiplier))) << 24);
        if (tint != backgroundColor) {
            backgroundColor = tint;
            renderNodeInvalidated = true;
        }
    }

    /**
     * The per-fill governor (Phase 146); {@code null} hands the gate back to the global
     * switch. A flip marks the record dirty so the next draw re-records under the new state
     * — the sheet's onConfigChanged re-ink rides this, no per-frame churn on unchanged calls.
     */
    void setTintGovernor(Boolean governed) {
        boolean changed = tintGovernor == null ? governed != null
                : !tintGovernor.equals(governed);
        if (changed) {
            tintGovernor = governed;
            renderNodeInvalidated = true;
        }
    }

    /** §AQ: the queue pills' exemption — the reader's locked scope keeps their tint under
     *  the drop (the drop only multiplies the global switch, never an explicit governor). */
    private boolean tintDropExempt;

    void setTintDropExempt(boolean exempt) {
        tintDropExempt = exempt;
    }

    /** The fill's tint gate (Phase 146): the per-instance governor when set, else the switch.
     *  §AQ: the switch path also folds the canvas drop — while a canvas is up with the drop
     *  option on, the switch reads OFF and the fill draws plain over the body, the exact
     *  settings-off look (the queue pills' exemption keeps their tint). */
    boolean isTinted() {
        if (tintGovernor != null) {
            return tintGovernor;
        }
        if (tintDropExempt) {
            return PlayerConfig.isGlassTintEnabled();
        }
        return PlayerConfig.isGlassTintEnabled() && !tintDropActive;
    }

    /** Whether the effective style wants refraction; a Frosted stop re-records as plain. */
    void setLiquidStyle(boolean liquid) {
        liquidStyle = liquid && android.os.Build.VERSION.SDK_INT >= 33;
        renderNodeInvalidated = true;
    }

    /** The backdrop moved (or a traversal wants one): the fill re-records on its next draw. */
    void invalidateDisplayList() {
        renderNodeInvalidated = true;
    }

    /**
     * Walk r6: the fill re-records right here, inside the owner's own draw pass — the same
     * record context as the raster view whose field flows smoothly, with the backdrop content
     * drawn straight in ({@code GlassBackdrop.drawContent}) instead of referenced through the
     * shared child node. The r4 rate probe had the UI thread doing everything per warp frame
     * while the capsule still stepped; the external re-record (r3) and the owner invalidates
     * (r4) both failed to move the content through the node chain, so the chain is gone.
     */
    private void recordInPass() {
        nodes.updateDisplayList(this);
        renderNodeInvalidated = false;
    }

    /** Background mode: wear this drawable on {@code view} at the given corner radii. */
    void attachTo(View view, float radiusLeft, float radiusRight) {
        owner = new WeakReference<>(view);
        cornerLeft = radiusLeft;
        cornerRight = radiusRight;
    }

    @Override
    protected void onBoundsChange(Rect bounds) {
        super.onBoundsChange(bounds);
        if (owner != null && cornerLeft >= 0f) {
            setShape(bounds.left, bounds.top, bounds.right, bounds.bottom, cornerLeft, cornerRight);
        }
    }

    @Override
    public void draw(Canvas canvas) {
        if (owner != null) {
            View v = owner.get();
            if (v != null) {
                // Walk r4: the owner view joins the backdrop's registry (its invalidate is
                // what re-records this fill through a traversal that drew it).
                source.registerOwner(v);
                source.offsetOf(v, ownerOffset);
                setSourceOffset(ownerOffset[0], ownerOffset[1]);
            }
        }
        if (bounds.isEmpty() || Color.alpha(backgroundColor) == 0) {
            return;
        }
        if (!canvas.isHardwareAccelerated()) {
            // exteraGram hands the sheet a software canvas sometimes (the KawarpField.draw
            // lesson): a RenderNode composite there is impossible, so draw the flat fill —
            // the constant body (Phase 137 walks r1+r2: the black whisper, then the white
            // lift veil — the software tier agrees with Liquid and Frosted instead of
            // showing the tint alone), then the tint wash over it when the switch is on —
            // the record's own order, backdrop → body → tint.
            flatPaint.setColor(GLASS_BASE_COLOR);
            canvas.drawRoundRect(bounds.left, bounds.top, bounds.right, bounds.bottom,
                    radii[0], radii[2], flatPaint);
            flatPaint.setColor(GLASS_LIFT_COLOR);
            canvas.drawRoundRect(bounds.left, bounds.top, bounds.right, bounds.bottom,
                    radii[0], radii[2], flatPaint);
            if (isTinted() && Color.alpha(backgroundColor) != 0) {
                flatPaint.setColor(backgroundColor);
                canvas.drawRoundRect(bounds.left, bounds.top, bounds.right, bounds.bottom,
                        radii[0], radii[2], flatPaint);
            }
            return;
        }
        // r6: every owner draw carries a fresh record — the content is the point now.
        recordInPass();
        canvas.save();
        // The node is the padded shape; the button's own top-left sits pad into it.
        canvas.translate(bounds.left - pad, bounds.top - pad);
        canvas.drawRenderNode(nodes.main);
        canvas.restore();
    }

    /**
     * Builds the effect on first liquid use — construction is the one throw point (the
     * KawarpField rule), and a refusal demotes the whole process to Frosted.
     */
    private void ensureLiquid() {
        if (liquidGlassEffect != null || shaderBroken) {
            return;
        }
        try {
            liquidGlassEffect = new LiquidGlassEffect(nodes.fill);
        } catch (Throwable t) {
            shaderBroken = true;
            android.util.Log.w("Crescendo", "liquid glass shader refused, demoting to frosted - " + t);
        }
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }

    @Override
    public void setAlpha(int alpha) {
    }

    @Override
    public void setColorFilter(android.graphics.ColorFilter colorFilter) {
    }

    /**
     * The RenderNode pair and its recording. Kept together so the two node fields (and the
     * RecordingCanvas/RenderEffect calls around them) stay inside one class — a device below
     * the glass ladder never loads it, which keeps the API-29 surface off the soft-fallback
     * path's verification.
     */
    private static final class RenderNodeHolder {
        final RenderNode main = new RenderNode("CrescendoGlass");
        final RenderNode fill = new RenderNode("CrescendoGlassFill");
        /** The Frosted tier's blur effect, built once (walk r15) — the fill node's other slot. */
        RenderEffect frostedBlur;
        /** The blur's last-applied state (the node call invalidates on write). */
        boolean appliedBlur;

        void shape(int width, int height, Path outlineShape, Outline outline) {
            main.setPosition(0, 0, width, height);
            fill.setPosition(0, 0, width, height);
            outline.setConvexPath(outlineShape);
            main.setOutline(outline);
            main.setClipToOutline(true);
            main.setClipToBounds(true);
        }

        void updateDisplayList(GlassFillDrawable d) {
            int width = d.bounds.width();
            int height = d.bounds.height();
            int pad = d.pad;
            // The sample region: the button's absolute rect in the root's space, outset by
            // the fringe so the rim's refraction reads real backdrop past the button's edge.
            float ox = d.bounds.left + d.sourceOffsetX - pad;
            float oy = d.bounds.top + d.sourceOffsetY - pad;
            // The host's glass-edge setting, per record so a live flip lands next frame.
            GlassOutlineStyle style = outlineStyle();

            // The tint switch (walk r10): off = plain glass — the foreground uniform at alpha
            // 0 for Liquid, no overlay for Frosted. MD3 never builds this drawable, so the
            // row's lock there needs no gate here. Read at draw time like the effective style.
            // Phase 146: the gate is per-fill now — the governor when the caller set one, the
            // global switch otherwise (the queue's pills keep their switch-gated wash).
            boolean tinted = d.isTinted();

            if (d.liquidStyle) {
                d.ensureLiquid();
            }
            // The Frosted tier's blur (walk r15): the fill node's own RenderEffect — the
            // shader owns the slot on Liquid, so the two swap only on a tier change (the
            // node call invalidates on write). This is the backdrop pre-blur the shared
            // node used to carry, restored at the app's simple-path strength.
            if (d.liquidGlassEffect != null) {
                if (appliedBlur) {
                    d.liquidGlassEffect.reattach();
                    appliedBlur = false;
                }
            } else if (!appliedBlur) {
                if (frostedBlur == null) {
                    frostedBlur = RenderEffect.createBlurEffect(
                            AndroidUtilities.dpf2(FROSTED_BLUR_DP),
                            AndroidUtilities.dpf2(FROSTED_BLUR_DP),
                            android.graphics.Shader.TileMode.CLAMP);
                }
                fill.setRenderEffect(frostedBlur);
                appliedBlur = true;
            }
            // HIDDEN wears a compositing layer on the fill node (the app's
            // updateFillCompositingLayer, BlurredBackgroundDrawableRenderNode.java:63-64) —
            // the refracted fill keeps its own GPU layer with no rim over it. Applied only on
            // a change: the node call invalidates the node, and this runs per record.
            boolean compositing = style == GlassOutlineStyle.HIDDEN
                    && android.os.Build.VERSION.SDK_INT >= 31;
            if (compositing != appliedCompositing) {
                appliedCompositing = compositing;
                fill.setUseCompositingLayer(compositing, null);
            }
            RecordingCanvas fillCanvas = fill.beginRecording();
            if (d.liquidGlassEffect != null) {
                // The thickness clamp runs on the button's own size, the app's minSide/5.
                int thickness = Math.max(
                        Math.min(AndroidUtilities.dp(DEFAULT_THICKNESS_DP),
                                Math.min(width, height) / 5), 1);
                // The glass shape seats pad into the padded node, the button's own radii.
                // The tint switch zeroes the foreground so srcOver passes the refracted
                // backdrop through untouched; the Frosted overlay follows the same gate.
                d.liquidGlassEffect.update(pad, pad, pad + width, pad + height,
                        d.radii[0], d.radii[2], d.radii[4], d.radii[6],
                        thickness, INTENSITY, INDEX,
                        tinted ? d.backgroundColor : 0);
            }
            fillCanvas.save();
            fillCanvas.translate(-ox, -oy);
            // r6: the backdrop's content draws straight into this record — no shared node.
            d.source.drawContent(fillCanvas, ox, oy, ox + width + pad * 2, oy + height + pad * 2);
            fillCanvas.restore();
            // The differentiation base (walk r18, Phase 137 walk r1 raised it): the constant
            // whisper of dark inside the glass body, over the sample and under the tint —
            // the surfaces' own shape, drawn at it. The refraction bends it with everything
            // else in the record (the effect reads the node's finished content), which is
            // what keeps it glass. The white lift veil follows it (walk r2) — the pair is
            // the body, self-gating in opposite directions over bright and dark backdrops.
            fillCanvas.save();
            fillCanvas.translate(pad, pad);
            fillCanvas.drawPath(d.outlinePath, d.glassBase);
            fillCanvas.drawPath(d.outlinePath, d.glassLift);
            fillCanvas.restore();
            // Frosted: no effect to tint through, so the colour paints over the blurred
            // backdrop directly — the app's own liquidGlassEffect == null branch. The tint
            // switch gates it with the uniform: off = the blurred backdrop alone.
            if (d.liquidGlassEffect == null && tinted && Color.alpha(d.backgroundColor) != 0) {
                fillCanvas.drawColor(d.backgroundColor);
            }
            fill.endRecording();

            RecordingCanvas mainCanvas = main.beginRecording();
            boolean glare = style != GlassOutlineStyle.SOLID && style != GlassOutlineStyle.HIDDEN;
            if (glare) {
                // Phase 137 Part C: the wide soft shadow rides the GLARE gate alone (the
                // reader's bare-edge call on Off/Solid keeps those rim styles bare) — walk
                // r1 stripped the flat/light/tint gates with the body's state machinery.
                // Drawn first so the tight band sits inside its halo, the way a material's
                // depth layer and its edge highlight stack.
                mainCanvas.save();
                mainCanvas.translate(pad, pad + AndroidUtilities.dpf2(WIDE_SHADOW_DROP_DP));
                mainCanvas.drawPath(d.outlinePath, d.wideShadow);
                mainCanvas.restore();
                // The GLARE depth (walk r15): the app's shadow layer as a blurred stroke band
                // under the fill, biased 0.85 dp down like the app's shadow drop. Its inner
                // half hides under the glass; the outer half reads as the soft edge.
                mainCanvas.save();
                mainCanvas.translate(pad, pad + AndroidUtilities.dpf2(GLARE_SHADOW_DROP_DP));
                mainCanvas.drawPath(d.outlinePath, d.glareShadow);
                mainCanvas.restore();
            }
            mainCanvas.drawRenderNode(fill);
            // The outline clip already confines the node to the button; the fringe exists
            // only as refraction content and never draws.
            mainCanvas.save();
            mainCanvas.translate(pad, pad);
            if (style == GlassOutlineStyle.SOLID) {
                // SOLID: one full ring on the outline in the theme's divider colour (the
                // app's useFullStroke path draws the closed outline with paintStrokeFull),
                // at the same 0.55 dp width its glass provider sets for the GLARE bands.
                d.glareFull.setColor(org.telegram.ui.ActionBar.Theme.getDividerColor(null));
                if (Color.alpha(d.glareFull.getColor()) != 0) {
                    mainCanvas.drawPath(d.outlinePath, d.glareFull);
                }
            } else if (glare) {
                // GLARE: the top band white 30%, the bottom white 20% — the r11 boost, back
                // on trial together with the shadow depth (the reader's r15 call).
                if (Color.alpha(d.glareTop.getColor()) != 0) {
                    mainCanvas.clipRect(0f, 0f, width, glareBand(d.radii[0], d.radii[2], height));
                    mainCanvas.drawPath(d.outlinePath, d.glareTop);
                }
                if (Color.alpha(d.glareBottom.getColor()) != 0) {
                    float band = glareBand(d.radii[4], d.radii[6], height);
                    mainCanvas.clipRect(0f, height - band, width, height);
                    mainCanvas.drawPath(d.outlinePath, d.glareBottom);
                }
            }
            mainCanvas.restore();
            main.endRecording();
        }

        /** The compositing layer's last-applied state (the node call invalidates on write). */
        boolean appliedCompositing;

        /** The rim band's height follows the taller corner it rides, never past half. */
        private static float glareBand(float a, float b, int height) {
            return Math.min(Math.max(a, b), height / 2f);
        }
    }
}
