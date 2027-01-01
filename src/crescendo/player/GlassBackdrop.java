package crescendo.player;

import android.graphics.Canvas;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.Shader;
import android.os.Build;
import android.view.View;

import java.util.ArrayList;
import java.util.WeakHashMap;

/**
 * Phase 121's shared glass backdrop: one source RenderNode that holds a copy of everything
 * behind the portrait buttons — the sheet's flat base colour plus {@link LyricsBackgroundView}'s
 * field — so every glass button can refract the same picture. This is the app's
 * {@code BlurredBackgroundSourceRenderNode} reduced to the one case we own: the app's heavy
 * machinery (GlassEngine, ViewPositionWatcher, the noise suppressor) exists to blur arbitrary
 * scrolling host content, and we already own the backdrop, so none of it is needed.
 *
 * <p>The node carries the blur as its own RenderEffect (the app's simple path,
 * {@code createBlurEffect} set by the caller — the app's chat path instead runs the ¼-res
 * suppressor for arbitrary content). Recording it is a display-list record, all UI thread; the
 * blur and the glass shaders run on the RenderThread at composition.
 *
 * <p><b>Walk r6:</b> the shared node is out of the content path — the fills draw the backdrop
 * straight into their own records inside the owner views' draws ({@link #drawContent}), the
 * same record context as the raster view that flows smoothly. The r5 plain-glass test proved
 * the stepping was the backdrop content's update through the child-node chain: the rate probe
 * had the UI thread running perfectly per warp frame (records, refreshes, owner invalidates)
 * while the capsule still stepped. The node stays only as an inert shell (the blur constant
 * and the {@code setBlur} call site keep their shape); a settled field costs nothing (the
 * owner invalidates ride the warp's moved gate), and the field changes reach the glass through
 * the invalidation the warp's frame clock already performs. Buttons re-record their own fills
 * on their state changes through the same traversal.
 */
final class GlassBackdrop {

    /**
     * The backdrop blur, in pixels. The app's chat path blurs arbitrary content at 6 dp, but
     * our backdrop is the warp — already a soft gradient — and a lens needs structure to
     * bend: a double-smoothed field shifts invisibly under the refraction. 2 dp keeps the
     * vignette and the wash readable through the glass (Frosted still reads soft); the walk
     * tunes it against the animated field.
     */
    static final float BLUR_DP = 2f;

    /**
     * The phase's portrait-only scope: the landscape look keeps today's flat buttons (its
     * controls sit over the cover, which the backdrop does not hold). The sheet writes this
     * wherever the look flips; draw sites read it beside the effective style.
     */
    static boolean landscapeLook;

    private final View root;
    private final LyricsBackgroundView background;
    /**
     * The canvas's page-wide backdrop (§AN): when it is up, the fills refract ITS composite
     * — the ambient base, the video at its current blur stop, the scrim and the melt — the
     * actual pixels behind the buttons, not the field's wash alone (the reader's walk: the
     * reflections "always use the very blurry version (lyrics) background and dont change
     * based on what blur level we are on or the current background"). Drawn as the view
     * itself (its texture ops record like on-screen; the video's RenderEffect rides its
     * own node), at its live position — the same window-diff pattern as the field.
     */
    private CanvasBackdropView canvasBackdrop;
    /**
     * §BD Part 2 walk r2: the landscape cover card. In the non-dock landscape the Row A
     * pills rest ON the card, not on the wash — the backdrop's stack gains it after the
     * canvas backdrop (screen stack = field → stage → card), the same window-diff translate
     * + alpha saveLayer pattern as the two below it. The card's own alpha gates the draw
     * (0 while the stage owns the screen), so the refraction is dynamic both ways with no
     * mode flag. Accepted divergence: a manual draw() carries no outline clip (square
     * corners) — the pills sit ≥6% inside the card, so the corners never enter a sample
     * region.
     */
    private View coverSource;
    /** Inert since r6: nothing draws it — kept so the setBlur call site and the blur constant keep their shape. */
    private final RenderNode node = new RenderNode("CrescendoGlassBackdrop");
    /** The fill census; the fills record themselves in their owners' draws since r6. */
    private final ArrayList<GlassFillDrawable> drawables = new ArrayList<>();
    /**
     * The fill owners, keyed weakly — the views whose display lists draw the fills. Walk r4:
     * re-recording the fill nodes directly (r3) composites in theory but the reader still saw
     * the capsule's colour step, so the record ends by invalidating the owners the way the
     * app's own glass hosts redraw per frame. The invalidates run only inside the warp's
     * moved gate ({@link #markFieldMoved}) — keying them on every record would feed a
     * self-sustaining loop at idle (record → invalidate → traversal → record, forever).
     */
    private final WeakHashMap<View, Boolean> owners = new WeakHashMap<>();
    /** The sheet's base colour, drawn under the field so an uncovered corner samples the sheet. */
    private int flatColor = 0xff1c1b1f;
    /** The window-coordinate diff's reusable pair (the record runs per traversal). */
    private final int[] fieldPos = new int[2];
    private final int[] rootPos = new int[2];
    GlassBackdrop(View root, LyricsBackgroundView background) {
        this.root = root;
        this.background = background;
        background.glassBackdrop = this;
    }

