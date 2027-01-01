package crescendo.player;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.graphics.SurfaceTexture;
import android.os.Build;
import android.os.SystemClock;
import android.view.TextureView;
import android.animation.TimeInterpolator;
import android.widget.FrameLayout;

/**
 * The canvas's page-wide seat (§AH): the VIDEO ITSELF, blurred and graded toward the ambient's
 * look, MELTING into the ambient toward the bottom — the reader's spec over AskUserQuestion
 * ("grading and blend/melt like reference", "the bottom was ambients for sure"). The ambient's
 * graded image stays the base layer beneath (the never-breaks fallback: any video failure is
 * just today's look), and the melt cap re-draws that composite over the video's bottom band,
 * so the video's underside dissolves into the exact pixels the field shows — no seam.
 *
 * <p>The treatment is the reference's CanvasBackdrop (CanvasAmbient.kt:54-99) at a PER-MODE
 * share (no dial, three fixed stops — the reader's §AJ mapping): the HIDDEN cover shows the
 * RAW video (share 0, full brightness — the §AK walk: the 0.65 dim + the haze read as a
 * washed-out ghost), the UNHIDDEN cover shows it at medium blur
 * behind the card (share 0.5), and the lyrics/queue pages read the ambient wash alone — the
 * reference's own share-1.0 stop, where the video is not shown at all (the reader: "make the
 * unhidden state actually be used for lyrics and queue"). Each share grades and blurs by
 * the reference's own coupling: saturation lerped toward the ambient's 2.5×, the
 * brightness scaling 1.0 at the hidden stop down to the ambient's 0.65 by the unhidden
 * stop (§AK), the radius glowBlurRadiusPx × share. The reference's dial zoom is dropped
 * (§AL — it amplified the clip's own zoom-in at fixed stops; the video renders 1:1). The video's MAPPING is the ambient's own stretch-to-fit (the §AI
 * walk: the cover-crop sat the imagery offset from the ambient's and carried the blur's CLAMP
 * edges onto the page — the left-side line and the hide/unhide shift), so the melt aligns
 * pixel-for-pixel; the reference crops its video and this stretch is the recorded divergence,
 * made for the melt. RenderEffect needs API 31 (the GlassBackdrop floor): below it
 * {@link #bindStream} binds nothing and the ambient carries alone.
 *
 * <p>The video child is build-B's proven lifecycle, verbatim where it walked: a FRESH
 * TextureView per bind (a released SurfaceTexture never serves a second stream), the stream
 * handed in by the sheet's lease (seat/drop own the bind), the first frame fading the video in
 * over the ambient. No onScreen claim of its own: the ambient's attach owns the §C play gate
 * (the video only binds under the same gates), so the counter stays balanced.
 *
 * <p>The r2 history this supersedes: build B drew the raw video UNGRADED beside the graded
 * ambient and the mismatch ("changes color completely... darker, especially with song
 * paused") killed the seat for the mirror. The grade paint — the same matrix the reference
 * uses to make its video converge on the ambient at share 1 — is what was missing.
 */
final class CanvasBackdropView extends FrameLayout {

    /** The §AJ per-mode stops (the reference's share lerp, no dial): the hidden cover's
     *  canvas reads FULLY visible — share 0, the plain raw video (the §AK walk: the 0.65
     *  dim + the haze read as a washed-out ghost, "kinda hard to see when hidden"); the
     *  unhidden cover's medium blur sits behind the card. The blur radius and the zoom
     *  ride the share too (the reference's coupling). */
    private static final float SHARE_HIDDEN = 0f;
    private static final float SHARE_UNHIDDEN = 0.5f;
    /** The hidden stop's brightness (§AN-walk: the raw 1.0 read too bright against the
     *  melt — the reader's test request); the ramp lands on the ambient's 0.65 by the
     *  unhidden stop. */
    private static final float HIDDEN_BRIGHTNESS = 0.85f;
    /** The video fades in over the ambient when its first frame lands (build B's shape). */
    private static final long FADE_MS = 300;
    /** §BC: the fed band, view coordinates — the ambient's composite fades in over the
     *  video from meltBandTop to meltBandEnd. A null band = NO melt, full stop (the
     *  selector's Off, or the scope gating it out of this state) — the walk r1 lesson:
     *  the first cut's fallback to the old fractions made every null path paint the old
     *  look (Off, Immersive-only-at-rest, the paused sheet's last state all read as the
     *  previous blur). Rebuilt on feed and size. */
    private Float meltBandTop;
    private Float meltBandEnd;

    // --- §BD: the landscape stage — the reference's CoverStage recipe on the panel's side --