    /** The glass style's blur; a Frosted and a Liquid backdrop share it. */
    void setBlur(float radiusPx) {
        if (Build.VERSION.SDK_INT >= 31) {
            node.setRenderEffect(radiusPx > 0f
                    ? RenderEffect.createBlurEffect(radiusPx, radiusPx, Shader.TileMode.CLAMP)
                    : null);
        }
    }

    void setFlatColor(int color) {
        flatColor = color;
    }

    void add(GlassFillDrawable drawable) {
        drawables.add(drawable);
    }

    /**
     * Registers a view that draws a fill (the flat MorphButton, the view wearing an ES
     * treatment, the pill). Called from the draws, so it is on the hot path: the map's
     * identity key makes a repeat registration free.
     */
    void registerOwner(View view) {
        owners.put(view, Boolean.TRUE);
    }


    /**
     * The warp's frame clock, per tick — the owner invalidates live HERE now, not in the
     * traversal. The r8 rate data showed the root's dispatchDraw running at ~0.8 Hz during
     * playback (the raster's damage does not drive the root's re-record on this host) while
     * the tick ran at full frame rate: every glass refresh rode the traversal, so the capsules
     * stepped at the traversal rate — the walk's "fade to get to that state". Posted from the
     * ANIMATION phase, the invalidates land in the same frame's traversal — the raster's own
     * mechanism — and the loop's checkout (Phase 119) stops them with the field: a settled
     * field costs nothing, and no traversal-side record can feed a self-sustaining loop.
     */
    void onWarpTick() {
        for (View owner : owners.keySet()) {
            owner.invalidate();
        }
    }

    /** The canvas backdrop rides under the buttons whenever it is the visible background. */
    void setCanvasBackdrop(CanvasBackdropView backdrop) {
        this.canvasBackdrop = backdrop;
    }

    /** The cover card rides under the pills whenever it is the visible background (§BD Part 2). */
    void setCoverSource(View source) {
        coverSource = source;
    }