    /** The reference's stage reveal (CoverStage.kt:327 + MainActivity.kt:1952): 900 ms on
     *  CubicBezier(0.23, 1, 0.32, 1) — StageEaseOut. */
    private static final long STAGE_FADE_MS = 900;
    private static final float[] STAGE_EASE_CURVE = {0.23f, 1f, 0.32f, 1f};
    private static final TimeInterpolator STAGE_EASE_OUT = t ->
            LyricsMotion.CubicBezier.evaluate(STAGE_EASE_CURVE, t);
    /** The stage's own opacity (CoverStage.kt:316): the background carries through it. */
    private static final float STAGE_OPACITY = 0.75f;
    /** The veil's coupling (CoverStage.kt:158-164, 319): brightness = 1 - 0.45·shown,
     *  veil = 1 - 0.8·(0.45 + 0.55·brightness) — 0.2 idle, ≈0.4 while the controls show. */
    private static final float CONTROLS_BRIGHTNESS = 0.55f;
    /** The top feather's share of the height (CoverStage.kt:322) and its half-stop's alpha. */
    private static final float TOP_FEATHER = 0.18f;
    /** The feather toward the lyrics (CoverStage.kt:325): (distance share from the inner
     *  edge, alpha). Position 0 = the inner edge (alpha 0), 1 = featherPx inward (alpha 1). */
    private static final float[] FEATHER_STOP_AT = {0f, 0.18f, 0.38f, 0.72f, 1f};
    private static final float[] FEATHER_STOP_ALPHA = {0f, 0.10f, 0.36f, 0.85f, 1f};
    /** The dock's bottom shade (CoverStage.kt:168-181): transparent to 0.45, then eased in. */
    private static final float[] SHADE_AT = {0f, 0.45f, 0.60f, 0.72f, 0.84f, 1f};
    private static final int[] SHADE_ALPHA = {0x00, 0x00, 0x0A, 0x1C, 0x30, 0x42};

    /** The stage's span in this view's coordinates: x in [0, stageSpanRight], full height.
     *  Fed by the sheet's landscape measure passes; <= 0 means no geometry yet. */
    private float stageSpanRight = -1f;
    private float stageFeatherPx;
    /** The landscape stage mode itself: the raw video (share 0), the feathers, the veil and
     *  the shade. The sheet writes it with the look; the portrait machinery gates on it. */
    boolean landscapeStage;
    /** The rotation entry's pending instant seed (§BD decision 11): the stage re-applies at
     *  once on the first frame instead of replaying the 900 reveal. Consumed once. */
    boolean stageInstantNext;
    /** The stage's fade (0..1) from the video's first frame; the video rides 0.75·alpha. */
    private float stageAlpha;
    private ValueAnimator stageReveal;
    /** The controls' shown amount, fed per animation frame — the veil's deepening. */
    private float stageControlsShown;
    /** The stage's first frame: the sheet fades the card out and relocates the dock. */
    interface StageListener {
        void onStageFirstFrame();
    }
    private StageListener stageListener;

    private final Paint stageMaskPaint = new Paint();
    private final Paint stageVeilPaint = new Paint();
    private final Paint stageShadePaint = new Paint();
    private LinearGradient stageFeatherShader;
    private LinearGradient stageTopShader;
    private LinearGradient stageShadeShader;
    private float stageShadeBuiltH = -1f;

    void setStageListener(StageListener listener) {
        stageListener = listener;
    }

    /** The landscape mode's write (the sheet's setLandscape). Leaving cancels the reveal —
     *  a fresh portrait bind recreates the video and its own 300 ms first-frame fade. */
    void setLandscapeStage(boolean value) {
        if (landscapeStage == value) {
            return;
        }
        landscapeStage = value;
        if (!value) {
            if (stageReveal != null) {
                stageReveal.cancel();
                stageReveal = null;
            }
            stageAlpha = 0f;
            stageInstantNext = false;
            // TEMP §BH probe (stripped at green): the stage zeroing — the §2.9 exit-flip state.
            LyricsLog.debug("BH", "TEMP stageOff videoShowing=" + videoShowing
                    + " videoAlpha=" + (video != null ? video.getAlpha() : -1f));
        } else {
            // The stage is the RAW video (the reference's stage box has no grade and no
            // blur — the 0.75 opacity and the veil are its whole treatment): share 0 puts
            // buildEffect on its no-effect branch at the first frame.
            share = 0f;
        }
    }

    /** The stage span's feed (the sheet's measure passes): the span's right edge and the
     *  feather's width, both in this view's coordinates. Rebuilds the feather shader and
     *  re-fits the video. */
    void setStageSpan(float right, float featherPx) {
        boolean changed = Math.abs(stageSpanRight - right) >= 0.5f
                || Math.abs(stageFeatherPx - featherPx) >= 0.5f;
        stageSpanRight = right;
        stageFeatherPx = featherPx;
        if (changed) {
            rebuildStageFeather();
            layoutVideo();
            invalidate();
        }
    }

    void setStageControlsShown(float shown) {
        float clamped = Math.max(0f, Math.min(1f, shown));
        if (stageControlsShown != clamped) {
            stageControlsShown = clamped;
            if (landscapeStage) {
                invalidate();
            }
        }
    }

    /** The veil's alpha fraction at the current controls amount (the reference's formula). */
    private float stageVeilFraction() {
        float brightness = 1f - (1f - CONTROLS_BRIGHTNESS) * stageControlsShown;
        return 1f - 0.8f * (0.45f + 0.55f * brightness);
    }