    /**
     * Draws the current background's stack at its live position inside the root, view alpha
     * and all. The position is a window-coordinate diff rather than a layout walk, so the panel
     * slides and the scope re-parents (the field lives inside the lyrics box in that scope)
     * land for free; the record only runs while the sheet is attached and drawing, which is
     * exactly when the coordinates mean anything. §AN: the canvas backdrop, when up, draws
     * OVER the field — the fills refract what the reader actually sees behind the buttons.
     * §AN-walk: the backdrop ALONE read black during the crossfade (its base is the
     * ambient's reveal alpha — mostly transparent while the wash rises and the video's
     * first frame is pending, so the fill showed the sheet's flat colour where the screen
     * shows the warp still running beneath) — the FIELD draws first, the backdrop over it,
     * the exact stack on screen. §BD Part 2: the cover card draws last in the same pattern —
     * in the non-dock landscape the pills rest on it.
     */
    private void drawBackgroundAt(Canvas canvas) {
        background.getLocationInWindow(fieldPos);
        root.getLocationInWindow(rootPos);
        canvas.save();
        canvas.translate(fieldPos[0] - rootPos[0], fieldPos[1] - rootPos[1]);
        float alpha = background.getAlpha();
        int save = alpha < 1f ? canvas.saveLayerAlpha(0, 0, background.getWidth(),
                background.getHeight(), (int) (255f * alpha)) : -1;
        background.drawBackdropContent(canvas);
        if (save >= 0) {
            canvas.restoreToCount(save);
        }
        canvas.restore();
        View source = canvasBackdrop != null
                && canvasBackdrop.getVisibility() == View.VISIBLE ? canvasBackdrop : null;
        if (source == null) {
            return;
        }
        source.getLocationInWindow(fieldPos);
        root.getLocationInWindow(rootPos);
        canvas.save();
        canvas.translate(fieldPos[0] - rootPos[0], fieldPos[1] - rootPos[1]);
        alpha = source.getAlpha();
        save = alpha < 1f ? canvas.saveLayerAlpha(0, 0, source.getWidth(),
                source.getHeight(), (int) (255f * alpha)) : -1;
        source.draw(canvas);
        if (save >= 0) {
            canvas.restoreToCount(save);
        }
        canvas.restore();
        // §BD Part 2 walk r2: the cover card last — in the non-dock landscape the pills rest
        // ON it, so the fill's refraction must read its pixels; the stage hides it by alpha,
        // which is the gate here (0 draws nothing, no mode flag).
        View card = coverSource != null
                && coverSource.getVisibility() == View.VISIBLE ? coverSource : null;
        if (card == null) {
            return;
        }
        alpha = card.getAlpha();
        if (alpha <= 0f) {
            return;
        }
        card.getLocationInWindow(fieldPos);
        root.getLocationInWindow(rootPos);
        canvas.save();
        canvas.translate(fieldPos[0] - rootPos[0], fieldPos[1] - rootPos[1]);
        save = alpha < 1f ? canvas.saveLayerAlpha(0, 0, card.getWidth(),
                card.getHeight(), (int) (255f * alpha)) : -1;
        card.draw(canvas);
        if (save >= 0) {
            canvas.restoreToCount(save);
        }
        canvas.restore();
    }

    /**
     * Draws the backdrop's content — the flat base plus the field's current picture — straight
     * into a fill's record, clipped to the sample region (root-space coordinates). Walk r6: the
     * shared node went away. The r5 plain-glass test proved the stepping is in the backdrop
     * content's path, and the only structural difference from the raster view (which flows) was
     * the record context: the raster re-records inside its own view draw every frame, while the
     * backdrop node was re-recorded outside any view draw and referenced through child-node ops.
     * The fills now draw this directly inside the owner's own draw pass — no shared node, no
     * indirection — at the cost of one warp draw per fill per frame (one AGSL rect, cheap) and
     * the 2 dp pre-blur, which lived on the node (a recorded divergence for the test; if this
     * closes the flow, structure comes back through a per-fill node, not the shared one).
     */
    void drawContent(Canvas canvas, float left, float top, float right, float bottom) {
        if (!canvas.isHardwareAccelerated()) {
            // A software canvas cannot take the warp's RuntimeShader (the KawarpField.draw
            // lesson); the fill drawable has already fallen back to its flat fill.
            return;
        }
        canvas.save();
        canvas.clipRect(left, top, right, bottom);
        canvas.drawColor(flatColor);
        drawBackgroundAt(canvas);
        canvas.restore();
    }

    /**
     * The view's top-left in the root's coordinate space: the offset a glass fill samples the
     * backdrop at. Layout positions plus translations — the panel slides ride along; the
     * open/close morph's scale is accepted divergence (a 300 ms window, the walk watches it).
     */
    void offsetOf(View view, int[] out) {
        float x = 0f;
        float y = 0f;
        for (View v = view; v != null && v != root; v = v.getParent() instanceof View
                ? (View) v.getParent() : null) {
            x += v.getLeft() + v.getTranslationX();
            y += v.getTop() + v.getTranslationY();
        }
        out[0] = Math.round(x);
        out[1] = Math.round(y);
    }
}