    /** The stage's reveal: 900 ms StageEaseOut from the video's first frame (the r11
     *  revealPending lesson — the fade starts AT the frame, never after a wait), or the
     *  rotation entry's instant snap. The video child rides 0.75·alpha so the 0.75 box and
     *  the fade compose exactly like the reference's two graphicsLayers. */
    private void startStageReveal(boolean instant) {
        if (stageReveal != null) {
            stageReveal.cancel();
            stageReveal = null;
        }
        if (instant) {
            stageAlpha = 1f;
            if (video != null) {
                video.setAlpha(STAGE_OPACITY);
            }
            invalidate();
            return;
        }
        stageReveal = ValueAnimator.ofFloat(0f, 1f);
        stageReveal.setDuration(STAGE_FADE_MS);
        stageReveal.setInterpolator(STAGE_EASE_OUT);
        stageReveal.addUpdateListener(animation -> {
            stageAlpha = (float) animation.getAnimatedValue();
            if (video != null) {
                video.setAlpha(STAGE_OPACITY * stageAlpha);
            }
            invalidate();
        });
        stageReveal.start();
    }

    /** The feather shader: alpha 1 at featherPx inward of the span's right edge, easing out
     *  to 0 at the edge itself, on the reference's stops (the stops measure FROM the inner
     *  edge, so both arrays ride into the gradient reversed together). */
    private void rebuildStageFeather() {
        if (stageSpanRight <= 0f || stageFeatherPx <= 0f) {
            stageFeatherShader = null;
            return;
        }
        int n = FEATHER_STOP_AT.length;
        int[] colors = new int[n];
        float[] positions = new float[n];
        for (int i = 0; i < n; i++) {
            int j = n - 1 - i;
            // The colour is BLACK AT THE STOP'S ALPHA — the 0xFF000000 OR here would keep
            // every stop fully opaque (the mask multiplied by 1 everywhere, the feather
            // invisible: the walk's hard cut at the span's edge).
            colors[i] = Math.round(255f * FEATHER_STOP_ALPHA[j]) << 24;
            positions[i] = 1f - FEATHER_STOP_AT[j];
        }
        stageFeatherShader = new LinearGradient(
                stageSpanRight - stageFeatherPx, 0, stageSpanRight, 0,
                colors, positions, Shader.TileMode.CLAMP);
    }

    /** The top feather and the dock shade rebuild with the height (their stops are shares
     *  of it); the shade's colours ride their own alphas in order. */
    private void rebuildStageVerticals(int h) {
        if (h <= 0) {
            stageTopShader = null;
            stageShadeShader = null;
            stageShadeBuiltH = -1f;
            return;
        }
        stageTopShader = new LinearGradient(0, 0, 0, h * TOP_FEATHER,
                new int[]{0x00000000, 0x47000000, 0xFF000000},
                new float[]{0f, 0.5f, 1f},
                Shader.TileMode.CLAMP);
        int[] shadeColors = new int[SHADE_AT.length];
        float[] shadePositions = new float[SHADE_AT.length];
        for (int i = 0; i < SHADE_AT.length; i++) {
            shadeColors[i] = (SHADE_ALPHA[i] << 24) | 0x000000;
            shadePositions[i] = SHADE_AT[i];
        }
        stageShadeShader = new LinearGradient(0, 0, 0, h, shadeColors, shadePositions,
                Shader.TileMode.CLAMP);
        stageShadeBuiltH = h;
    }


    private final Paint scrimPaint = new Paint();
    private final Paint layerPaint = new Paint();
    private final Paint meltPaint = new Paint();
    /** §BH: the stage's dim, drawn inside the stage layer over the video's pixels only. */
    private final Paint stageDimPaint = new Paint();
    private ColorMatrixColorFilter gradeFilter = buildGradeFilter(SHARE_UNHIDDEN);

    private LyricsBackgroundView field;
    private CanvasAmbientView source;

    private TextureView video;
    private MotionCoverStream stream;
    private boolean blurBuilt;
    /** The page size the last EXACTLY measure named for this view — the one the next
     *  layout pass lays out (the fit's size between the two, {@link #onMeasure}). */
    private int measuredW;
    private int measuredH;
    /** The video's width over its height; the canvas format is 9:16 portrait, so the
     *  pre-aspect default is already the right shape (the §AI line's square fallback dies). */
    private float aspect = 9f / 16f;
    /** The mode's last ask, so a bind that lands after applyMode seats at the right share.
     *  Package-visible for the sheet's flip detection (§AX's settle re-record). */
    boolean lastCoverPage = true;
    boolean lastRevealed;
    /** The video's current share (the hidden/unhidden stop; the lyrics/queue pages show none). */
    private float share = SHARE_UNHIDDEN;
    /** True once the bound video's first frame has landed — the mode fades gate on it: a
     *  seat with no frames shows nothing, so its GONE stays instant and the bind's own
     *  first-frame fade keeps governing the entrance. */
    private boolean videoShowing;

    CanvasBackdropView(Context context) {
        super(context);
        setVisibility(GONE);
        scrimPaint.setColor(0xff000000);
        layerPaint.setColor(0xff000000);
        meltPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
        stageMaskPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
        // §BH: SRC_ATOP — the stage's dim lands on the video's OWN pixels and nowhere else
        // (it keeps the layer's alpha, so the feathers below still shape the result).
        stageDimPaint.setColor(0xff000000);
        stageDimPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP));
        stageVeilPaint.setColor(0xff000000);
        stageShadePaint.setColor(0xff000000);
    }

    /**
     * The reference's grade paint (CanvasAmbient.kt:61-66) at the given share, with the
     * §AK brightness ramp: the reference holds the ambient's 0.65 scale at every share,
     * but the reader's hidden stop wants the canvas clearly visible ("make it more
     * visible") — the scale starts at HIDDEN_BRIGHTNESS at share 0 (the raw 1.0 read too
     * bright against the melt — the §AN-walk test) and lands on the ambient's 0.65 at the
     * unhidden stop and beyond, where the video must read as dim as the ambient it melts
     * into. At share 0 the saturation lerp is 1 as well: the plain video, 0.85 lit.
     */
    private static ColorMatrixColorFilter buildGradeFilter(float share) {
        float saturation = 1f + (AmbientImage.SATURATE - 1f) * share;
        float brightness = HIDDEN_BRIGHTNESS
                - (HIDDEN_BRIGHTNESS - AmbientImage.BRIGHTNESS)
                * Math.min(share / SHARE_UNHIDDEN, 1f);
        ColorMatrix grade = new ColorMatrix();
        grade.setSaturation(saturation);
        ColorMatrix scale = new ColorMatrix();
        scale.setScale(brightness, brightness, brightness, 1f);
        grade.postConcat(scale);
        return new ColorMatrixColorFilter(grade);
    }

    /** The field whose ambient this view mirrors (the sheet's own, set at construction). */
    void setSource(LyricsBackgroundView field) {
        this.field = field;
        this.source = field.ambientView();
    }

    /**
     * Seats {@code newStream} in a fresh TextureView (build B's per-bind lifecycle). No-op
     * below API 31 (the RenderEffect floor) — the ambient carries alone, today's look.
     * The seat lands at the last-applied mode (the sheet's attachCanvasBackdrop asks before
     * the bind in seatCanvas) — a lyrics-page seat starts video-GONE, a cover seat at its
     * stop's blur.
     */
    void bindStream(MotionCoverStream newStream) {
        unbindStream();
        if (newStream == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return;
        }
        stream = newStream;
        final TextureView created = new TextureView(getContext());
        video = created;
        created.setAlpha(0f);
        addView(created);
        layoutVideo();
        applyMode(lastCoverPage, lastRevealed);
        created.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
                if (stream != null) {
                    final MotionCoverStream bound = stream;
                    bound.addView(texture, () -> {
                        // §BH: the OUTPUT-side first frame as its own line — the decoder's
                        // "first frame" log (MotionCoverStream) involves no view and proves
                        // nothing about display; this line does. Permanent, not a probe: the
                        // Logs page must be able to distinguish a decode success from a
                        // display failure (the reader's healthy-looking trace).
                        LyricsLog.info("canvas", (landscapeStage ? "stage" : "seat")
                                + " first frame +"
                                + (SystemClock.elapsedRealtime() - bound.createdAtMs)
                                + " ms (view)");
                        // The first frame fades the video in over the ambient; the blur+grade
                        // build once with it (build B's edge-detected one-time build). §BD:
                        // the landscape stage's fade is its own 900 ms StageEaseOut from THIS
                        // moment (the r11 revealPending lesson — never a post-frame wait),
                        // and the sheet learns here so the card can make way.
                        buildEffect();
                        videoShowing = true;
                        if (landscapeStage) {
                            startStageReveal(stageInstantNext);
                            stageInstantNext = false;
                            if (stageListener != null) {
                                stageListener.onStageFirstFrame();
                            }
                        } else {
                            created.animate().alpha(1f).setDuration(FADE_MS).start();
                        }
                    });
                }
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {
                if (stream != null) {
                    stream.resizeView(texture);
                }
            }

            // The stream releases the texture after it has stopped drawing into it.
            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
                if (stream != null) {
                    stream.removeView(texture);
                }
                return false;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture texture) {
            }
        });
        // The covering rect follows the video's real shape; the 9:16 default above means
        // the pre-aspect frames are already cropped right (§AM).
        newStream.setAspectListener(new MotionCoverStream.AspectListener() {
            @Override
            public void onAspectChanged(float a) {
                aspect = a > 0f ? a : aspect;
                layoutVideo();
            }
        });
    }

    /** The video comes off (the lease's drop); the stream object stays the sheet's lease. */
    void unbindStream() {
        if (stageReveal != null) {
            stageReveal.cancel();
            stageReveal = null;
        }
        stageAlpha = 0f;
        if (video != null) {
            if (stream != null) {
                SurfaceTexture texture = video.getSurfaceTexture();
                if (texture != null) {
                    stream.removeView(texture);
                }
                stream.setAspectListener(null);
            }
            video.setSurfaceTextureListener(null);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                video.setRenderEffect(null);
            }
            removeView(video);
            video = null;
        }
        stream = null;
        blurBuilt = false;
        videoShowing = false;
    }

    /**
     * The blur+grade, built once per bind at the first frame — the 470 walk's edge-detected
     * build, now chained (the video is graded, then blurred — the reference's order). The
     * radius is the reference's OWN coupling (CanvasAmbient.kt:107-111): the ambient's box
     * blur, as an Android radius, times the share — dp(40) was the FULL-share number and
     * read as a wash (the §AI walk: "i still dont see the canvas"); at share 0.5 this is
     * roughly dp(19) on the reader's phone — canvas imagery recognizable, text readable.
     * A mode flip rebuilds through {@link #applyMode}.
     */
    private void buildEffect() {
        if (blurBuilt || video == null) {
            return;
        }
        blurBuilt = true;
        try {
            if (share <= 0f) {
                // The raw video: NO effect at all — createBlurEffect(0, ...) THROWS on
                // Android, and the catch below would have left the PREVIOUS stop's chain
                // on the video (the §AK walk: the hidden state stuck at the unhidden
                // blur — "its worse").
                video.setRenderEffect(null);
                return;
            }
            float r = Math.max(glowBlurRadiusPx(getWidth()) * share, 0f);
            RenderEffect blur = RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP);
            RenderEffect grade = RenderEffect.createColorFilterEffect(gradeFilter);
            video.setRenderEffect(RenderEffect.createChainEffect(blur, grade));
        } catch (Throwable t) {
            // A refused effect leaves the video SHARP over the ambient — never the previous
            // stop's chain: the stale treatment is worse than no treatment.
            try {
                video.setRenderEffect(null);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * The §AJ mode: the video's visibility and blur stop. The lyrics/queue pages read the
     * ambient wash alone (the video GONE — the reference's share-1 stop, where the video is
     * not shown at all); the cover page shows it at the hidden/unhidden stop. A share change
     * rebuilds the grade filter and the blur+zoom (instant — the card's own 450 ms fade
     * masks the step; the reference's dial is continuous, a tap is a jump).
     */
    void applyMode(boolean coverPage, boolean revealed) {
        lastCoverPage = coverPage;
        lastRevealed = revealed;
        if (video == null) {
            return;
        }
        if (landscapeStage) {
            // §BD: the landscape stage owns the treatment — the RAW video at its own span,
            // no blur stops, no page fades (the stage's 900 reveal is the only entrance and
            // startStageReveal owns it from the first frame).
            if (video.getVisibility() != VISIBLE) {
                video.setVisibility(VISIBLE);
            }
            return;
        }
        if (!coverPage) {
            // The lyrics/queue stop: the video steps aside as a FADE, not the hard cut —
            // the unhidden-morph audit's C6: the page flip's step had no mask (the §AJ
            // "the card's own 450 ms fade masks the step" argument was the TAP toggle's;
            // the flip's card morphs, fully visible, while the medium-blur video vanished
            // in one frame). The end state is byte-identical to the GONE look: the extra
            // scrim scales with the video's alpha and the melt cap's band is the field's
            // composite either way. A video with no frames yet shows nothing — the instant
            // GONE stands there.
            if (video.getVisibility() != GONE) {
                if (!videoShowing) {
                    video.setVisibility(GONE);
                } else {
                    video.animate().alpha(0f).setDuration(FADE_MS)
                            .withEndAction(() -> {
                                // The raced re-show guard: a flip back to the cover re-runs
                                // applyMode first — lastCoverPage is true by then, and the
                                // new alpha animation has already replaced this one.
                                if (!lastCoverPage && video != null
                                        && video.getVisibility() == VISIBLE) {
                                    video.setVisibility(GONE);
                                }
                            }).start();
                }
            }
            return;
        }
        if (video.getVisibility() != VISIBLE) {
            video.setVisibility(VISIBLE);
        }
        // The mode flip's re-entrance fades in — the reverse of the exit. A fresh seat's
        // own first-frame fade still governs it (videoShowing is false until that frame).
        if (videoShowing && video.getAlpha() < 1f) {
            video.animate().alpha(1f).setDuration(FADE_MS).start();
        }
        float wanted = revealed ? SHARE_HIDDEN : SHARE_UNHIDDEN;
        if (wanted == share) {
            return;
        }
        share = wanted;
        gradeFilter = buildGradeFilter(share);
        if (blurBuilt) {
            blurBuilt = false;
            buildEffect();
        }
        layoutVideo();
    }

    /**
     * §BC: the melt band's scope and anchors are fed per frame by the sheet; the view
     * only holds the ramp. (The §AX all-clear helper is retired with its switch.)
     */

    /**
     * The reference's glowBlurRadiusPx (CanvasAmbient.kt:107-111): the ambient's three box
     * passes of BLUR_RADIUS in an image AMBIENT_WIDTH px wide, stretched over a page
     * pageWidthPx wide, as Android's blur radius (Android reads a radius as a sigma of
     * 0.57735 × radius + 0.5). AMBIENT_WIDTH rides as the literal it is beside the ambient's
     * own private constant (CanvasAmbientView.AMBIENT_WIDTH = 80).
     */
    private static float glowBlurRadiusPx(int pageWidthPx) {
        int span = AmbientImage.BLUR_RADIUS * 2 + 1;
        float sigma = (float) Math.sqrt(3f * (span * span - 1) / 12f) * pageWidthPx / 80;
        return (sigma - 0.5f) / 0.57735f;
    }

    /**
     * The video at its own 9:16 shape, scaled to COVER the page, centred, the overflow
     * cropped (build B's walked layout verbatim; the §AM walk revokes the §AI stretch —
     * the reader, now that the canvas is finally visible: "we need to make them fit
     * normally without stretching them"). This is the REFERENCE's own mapping
     * (MotionCoverVideo's cropFromTop 0.5 = the centre crop); the §AI stretch — made to
     * match the ambient's distorted wash — is the revoked divergence. The melt blends the
     * ambient's wash over the video's bottom band regardless of the two mappings (the
     * wash is abstract; the mismatch never reads). The blur's CLAMP edges sit outside the
     * page (the overflow is cropped by the parent clip), and the 9:16 pre-aspect default
     * keeps the first frames cropped right before the real shape lands.
     */
    private void layoutVideo() {
        // §BH: between a measure and its layout the laid size is still the OLD page's (the
        // look flip runs inside the sheet's measure pass) — the fit reads the size the
        // measure named; everywhere else the two are equal.
        fitVideo(measuredW > 0 && measuredH > 0 ? measuredW : getWidth(),
                measuredW > 0 && measuredH > 0 ? measuredH : getHeight());
    }

    private void fitVideo(int w, int h) {
        TextureView current = video;
        if (current == null) {
            return;
        }
        if (w == 0 || h == 0) {
            return;
        }
        // §BD: the stage's own mapping — the video covers the SPAN (the panel's side, edge
        // to edge), centred horizontally, the crop biased to the reference's
        // object-position 50% 40% (CROP_FROM_TOP, CoverStage.kt:310-312): 40% of the
        // overflow rides above, faces keep their upper half. The portrait path below is
        // byte for byte what it was.
        if (landscapeStage && stageSpanRight > 0f) {
            int spanW = Math.round(stageSpanRight);
            int vw;
            int vh;
            if ((float) spanW / h > aspect) {
                vw = spanW;
                vh = Math.round(spanW / aspect);
            } else {
                vh = h;
                vw = Math.round(h * aspect);
            }
            seatVideo(current, vw, vh, (spanW - vw) / 2f, 0.4f * (h - vh));
            return;
        }
        int vw;
        int vh;
        if ((float) w / h > aspect) {
            vw = w;
            vh = Math.round(w / aspect);
        } else {
            vh = h;
            vw = Math.round(h * aspect);
        }
        // Covering the page: the overflow is centred (a blurred backdrop has no top bias).
        seatVideo(current, vw, vh, (w - vw) / 2f, (h - vh) / 2f);
    }

    /**
     * The fit's write. The params go through setLayoutParams only on a change — that call
     * is a layout request, and one raised from {@link #onSizeChanged} lands mid-layout.
     */
    private void seatVideo(TextureView current, int vw, int vh, float tx, float ty) {
        LayoutParams lp = (LayoutParams) current.getLayoutParams();
        if (lp.width != vw || lp.height != vh) {
            lp.width = vw;
            lp.height = vh;
            current.setLayoutParams(lp);
        }
        current.setTranslationX(tx);
        current.setTranslationY(ty);
        // 1:1 with the clip's own framing — the §AL zoom removal stands (the reference's
        // dial zoom amplified the canvas's own zoom-in animation at fixed stops).
        current.setScaleX(1f);
        current.setScaleY(1f);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        // §BH (the reader, 2026-12-21: "rotating back from landscape makes the portrait cut
        // off kinda like it was on landscape meaning it doesnt return to its full size").
        // The look flip re-seats the video inside the sheet's measure pass, and this view
        // is a sibling the root measures BEFORE the layout that flips — so the fit there
        // still saw the old page's size and wrote the fresh TextureView's params against
        // it (2434x4327 for a 2434x1080 page). The root's next measure of this view then
        // measured the video with exactly those params, and onSizeChanged's correction
        // came too late: a layout request raised during LAYOUT is dropped for a child
        // whose own layout() already ran (ViewRootImpl.getValidLayoutRequesters), so
        // nothing ever re-measured it and the portrait page drew a 1.8x video — its top
        // 55% on a 10.5-megapixel surface. No later pass cured it: until 1.12.666 the
        // stage's end raised a layout request inside that same measure pass, and the
        // synchronized flip arms nothing on a look flip. The size the pass is about to
        // give the view is known here before the view measures its children — the params
        // are right the first time. The sheet's root measures this view EXACTLY both ways;
        // any other spec keeps the laid-size road (onSizeChanged).
        if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY
                && MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
            measuredW = MeasureSpec.getSize(widthMeasureSpec);
            measuredH = MeasureSpec.getSize(heightMeasureSpec);
            fitVideo(measuredW, measuredH);
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        // TEMP §BH probe (stripped at green): the backdrop's size change per flip.
        long bhT0 = android.os.SystemClock.elapsedRealtime();
        super.onSizeChanged(w, h, oldw, oldh);
        layoutVideo();
        // The melt ramp: alpha 0 at the band's top, full at its end (DST_IN multiplies the
        // cap's alpha by it). §BC: the band is FED in view coordinates (the sheet anchors
        // it to the live controls); a fed band rebuilds here on size so the anchor
        // follows a resize, and a null band stays null — no fallback, no melt.
        rebuildMeltShader(w, h);
        // §BD: the stage's verticals (the top feather and the dock shade) are shares of the
        // height — rebuilt with it, like the melt ramp.
        if (landscapeStage) {
            rebuildStageVerticals(h);
        }
        PlayerSheet.bhSizeLine("backdrop", w, h, bhT0);
        // TEMP §BH probe (stripped at green): the video's geometry as the size change
        // leaves it — on 667 a rotate-back read lp=2434x4327 here (the stale-page fit).
        if (PlayerSheet.BH_FLIP_WINDOW && video != null) {
            LayoutParams vlp = (LayoutParams) video.getLayoutParams();
            LyricsLog.debug("BH", "TEMP flip video page=" + w + "x" + h
                    + " lp=" + vlp.width + "x" + vlp.height
                    + " measured=" + video.getMeasuredWidth() + "x" + video.getMeasuredHeight()
                    + " stage=" + landscapeStage + " span=" + stageSpanRight);
        }
    }

    /** §BC: the melt band's feed — view coordinates, null = no melt. Rebuilds the ramp
     *  shader in place (the 152 lesson: a moving gradient rebuilds per position, never a
     *  local-matrix ride). */
    void setMeltBand(Float top, Float end) {
        boolean same = (meltBandTop == null && top == null)
                || (meltBandTop != null && top != null && end != null
                    && Math.abs(meltBandTop - top) < 0.5f
                    && Math.abs(meltBandEnd - end) < 0.5f);
        if (same) {
            return;
        }
        meltBandTop = top;
        meltBandEnd = end;
        rebuildMeltShader(getWidth(), getHeight());
        invalidate();
    }

    /** The ramp shader for the current band: a fed band builds, a null band is NO melt
     *  (no fallback — the walk r1 lesson), and a zero-sized view builds nothing. */
    private void rebuildMeltShader(int w, int h) {
        if (w <= 0 || h <= 0 || meltBandTop == null || meltBandEnd == null) {
            meltPaint.setShader(null);
            return;
        }
        meltPaint.setShader(new LinearGradient(0, meltBandTop, 0, meltBandEnd,
                0x00000000, 0xFF000000, Shader.TileMode.CLAMP));
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        // The base: the ambient's composite at this view's size, then the field's own dimness
        // scrim — the exact composite the field beneath paints (the r10 seamless rule). The
        // scrim rides the ambient's DRAWING state: during the first-frame wait the ambient
        // paints nothing and the field beneath shows through un-doubled (the r11 rule).
        boolean painting = source != null && source.isDrawing();
        if (painting) {
            source.drawInto(canvas, getWidth(), getHeight());
            int dim = field != null ? field.scrimAlpha() : 0;
            if (dim > 0) {
                scrimPaint.setAlpha(dim);
                canvas.drawRect(0, 0, getWidth(), getHeight(), scrimPaint);
            }
        }
        boolean videoUp = video != null && video.getVisibility() == VISIBLE;
        float videoAlpha = videoUp ? video.getAlpha() : 0f;
        int dim = field != null ? field.scrimAlpha() : 0;
        if (landscapeStage) {
            // §BD: the stage layer — the raw video, the veil and the dock shade inside one
            // saveLayer, the seam feather and the top feather applied over it as DST_IN
            // (the 1.12.94 edge-mask precedent standing in for Compose's offscreen+DstIn).
            // §BH: the reader's dim rides INSIDE the layer now, on the video's own pixels
            // (drawStageLayer) — the old pass drew it here as a plain rectangle ending at
            // the span's edge, over the already-feathered blend.
            drawStageLayer(canvas, videoUp);
        } else {
            // The video (the only child) draws itself here.
            super.dispatchDraw(canvas);
            // The reader's dim applies to the video too (the video IS background now); the melt
            // cap below overwrites its own band with the scrimmed composite, so nothing doubles.
            // Gated on the video SHOWING (the lyrics/queue pages run it GONE — the ambient
            // wash alone): without a visible video, the base's own scrim above already covers it.
            if (videoAlpha > 0f && dim > 0) {
                // The extra scrim rides the video's alpha: at the settled stops it is the full
                // dim (byte-identical), through the mode fade it scales so the fade's last
                // frame equals the GONE frame (no terminal step when the dim slider is up).
                scrimPaint.setAlpha((int) (dim * videoAlpha));
                canvas.drawRect(0, 0, getWidth(), getHeight(), scrimPaint);
            }
        }
        // The melt cap: the field's exact composite, gradient-masked over the video's bottom
        // band — the video dissolves into the ambient by the progress bar (the reader's
        // "the bottom was ambient"). The saveLayer+DST_IN is the Phase 61 edge-mask's shape.
        // §BC: the cap draws wherever the fed band says — the selector (Off / Both /
        // Immersive only) and the anchors live in the sheet's per-frame feed; a null
        // shader (the Off scope, or the band gated out of this state) is the edge-to-edge
        // look. The ambient still shows wherever the video's cover layout leaves
        // uncovered (its own background beneath — the longer/wider-screen safety).
        if (videoUp && painting && meltPaint.getShader() != null) {
            int save = canvas.saveLayer(0, 0, getWidth(), getHeight(), layerPaint);
            source.drawInto(canvas, getWidth(), getHeight());
            dim = field != null ? field.scrimAlpha() : 0;
            if (dim > 0) {
                scrimPaint.setAlpha(dim);
                canvas.drawRect(0, 0, getWidth(), getHeight(), scrimPaint);
            }
            canvas.drawRect(0, 0, getWidth(), getHeight(), meltPaint);
            canvas.restoreToCount(save);
        }
    }

    /**
     * §BD: the stage's own layer — the video child, then the veil (inside the stage's
     * 0.75 box, riding the controls' deepening), then the dock's bottom shade (outside it,
     * its gradient stops carrying their own alphas), both then masked by the seam feather
     * toward the lyrics and the top feather. Everything scales with the stage's fade.
     */
    private void drawStageLayer(Canvas canvas, boolean videoUp) {
        if (!videoUp || stageAlpha <= 0f || stageSpanRight <= 0f) {
            // The waiting video still draws — a TextureView only gets its surface when its
            // view actually paints, so holding the child's draw until the first frame
            // deadlocks the reveal (the first frame waits on the surface). Alpha 0 keeps
            // it invisible; no layer, no feathers, no veil.
            super.dispatchDraw(canvas);
            return;
        }
        int h = getHeight();
        int spanRight = Math.max(1, Math.round(stageSpanRight));
        if (h <= 0) {
            return;
        }
        if (stageTopShader == null || stageShadeBuiltH != h) {
            rebuildStageVerticals(h);
        }
        int save = canvas.saveLayer(0, 0, spanRight, h, layerPaint);
        super.dispatchDraw(canvas);
        // §BH (the reader: "you can slightly tell where the video cuts off in the middle,
        // so the blend isn't as good as the reference"): the dim belongs to the VIDEO's own
        // pixels, inside the layer, under the feathers. The old pass drew it AFTER the
        // layer as a rectangle to the span's edge at dim × the video's alpha: the stage
        // video is translucent (0.75) over an ambient the base already dimmed once, so
        // inside the span the ambient's share was dimmed a second time and the rectangle
        // stopped dead at the edge — the ambient read darker just inside the video's
        // cut-off than just outside it, a vertical step in the middle of the screen the
        // eased feather never made (the reference has no such rectangle: its stage box is
        // one offscreen layer, masked once). SRC_ATOP keeps the layer's alpha, so the
        // video's share is dimmed by the full dim — exactly what the ambient's share got
        // from the base — and the feathers below still shape the result.
        int dim = field != null ? field.scrimAlpha() : 0;
        float videoAlpha = videoUp && video != null ? video.getAlpha() : 0f;
        if (videoAlpha > 0f && dim > 0) {
            stageDimPaint.setAlpha(dim);
            canvas.drawRect(0, 0, spanRight, h, stageDimPaint);
        }
        float veil = STAGE_OPACITY * stageVeilFraction() * stageAlpha;
        if (veil > 0f) {
            stageVeilPaint.setAlpha(Math.round(255f * veil));
            canvas.drawRect(0, 0, spanRight, h, stageVeilPaint);
        }
        if (stageShadeShader != null) {
            stageShadePaint.setShader(stageShadeShader);
            stageShadePaint.setAlpha(Math.round(255f * stageAlpha));
            canvas.drawRect(0, 0, spanRight, h, stageShadePaint);
        }
        if (stageFeatherShader != null) {
            stageMaskPaint.setShader(stageFeatherShader);
            canvas.drawRect(0, 0, spanRight, h, stageMaskPaint);
        }
        if (stageTopShader != null) {
            stageMaskPaint.setShader(stageTopShader);
            canvas.drawRect(0, 0, spanRight, h, stageMaskPaint);
        }
        canvas.restoreToCount(save);
    }
}
