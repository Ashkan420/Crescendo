package crescendo.player;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.RectF;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.View;
import android.widget.FrameLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.MessageObject;

import java.lang.ref.WeakReference;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The blurred, slowly turning colour field behind the lyrics.
 *
 * <p>The cover is reduced to a small square texture, blurred hard, saturated and darkened once per
 * track; the field itself is then four overlapping circles of that texture, each rotating at its
 * own radius and speed, which is what gives the mobile background its slow drift without any
 * per-pixel work on the draw path.
 *
 * <p>The album blur runs off the UI thread on the field's own single-thread executor
 * ({@link #BLUR_QUEUE}, Phase 155) — never the shared global queue, whose other tenants once
 * delayed the fluid behind a hung network fetch; the draw call itself only copies a handful of
 * prebuilt bitmaps. Nothing draws over the field once it is up - the grade inside the
 * shader (or the filter below) is the whole dim, exactly as the app draws it. Phase 79 retired the
 * 25% black wash the old view laid over it, the "grey veil" the reader saw beside the app; Phase
 * 132 brings a wash back as a reader choice - the Fluid-only dimness slider, 0 by default so the
 * app-exact look stands until it is opted into.
 */
final class LyricsBackgroundView extends FrameLayout {

    /** The texture is this many pixels square before it is stretched over the field. */
    private static final int TEXTURE_SIZE = 128;
    /** Three passes of this radius is what makes the field read as colour rather than art. */
    private static final int BLUR_AMOUNT = 45;
    private static final int BLUR_PASSES = 3;
    /** The circles cover this share of the longer side. */
    private static final float BACKGROUND_SIZE = LyricsMotion.BACKGROUND_SIZE;
    /** Radians per second. */
    private static final float ROTATION_SPEED = LyricsMotion.ROTATION_SPEED;
    /** How long a new track's texture takes to cross-fade in. */
    private static final long CROSS_FADE_MS = 1000L;
    /**
     * The build loop's bounds (A3): how long it waits before re-pointing the hidden source, and
     * how long before it gives up - the source-timeout order. Wall-clock, not frame counts: the
     * Effects group's framerate cap can hold the choreographer at 30 fps.
     */
    private static final long BUILD_REPOINT_MS = 500L;
    private static final long BUILD_GIVE_UP_MS = 2500L;
    /** How many blur failures one track's pipeline may spend before it stops retrying (A2). */
    private static final int BUILD_ATTEMPTS = 3;

    private static final float SATURATION = 2.5f;
    private static final float BRIGHTNESS = 0.65f;

    private static final int CIRCLE_COUNT = 4;

    /** Where each circle sits, in fractions of the field, and how fast it turns. */
    private static final float[] CIRCLE_X = {0.30f, 0.72f, 0.50f, 0.18f};
    private static final float[] CIRCLE_Y = {0.28f, 0.62f, 0.82f, 0.70f};
    private static final float[] CIRCLE_RADIUS = {0.46f, 0.40f, 0.52f, 0.34f};
    private static final float[] CIRCLE_SPEED = {1.0f, -0.8f, 0.6f, -1.2f};

    /**
     * The thermal tier (Phase 120): the device's current thermal status, written by the
     * process-lifetime listener below and read per frame by the loop. Status ≥ LIGHT
     * floors the warp at 30 fps whatever the pick; status ≥ SEVERE settles the field still
     * through the pause machinery - a second trigger beside pause. Both rungs are
     * deliberate divergences from the reference (which animates at full display rate and
     * has no thermal awareness), on the reader's heat order. 0 is THERMAL_STATUS_NONE on
     * every API, and below API 30 the tier never fires (the listener is never registered).
     */
    private static volatile int thermalStatus = 0;
    /**
     * Set before the registration attempt, so a ROM that refuses the listener (or throws
     * in its service) never retry-spins per attach - the tier is dead for the process and
     * the reader's own cap still works.
     */
    private static boolean thermalRegistered;
    /**
     * The live fields, joined on attach and dropped on detach. The listener holds no view
     * references, so the process-lifetime registration cannot leak a closed sheet; a poke
     * skips cleared references and prunes them on the spot.
     */
    private static final CopyOnWriteArrayList<WeakReference<LyricsBackgroundView>> LIVE_FIELDS =
            new CopyOnWriteArrayList<>();

    /**
     * The album blur's own thread (Phase 155, Part C). The shared {@code globalQueue} is one
     * FIFO thread, and the captured stall had a hung Spotify catalog job ahead of the blur for
     * 7.1 s — the wash held while the cover sat in hand. One dedicated daemon thread preserves
     * the installs' order (last capture still lands last) and makes the whole class of bug
     * structurally dead: nothing future posted to a shared queue can delay the fluid again.
     * The blur is self-contained over its owned bitmap copy, so no other consumer is affected.
     */
    private static final ExecutorService BLUR_QUEUE =
            Executors.newSingleThreadExecutor(new ThreadFactory() {
                private final AtomicInteger counter = new AtomicInteger();

                @Override
                public Thread newThread(Runnable runnable) {
                    // The default factory's threads are non-daemon and unnumbered; the
                    // repository pool's shape (named, daemon, below-normal) is what a
                    // process-lifetime worker wants here.
                    Thread thread = new Thread(runnable, "crescendo-blur-" + counter.incrementAndGet());
                    thread.setDaemon(true);
                    thread.setPriority(Thread.NORM_PRIORITY - 1);
                    return thread;
                }
            });

    /** The API-33 field, or null below it, where the polygon field is what draws. */
    private final KawarpField kawarp = KawarpField.isSupported() ? new KawarpField() : null;
    /**
     * The field's raster - a 300×150 view on a hardware layer, scaled up over this view. Only
     * exists when {@link #kawarp} does; the polygon field below API 33 draws in {@link #onDraw}.
     */
    private final KawarpRasterView raster;
    /** The canvas ambient (Phase 68c): the playing canvas's colours, drawn above the raster.
     * Fluid-scoped — the only stop that carries a colour field for it to blend with. */
    private CanvasAmbientView canvasAmbient;
    private boolean ambientShowing;
    /** The glass fills' per-frame hook, set by the sheet (they re-record on ambient frames). */
    private Runnable ambientFrameListener;
    /** §AS (walk r1): the auto-hide's hook — the sheet arms the hide at the ambient's
     *  reveal start (the canvas's first frame). */
    private Runnable ambientRevealStartedListener;
    /** F7 (Phase 149's held guard): the art key the last SUCCESSFUL build served — the guard
     * at the {@link #scheduleBuild} entry refuses duplicate refires of the same art. */
    private String builtArtKey;

    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    /** The owned capture copy's paint: a plain filtered blit, no grade - the grade is the field's. */
    private final Paint texturePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF dest = new RectF();
    private final ColorMatrixColorFilter filter;

    /** The hidden cover view is what decodes the artwork; the field only reads its bitmap. */
    private final CoverImage source;

    /**
     * The cover as it was decoded, kept so the panel has something to paint while the blur is still
     * running off the UI thread - the artwork's own colour rather than a black frame.
     */
    private Bitmap lastArtwork;
    private Bitmap texture;
    private Bitmap pendingTexture;
    private long pendingSince;
    private long textureSince;
    /**
     * The Effects group's "Animate background" switch, already resolved through the
     * power-saving override: while it stands, the field is a still frame — no warp callback, no
     * drift, no rotation, one circle. A still frame is only as settled as its album install: the
     * crossfade needs a frame loop to finish, so {@link #buildTexture} installs a still cover
     * without fading and {@link #setStill} settles a layer frozen mid-fade.
     */
    private boolean backgroundStill;
    /** The track the field is showing, so a repeated bind does not rebuild it. */
    private MessageObject track;
    /** True while the field is the whole page's backdrop rather than the lyrics box's. */
    private boolean pageWide;
    /**
     * The stored style stop (Phase 132): System, Fluid, MD3 or Amoled. The sheet writes it
     * through {@link #setBackgroundStyle} on every apply; the static stops turn the field into
     * one flat fill - no warp, no raster work, no frame loop - and Amoled is pure black whatever
     * the theme.
     */
    private int backgroundStyle = PlayerConfig.BACKGROUND_STYLE_FLUID;
    /**
     * The MD3 stop's fill: the app's own background role (tone 10 dark / 98 light of the cover
     * seed) read off every {@link #setColors} - which runs on each palette settle and each blend
     * frame, so the flat fill follows the 450 ms glide and the track's palette with no path of
     * its own. Falls to the last surface tone until the first palette lands.
     */
    private int flatTone = 0xff1c1b1f;
    /** The dimness scrim's alpha byte (Phase 132), Fluid-only; 0 keeps the field untouched. */
    private int dimAlpha;
    /** The dimness wash's paint. One instance, alpha written per draw - no allocation on the path. */
    private final Paint scrimPaint = new Paint();
    private boolean building;
    private boolean attached;
    /**
     * A5: gates the raw-artwork wash in {@link #onDraw}. Set on capture, cleared on a real track
     * change and on the build loop's give-up, so the wash can never show a previous track's
     * picture across song changes nor outlive its own pipeline dying - the broken case falls back
     * to the sheet's surface, which is the app's own look for a cover that is not there yet.
     */
    private boolean washValid;
    /**
     * A4: whether the current track's album has landed - false in {@link #setTrack}, true when
     * the push lands. Attach reads it to reschedule a build a detach killed (the scope flip and
     * the landscape look re-parent this view; in still mode nothing else re-arms the pipeline).
     */
    private boolean albumLanded;
    /** A2/A3 bookkeeping: blur retries left for this track, and when the build wait began. */
    private int buildAttempts = BUILD_ATTEMPTS;
    private long buildStartMs;
    /**
     * Whether the player is open. The sheet clears this the moment it starts closing: inside the
     * close animation the view is still attached and aggregated-visible, which is the one window
     * where the field would otherwise keep turning after the reader has left it.
     */
    private boolean active = true;

    private int surfaceColor = 0xff1c1b1f;
    private int onSurfaceColor = 0xffffffff;
    private boolean playing = true;
    private boolean visible;
    private long lastFrameNanos;
    /**
     * The cap clock (Phase 120): the wall time of the last worked frame, in the
     * LyricsSurface idiom. It advances only when a frame is actually worked - a frame
     * inside the cap window re-posts and returns without touching it - and resets beside
     * {@link #lastFrameNanos} in {@link #updateAnimationLoop}, so the first frame after
     * every wake passes the gate free.
     */
    private long lastWarpFrameMs;

    /**
     * Phase 121: the sheet's shared glass backdrop, when glass is on — the warp's frame clock
     * hands each tick to it ({@code onWarpTick}), which is what keeps the fills' owner redraws
     * at the field's own frame rate. Set by {@link GlassBackdrop}'s constructor.
     */
    GlassBackdrop glassBackdrop;

    /**
     * The rhythm read's reusable snapshot (Phase 105), handed to the warp's tick each frame —
     * the controller overwrites levels and burns transients in one synchronized step, the
     * same shape as the reference painter's owned State.
     */
    private final RhythmController.State rhythmState = new RhythmController.State();

    private final Choreographer.FrameCallback buildCallback = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            if (!building) {
                return;
            }
            Bitmap bitmap = bitmapOf(source);
            if (bitmap == null || bitmap.isRecycled()) {
                long waited = System.currentTimeMillis() - buildStartMs;
                if (waited >= BUILD_GIVE_UP_MS) {
                    // A3/A5: the cover never arrived. Stop polling - the old loop re-posted
                    // forever on a dead receiver - and release the wash, so the panel falls back
                    // to the sheet's surface instead of keeping whatever picture it last had.
                    building = false;
                    washValid = false;
                    invalidate();
                    if (raster != null) {
                        raster.invalidate();
                    }
                    LyricsLog.warn("background", "no cover for " + PlayerArt.key(track)
                            + " after " + waited + " ms - wash released");
                    return;
                }
                if (waited >= BUILD_REPOINT_MS && track != null) {
                    // A3: the bind may be stale or empty. Re-pointing is free when the receiver
                    // is already right (the key guard in CoverImage.setMessage) and is what lets
                    // B2's identity test swap in a corrected file cover once AudioInfo lands.
                    source.setMessage(track);
                }
                Choreographer.getInstance().postFrameCallback(this);
                return;
            }
            buildTexture(bitmap);
        }
    };

    /**
     * The warp's own frame clock. It advances only while the field is on screen and not in low
     * performance mode, and it feeds a delta rather than an absolute clock time, so a stall slows
     * the drift instead of teleporting it.
     */
    private final Choreographer.FrameCallback animCallback = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            if (!active || !attached || !visible || kawarp == null) {
                return;
            }
            // Phase 120: the Background framerate cap rides the LyricsSurface idiom - a
            // frame inside the window re-posts and returns WITHOUT touching lastFrameNanos
            // or lastWarpFrameMs, so the next worked frame's dt spans the whole gap (the
            // widest is 33 ms, inside the 0.05 s clamp) and the drift keeps true
            // wall-clock speed. The thermal floor is folded into the same read, and the
            // gate sits before any work: a skipped frame must not read the rhythm state,
            // whose read burns transients that only a drawn frame should consume.
            long nowMs = SystemClock.uptimeMillis();
            int capMs = effectiveCapMs();
            if (capMs > 0 && lastWarpFrameMs != 0L && nowMs - lastWarpFrameMs < capMs) {
                Choreographer.getInstance().postFrameCallback(this);
                return;
            }
            lastWarpFrameMs = nowMs;
            boolean thermalStop = thermalStopped();
            float dt = lastFrameNanos == 0L ? 0f : (frameTimeNanos - lastFrameNanos) / 1e9f;
            lastFrameNanos = frameTimeNanos;
            // Phase 120: under the thermal stop the tick sees the pause shape - the chase
            // decelerates the drift and the paused branch's targetSpeed 0 does the speed
            // half verbatim (a drained-but-cached bpm would otherwise hold the orbit
            // target and the speed would never chase to 0). The settle therefore reaches
            // isAtRest on any track, and no frame ever snaps.
            boolean effectivePlaying = playing && !thermalStop;
            // Phase 105: when a rhythm stop is picked — or the tempo-follow checkbox wants
            // the bpm with the selector Off — the frame reads the analyzer's drained state
            // and hands it to the warp. Neither wants anything: null, today's behaviour
            // exactly. Under the thermal stop the state is handed regardless: the envelope
            // decays are the 3-arg tick's alone, and a null would freeze pulse/surge/bloom
            // above the rest floor instead of decaying through it. The feed is already cut
            // for the whole settle window (updateAnimationLoop), so the state arrives
            // beat-free and nothing re-kicks the envelopes.
            RhythmController.State rhythm = thermalStop
                    || PlayerConfig.getBackgroundRhythm() != RhythmController.MODE_OFF
                    || PlayerConfig.isSpeedFollowsBpm()
                    ? rhythmState : null;
            if (rhythm != null) {
                // Phase 86 Part C: the extrapolated playback position rides the read, so a
                // document's envelope is sampled at the playhead (+ its 0.6 s lead) instead
                // of the last progress tick.
                RhythmController.read(rhythm, motionPositionSeconds(nowMs));
            }
            kawarp.tick(Math.min(dt, 0.05f), effectivePlaying, rhythm);
            // Phase 121 r9: the glass's owner invalidates ride the tick itself now — posted
            // from the ANIMATION phase they land in this same frame's traversal (the raster's
            // own mechanism), and the loop's checkout stops them with the field. The r8 rate
            // data showed the traversal-side hook at ~0.8 Hz during playback: the glass was
            // only ever refreshed at that rate, which was the stepping all along.
            if (glassBackdrop != null) {
                glassBackdrop.onWarpTick();
            }
            // Phase 119: the raster's layer carries the whole field's picture, so its own
            // invalidate re-records it; this view's display list is static under a running
            // album (a surface colour beneath the layer) and re-records only on events - the
            // wash onset and retirement, and the album land, each ask for theirs now.
            if (raster != null) {
                raster.invalidate();
            }
            // Paused or thermally stopped, and settled: the loop checks itself out - no
            // re-post, the last drawn frame stays on screen, and updateAnimationLoop drops
            // the rhythm feed with it. The settled uniforms are what this frame's
            // traversal draws; play (or the status dropping) re-posts from the frozen
            // frame - lastFrameNanos and lastWarpFrameMs are reset in the checkout, so the
            // resume carries no jump and the chase eases the speed back up.
            if (!effectivePlaying && kawarp.isAtRest()) {
                updateAnimationLoop();
                return;
            }
            Choreographer.getInstance().postFrameCallback(this);
        }
    };

    LyricsBackgroundView(Context context) {
        super(context);
        setWillNotDraw(false);
        // The raster is laid out at 300×150 px and scaled up to fill this view, so its drawn
        // content leaves its own layout bounds and must not be clipped to them.
        setClipChildren(false);
        ColorMatrix cm = new ColorMatrix();
        cm.setSaturation(SATURATION);
        float[] brightness = new float[]{
                BRIGHTNESS, 0f, 0f, 0f, 0f,
                0f, BRIGHTNESS, 0f, 0f, 0f,
                0f, 0f, BRIGHTNESS, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
        };
        cm.postConcat(new ColorMatrix(brightness));
        filter = new ColorMatrixColorFilter(cm);
        paint.setColorFilter(filter);
        scrimPaint.setColor(0xff000000);
        backgroundStyle = PlayerConfig.getBackgroundStyle();
        dimAlpha = dimAlphaOf(PlayerConfig.getBackgroundDim());
        source = new CoverImage(context, 28);
        // Part D (Phase 155): the field's hidden receiver has no Listener (the seed path is
        // the sheet's); its arrival callback is the one hook that can re-arm a build loop the
        // give-up already retired (the thumb-less track whose cover IS the probe's delivery).
        source.setArrivalListener(this::onCoverArrived);
        source.setVisibility(INVISIBLE);
        addView(source, new FrameLayout.LayoutParams(dp(128), dp(128)));
        raster = kawarp != null ? new KawarpRasterView(context) : null;
        if (raster != null) {
            addView(raster, new FrameLayout.LayoutParams(
                    KawarpField.CANVAS_WIDTH, KawarpField.CANVAS_HEIGHT));
            if (backgroundStyle != PlayerConfig.BACKGROUND_STYLE_FLUID) {
                // A sheet opened onto a static stop never draws the warp: the raster stays out
                // of the way from birth, and the loop gate below never posts.
                raster.setVisibility(GONE);
            }
        }
        canvasAmbient = new CanvasAmbientView(context);
        canvasAmbient.setFrameListener(new CanvasAmbientView.FrameListener() {
            @Override
            public void onAmbientFrame() {
                if (ambientFrameListener != null) {
                    ambientFrameListener.run();
                }
            }
        });
        // §AS (walk r1): the reveal's START (the canvas's first frame) forwards to the sheet
        // — the auto-hide's base moment, the same one the tint drop lands on.
        canvasAmbient.setRevealStartedListener(new Runnable() {
            @Override
            public void run() {
                if (ambientRevealStartedListener != null) {
                    ambientRevealStartedListener.run();
                }
            }
        });
        addView(canvasAmbient, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    void setColors(PlayerColors colors) {
        if (colors == null) {
            return;
        }
        surfaceColor = colors.surfaceContainer != 0 ? colors.surfaceContainer
                : (colors.background != 0 ? colors.background : 0xff1c1b1f);
        // The MD3 stop's fill (Phase 132): the app's background role, already the Phase 110
        // port's own computation. Landing on every settle and blend frame keeps the flat fill
        // in step with the palette for free.
        flatTone = colors.background != 0 ? colors.background : surfaceColor;
        onSurfaceColor = colors.text != 0 ? colors.text : 0xffffffff;
        invalidate();
    }

    void setStill(boolean still) {
        if (backgroundStill == still) {
            return;
        }
        backgroundStill = still;
        if (!still) {
            scheduleBuild();
        }
        updateAnimationLoop();
        if (still && kawarp != null && kawarp.hasAlbum()) {
            // Flipping to still inside a running crossfade leaves the layer holding a
            // half-faded sample of the new cover; one re-record at blend 1 settles it.
            // Gated on hasAlbum so the bind-time flip does not record a pointless black
            // layer; the parent invalidate below already stood.
            kawarp.settleTransition();
            raster.invalidate();
        }
        invalidate();
    }

    /**
     * The style stop (Phase 132), written by the sheet's applyBackgroundStyle. The static stops
     * draw their fill in {@link #drawFieldPicture} and never animate: the raster child — the
     * warp's only on-screen painter — goes GONE, an in-flight build loop retires (its texture
     * would never be read), and the loop gate cuts the choreographer. The rhythm feed rides the
     * same gate, so the beat features sleep with the warp on the static stops — the recorded
     * Phase 105 model, and the reader's Phase 132 call. Fluid restores everything; the re-arm's
     * scheduleBuild re-captures so a track that changed while the field was static builds its
     * own album.
     */
    void setBackgroundStyle(int style) {
        if (backgroundStyle == style) {
            return;
        }
        backgroundStyle = style;
        if (raster != null) {
            raster.setVisibility(style == PlayerConfig.BACKGROUND_STYLE_FLUID ? VISIBLE : GONE);
        }
        if (style != PlayerConfig.BACKGROUND_STYLE_FLUID && canvasAmbient != null) {
            // The ambient is a Fluid-scoped feature (the only stop that carries a colour
            // field to tint): a flip away takes it down with the raster.
            canvasAmbient.hide();
            ambientShowing = false;
        }
        if (style != PlayerConfig.BACKGROUND_STYLE_FLUID) {
            building = false;
            Choreographer.getInstance().removeFrameCallback(buildCallback);
        } else {
            scheduleBuild();
        }
        updateAnimationLoop();
        invalidate();
    }

    /**
     * The canvas ambient (Phase 68c): the video's own colours drawn over the field while a
     * canvas plays — the reference's CanvasAmbient, scoped through the Phase 132 style row.
     * While it holds the picture the warp's loop pauses (the §D rule: the field's own motion
     * stops once the ambient covers it) and resumes when the ambient lets go. §O.1: the sheet
     * gates every attach on the portrait look — landscape stays byte-identical this session.
     */
    /** The sheet's glass hook: the fills' re-records ride the ambient's frames. */
    void setAmbientFrameListener(Runnable listener) {
        ambientFrameListener = listener;
    }

    /** §AS (walk r1): the sheet's auto-hide hook, forwarded from the ambient's reveal start. */
    void setAmbientRevealStartedListener(Runnable listener) {
        ambientRevealStartedListener = listener;
    }

    /** §AQ: the ambient's live drawing state for the sheet's tint drop. */
    boolean ambientDrawing() {
        return canvasAmbient != null && canvasAmbient.isDrawing();
    }

    /** §AX (walk r3): the ambient's UP state — the reveal's first tick through the fade-out's
     *  end. The tint drop gates on this: a paused song never ticks frames, so a value read
     *  would stick — the state is durable. */
    boolean ambientUp() {
        return canvasAmbient != null && canvasAmbient.isUp();
    }

    /** The backdrop's mirror source (§O build C): the ambient's graded image IS the
     *  reference's page backdrop — the sheet's CanvasBackdropView draws it page-wide. */
    CanvasAmbientView ambientView() {
        return canvasAmbient;
    }

    /** Whether the ambient is up (seated and not yet dropped): the backdrop — its
     *  projection — gates on this, so the glow's keep-alive across a track change (the
     *  lease released, the image held) keeps the pages' canvas up until a miss or the
     *  next canvas says otherwise. */
    boolean isAmbientShowing() {
        return ambientShowing;
    }

    void attachCanvasAmbient(MotionCoverStream stream) {
        if (backgroundStyle != PlayerConfig.BACKGROUND_STYLE_FLUID || !MotionCovers.isSupported()) {
            return;
        }
        // §BD walk r1: a same-stream re-attach is a no-op — the attach's reset would make
        // the reveal wait for a frame a paused song never delivers (the wash falling to
        // the fluid on every rotate and child-sheet open while paused).
        if (canvasAmbient.isAttachedTo(stream)) {
            ambientShowing = true;
            return;
        }
        canvasAmbient.attach(stream);
        ambientShowing = true;
        updateAnimationLoop();
    }

    /** The ambient fades out over the resuming warp (the reader's r10 crossfade ask) and
     *  the warp resumes beneath it at once — the showing flag releases the gates while the
     *  image is still fading, so the field's own motion is already back. */
    void detachCanvasAmbient() {
        if (canvasAmbient == null) {
            return;
        }
        canvasAmbient.fadeOut();
        ambientShowing = false;
        updateAnimationLoop();
    }

    /** True when the ambient is up and fully revealed — the warp is covered and stops paying. */
    private boolean ambientHoldingPicture() {
        return ambientShowing && canvasAmbient != null && canvasAmbient.isRevealed();
    }

    /** The Fluid-only dimness (Phase 132): the stored percent's alpha byte, drawn as the scrim. */
    private void setDim(int percent) {
        int alpha = dimAlphaOf(percent);
        if (dimAlpha == alpha) {
            return;
        }
        dimAlpha = alpha;
        invalidate();
        // The canvas's consumers take the scrim from this field live (the backdrop's mirror,
        // the glass record): a dim change re-draws them in the same pass. A no-op when no
        // ambient machinery is wired (the field renders alone).
        if (ambientFrameListener != null) {
            ambientFrameListener.run();
        }
    }

    /** The field's current scrim alpha, for the canvas backdrop's mirror (the r10 seamless
     *  rule): the backdrop draws the ambient plus THIS scrim, so hiding the card swaps no
     *  treatment — the reader's dim keeps working over the canvas pages. */
    int scrimAlpha() {
        return dimAlpha;
    }

    /** The Hook's live apply: every attached field answers the slider with no rebuild. */
    static void applyDimToAll(int percent) {
        for (WeakReference<LyricsBackgroundView> ref : LIVE_FIELDS) {
            LyricsBackgroundView field = ref.get();
            if (field != null) {
                field.setDim(percent);
            }
        }
    }

    /** The percent's alpha byte. The 0..80 cap is re-clamped here, whatever the caller sent. */
    private static int dimAlphaOf(int percent) {
        return Math.round(255f * Math.max(0, Math.min(80, percent)) / 100f);
    }

    /**
     * The dimness wash (Phase 132): the Phase 79 veil back as a reader choice, Fluid-only.
     * Black at the stored percent's alpha — 80 tops out "clearly dark, never full black" —
     * over the raw-cover first frames, the shader and the still frame alike, because the dim
     * is a property of the stop, not the motion. Callers gate it on Fluid and dimAlpha > 0.
     */
    private void drawScrim(Canvas canvas) {
        scrimPaint.setAlpha(dimAlpha);
        canvas.drawRect(0, 0, getWidth(), getHeight(), scrimPaint);
    }

    /** Points the field at a new track's artwork. A null message clears it. */
    void setTrack(MessageObject messageObject) {
        if (messageObject == track) {
            // The same track again. The sheet binds on every play-state notification, and a
            // rebuild means three blur passes on the global queue for a picture that has not
            // changed; the one case that does change it - the artwork arriving late - calls
            // refreshArtwork instead.
            return;
        }
        track = messageObject;
        // A5: a real track change retires the wash at once - the previous track's picture never
        // outlives its track. A4's per-track flag and A2's retry budget reset with it.
        washValid = false;
        // Phase 119: the retirement is event-driven like the wash's onset - the tick no longer
        // re-records this view per frame, so the ask here is what takes the previous track's
        // picture out of the display list before the new album lands.
        invalidate();
        albumLanded = false;
        buildAttempts = BUILD_ATTEMPTS;
        source.setMessage(messageObject);
        scheduleBuild();
    }

    /**
     * Part D (Phase 155): a cover delivery for the bound track re-arms a dead build loop. The
     * A3 give-up releases the wash at 2.5 s, and for a thumb-less track the cover bitmap IS
     * the file probe's delivery — if it lands after the give-up, nothing used to re-arm and
     * the field stayed on its fallback until the next re-arm event (reopen, track change).
     * The gate keeps this a no-op in every healthy shape: a polling loop (building) catches
     * the bitmap itself, and a landed album means there is nothing stuck. refreshArtwork
     * rides the existing re-arm machinery — the re-point is free when the bind is already
     * right, and the blur-failure budget restarts with the re-capture.
     */
    private void onCoverArrived() {
        if (track != null && !albumLanded && !building) {
            refreshArtwork();
        }
    }

    /** The current track's artwork arrived or was replaced: rebuild the field's texture. */
    void refreshArtwork() {
        // B1: the sheet calls this at musicDidLoad/fileLoaded and at the end of the dispatch -
        // exactly the moments a late or stale bind can be corrected. The key guard in
        // CoverImage.setMessage makes the re-point free when the bind is already right.
        if (track != null) {
            source.setMessage(track);
        }
        // A re-capture is a new bitmap, so the blur-failure budget (A2) restarts with it.
        buildAttempts = BUILD_ATTEMPTS;
        scheduleBuild();
    }

    /**
     * The settings preview's album (Phase 100): a demo has no MessageObject to bind, so the card
     * hands its decoded cover straight into the same buildTexture path - the owned 128x128 copy,
     * the global-queue blur and the album install are all identical, only the CoverImage capture
     * and its bounded polling are skipped. Nothing here engages the track pipeline: track stays
     * null, so the attach reschedule never fires and no receiver is ever pointed anywhere.
     */
    void setDemoAlbum(Bitmap bitmap) {
        if (bitmap == null || bitmap.isRecycled()) {
            return;
        }
        buildTexture(bitmap);
    }

    // --- The Spotify document and its position feed (Phase 86) ----------------------------------

    /**
     * The document's position feed (Part C): the sheet's updateProgress pushes the UNSHIFTED
     * positionMs() — the lyric delay must not shift the energy map — and the frame loop
     * extrapolates between pushes, the app's own answer (ExternalPlaybackViewModel.kt:2202):
     * {@code positionAt(now) = stored + (playing ? now - stamp : 0)}. The stored position is
     * at most one progress tick stale; the extrapolation removes even that. The stamp guards
     * 0 so the pre-push frames answer 0 rather than the view's whole lifetime.
     */
    private long motionPositionMs;
    private long motionPositionStampMs;

    /**
     * The keyed install (Part C): only the track the analysis was fetched for may seat it —
     * the same identity check the fetch ran at trigger time, now against the bound track,
     * which is the last word on staleness (a late answer for a track that already passed
     * drops here; the disk cache holds it for the next appearance's bind consult). Seating
     * hands the document to the controller, whose read serves it to the warp's frame loop.
     */
    void setAnalysis(SpotifyAnalysis analysis, String artKey) {
        if (analysis == null || artKey == null || track == null) {
            return;
        }
        if (!artKey.equals(PlayerArt.key(track))) {
            return;
        }
        RhythmController.setAnalysis(analysis);
    }

    /** The raw position push (Part C): re-stamped per push; {@link #playing} freezes it paused. */
    void setMotionPosition(long ms) {
        motionPositionMs = ms;
        motionPositionStampMs = SystemClock.uptimeMillis();
    }

    /** The frame loop's playback position in seconds, extrapolated between pushes (Part C). */
    private float motionPositionSeconds(long nowMs) {
        if (motionPositionStampMs == 0L) {
            return 0f;
        }
        long at = motionPositionMs + (playing ? nowMs - motionPositionStampMs : 0L);
        return at > 0L ? at / 1000f : 0f;
    }

    /**
     * Whether the field fills the page rather than the lyrics box. Page-wide it must never paint
     * a flat colour when it has nothing to show - that is a colour block over the whole sheet -
     * so it draws nothing and the sheet's own background is the fallback.
     */
    void setPageWide(boolean value) {
        if (pageWide == value) {
            return;
        }
        pageWide = value;
        invalidate();
        if (raster != null) {
            raster.invalidate();
        }
    }

    private void scheduleBuild() {
        if (backgroundStyle != PlayerConfig.BACKGROUND_STYLE_FLUID) {
            // A static stop never paints the blurred texture or the warp (Phase 132) — three
            // blur passes per track would be pure waste. A flip back to Fluid re-arms through
            // setBackgroundStyle, and the attach reschedule covers a closed sheet's reopen.
            return;
        }
        // F7 (Phase 149's held guard): an art key that a SUCCESSFUL build already served has
        // nothing new to build — duplicate refires of the same art (the style flip, the still
        // flip, a bind's re-point of an already-right bind) die here instead of spending three
        // blur passes. The key is recorded only on a build that SUCCEEDED, so a blurFailed
        // build keeps its retry (its key was never recorded), and refreshArtwork's retry-budget
        // reset stays untouched.
        String boundKey = source != null ? source.getBoundArtKey() : null;
        if (builtArtKey != null && builtArtKey.equals(boundKey)) {
            return;
        }
        // A3: every schedule is a fresh capture request, so the bounded wait restarts with it.
        building = true;
        buildStartMs = System.currentTimeMillis();
        Choreographer.getInstance().removeFrameCallback(buildCallback);
        Choreographer.getInstance().postFrameCallback(buildCallback);
    }

    private static Bitmap bitmapOf(CoverImage image) {
        try {
            return image.getImageReceiver().getBitmap();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Cuts the artwork to a circle, shrinks it to {@link #TEXTURE_SIZE} and blurs it. The blur
     * runs on {@link #BLUR_QUEUE}; the swap back to the UI thread is a single field write.
     *
     * <p>On API 33 the work is different: the cover is blurred by the Kawarp image-change path
     * (downsample to 128×128, eight Kawase passes, packed as half floats) and installed as the
     * field's next album, which crossfades in. The circle crop and the extra blur passes belong to
     * the polygon field, which is the pre-33 fallback and is not what the reference draws.
     */
    private void buildTexture(final Bitmap artwork) {
        building = false;
        if (artwork.isRecycled()) {
            // A1: defensive - the callback above already screens this, and both run on the UI
            // thread, so the window is one frame wide. Re-arm and let the bounded loop answer.
            scheduleBuild();
            return;
        }
        lastArtwork = artwork;
        // A5: the capture itself is what makes the wash legal to show.
        washValid = true;
        // Phase 119: the wash's onset is event-driven - the tick no longer re-records this view
        // per frame, so the capture asks for the re-record that paints it (the album-land post
        // and the build loop's give-up already asked for theirs).
        invalidate();
        // A1: take ownership of the pixels the pipeline reads. The receiver's bitmap usually
        // belongs to Telegram's mem cache (a queue row's thumb is evictable the moment the queue
        // closes) and can be recycled while the blur thread gets to it; this copy is ours
        // alone, so the hop cannot race an eviction. Same draw the blur's first step did, now
        // once per track on the UI thread; lastArtwork above keeps the full picture for the wash.
        final Bitmap owned = Bitmap.createBitmap(TEXTURE_SIZE, TEXTURE_SIZE, Bitmap.Config.ARGB_8888);
        Canvas ownedCanvas = new Canvas(owned);
        ownedCanvas.drawBitmap(artwork, null, new RectF(0f, 0f, TEXTURE_SIZE, TEXTURE_SIZE), texturePaint);
        if (kawarp != null) {
            BLUR_QUEUE.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        final Bitmap album = KawarpField.albumOf(KawarpField.blurToFloats(owned));
                        post(new Runnable() {
                            @Override
                            public void run() {
                                // A still field has no frame loop to finish a crossfade, so its
                                // install skips the fade and records the new cover outright; an
                                // animated install cross-fades as today.
                                kawarp.pushAlbum(album, !backgroundStill,
                                        track != null ? PlayerArt.key(track) : null);
                                albumLanded = album != null;
                                if (album != null) {
                                    // F7: the key records on a build that SUCCEEDED only.
                                    builtArtKey = source != null ? source.getBoundArtKey() : null;
                                }
                                invalidate();
                                if (raster != null) {
                                    raster.invalidate();
                                }
                                // Phase 119: a paused, settled field has no loop to draw the
                                // fade - blendFactor is wall-clock, so without the wake the
                                // raster layer would hold the old album at blend ~0 and strand
                                // the crossfade. The loop outlives the fade by construction
                                // (at-rest requires !transitioning) and re-freezes after it.
                                updateAnimationLoop();
                            }
                        });
                    } catch (Throwable t) {
                        blurFailed(t);
                    } finally {
                        recycle(owned);
                    }
                }
            });
            return;
        }
        final int size = TEXTURE_SIZE;
        BLUR_QUEUE.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    Bitmap small = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
                    Canvas canvas = new Canvas(small);
                    // A circular crop keeps a square sleeve from filling the field with corners.
                    android.graphics.Path clip = new android.graphics.Path();
                    clip.addCircle(size * 0.5f, size * 0.5f, size * 0.5f, android.graphics.Path.Direction.CW);
                    canvas.clipPath(clip);
                    Paint draw = new Paint(Paint.FILTER_BITMAP_FLAG);
                    RectF box = new RectF(0f, 0f, size, size);
                    canvas.drawBitmap(owned, null, box, draw);
                    for (int pass = 0; pass < BLUR_PASSES; pass++) {
                        StackBlur.blur(small, BLUR_AMOUNT);
                    }
                    final Bitmap result = small;
                    post(new Runnable() {
                        @Override
                        public void run() {
                            pendingTexture = result;
                            pendingSince = System.currentTimeMillis();
                            albumLanded = true;
                            // F7: the key records on a build that SUCCEEDED only.
                            builtArtKey = source != null ? source.getBoundArtKey() : null;
                            invalidate();
                        }
                    });
                } catch (Throwable t) {
                    blurFailed(t);
                } finally {
                    recycle(owned);
                }
            }
        });
    }

    /**
     * A2: the blur died off the UI thread - a dead bitmap reaching the queue used to kill the
     * runnable there, and nothing ever retried, so the wash stuck for the sheet's life. Name the
     * failure on the Logs page and re-arm one bounded retry; a re-capture is a new bitmap.
     */
    private void blurFailed(final Throwable t) {
        LyricsLog.warn("background", "blur failed - " + t);
        post(new Runnable() {
            @Override
            public void run() {
                if (buildAttempts > 0) {
                    buildAttempts--;
                    scheduleBuild();
                }
            }
        });
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        if (pendingTexture != null) {
            invalidate();
        }
        // A4: a re-parent (the scope flip, the landscape look) detaches the field mid-build; the
        // detach dropped the callback and, in still mode, nothing else ever re-records the
        // raster's layer. One reschedule while this track's album has not landed, and one raster
        // invalidate either way, puts both back.
        if (track != null && !albumLanded) {
            scheduleBuild();
        }
        if (raster != null) {
            raster.invalidate();
        }
        // Phase 120: join the thermal tier's live list before the loop recompute, so a
        // registration seeded on this very attach (an already-hot phone) lands in the
        // right tier at once - the gate below reads the static the seed just wrote.
        LIVE_FIELDS.add(new WeakReference<>(this));
        ensureThermalWatch();
        updateAnimationLoop();
    }

    @Override
    protected void onDetachedFromWindow() {
        attached = false;
        building = false;
        Choreographer.getInstance().removeFrameCallback(buildCallback);
        // Phase 120: the live list keeps no detached fields - the poke would find them
        // through the reference and recompute a loop that no longer matters.
        for (WeakReference<LyricsBackgroundView> ref : LIVE_FIELDS) {
            if (ref.get() == this) {
                LIVE_FIELDS.remove(ref);
            }
        }
        updateAnimationLoop();
        super.onDetachedFromWindow();
    }

    @Override
    public void onVisibilityAggregated(boolean isVisible) {
        super.onVisibilityAggregated(isVisible);
        visible = isVisible;
        updateAnimationLoop();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        // TEMP §BH probe (stripped at green): the field's size change per flip.
        long bhT0 = android.os.SystemClock.elapsedRealtime();
        super.onSizeChanged(w, h, oldw, oldh);
        if (raster != null) {
            raster.updateScale(w, h);
            raster.invalidate();
        }
        PlayerSheet.bhSizeLine("coverField", w, h, bhT0);
    }

    /** One frame callback while the field is on screen and moving, none otherwise. */
    private void updateAnimationLoop() {
        Choreographer choreographer = Choreographer.getInstance();
        choreographer.removeFrameCallback(animCallback);
        lastFrameNanos = 0L;
        lastWarpFrameMs = 0L;
        // Phase 119: a paused field whose drift has settled keeps no frame clock. The at-rest
        // term sits past the null check, so the pre-33 polygon field (kawarp null) is never
        // consulted, and mid-crossfade isAtRest is false by construction - the loop outlives
        // the fade and re-freezes once it settles.
        // Phase 120: the thermal stop is a second trigger beside pause - the stop condition
        // ORs with it (SEVERE implies at least the LIGHT floor, so the settle itself runs
        // at the 30 fps pace, ~3.5 s of chase from full speed), and no frame ever snaps.
        // Phase 132: the static stops are a third - MD3 and Amoled never post a tick, so the
        // warp never runs, the rhythm feed cuts with the same gate and the battery check on
        // Amoled is simply that nothing loops.
        boolean running = active && attached && visible && !backgroundStill && kawarp != null
                && backgroundStyle == PlayerConfig.BACKGROUND_STYLE_FLUID
                && !ambientHoldingPicture()
                && !((!playing || thermalStopped()) && kawarp.isAtRest());
        if (running) {
            choreographer.postFrameCallback(animCallback);
        }
        // The rhythm feed's listening gate rides the loop's lifecycle (Phase 105): the
        // analyzer starves whenever the field is not animating on screen — a closed player, a
        // still field, a detached re-parent, a paused field at rest (Phase 119) — and a mode
        // flip needs no round trip through here, because the feed checks the mode itself.
        // Phase 120: the feed is also cut for the WHOLE thermal-stop settle window, not
        // just at its end - running is still true while the field settles, and with the
        // feed alive every beat would re-kick the envelopes past the rest floor forever
        // (a kick lands every ~0.5 s against bloom's 0.9 s tau, so a playing track never
        // reaches isAtRest). Cut, read() hands a beat-free state and the decays carry the
        // envelopes under the floor; the wavy bar's tempo-follow keeps the cached bpm
        // meanwhile (the Phase 105 r3 soft reset's own design), falling back to 1.0 only
        // if a tempo never locked.
        RhythmController.setListening(running && !thermalStopped());
    }

    /**
     * The device's thermal stop rung (Phase 120): at SEVERE the field settles still
     * whatever the track is doing. The constant is a compile-time inlined int, so the
     * reference itself is safe on every API; the tier it reads only fires from API 30,
     * where the listener is registered.
     */
    private static boolean thermalStopped() {
        return thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE;
    }

    /**
     * The warp's effective cap (Phase 120): the reader's Background framerate pick, with
     * the thermal floor under it - status ≥ LIGHT caps the field at 30 fps whatever the
     * pick, Display included, and each rung only narrows the one above it. Power saving is
     * deliberately not folded here: it stills the field outright through effectOn, so no
     * cap of ours can ever matter there. Read per frame, the established shape (the
     * rhythm mode read beside it does exactly this), so a pick or a status change is live
     * on the next frame with no re-apply round trip.
     */
    private int effectiveCapMs() {
        int capMs = PlayerConfig.backgroundFpsCapMs();
        if (thermalStatus >= PowerManager.THERMAL_STATUS_LIGHT
                && (capMs == 0 || capMs > 1000 / 30)) {
            capMs = 1000 / 30;
        }
        return capMs;
    }

    /**
     * Registers the thermal listener once, on the first attach (Phase 120). API 30+ only,
     * and the anonymous listener is created inside the guard - implementing the interface
     * on the view itself would resolve it at class-link time and crash below 30, while a
     * class never instantiated is never loaded. The seed reads the current status, so a
     * player opened onto an already-hot phone lands in the right tier at once. The
     * registered flag is set before the attempt: a ROM that refuses the service kills the
     * tier for the process rather than retry-spinning every attach, and the reader's own
     * cap keeps working either way.
     */
    private static void ensureThermalWatch() {
        if (thermalRegistered || Build.VERSION.SDK_INT < 30) {
            return;
        }
        thermalRegistered = true;
        try {
            PowerManager power = (PowerManager) ApplicationLoader.applicationContext
                    .getSystemService(Context.POWER_SERVICE);
            PowerManager.OnThermalStatusChangedListener listener =
                    new PowerManager.OnThermalStatusChangedListener() {
                        @Override
                        public void onThermalStatusChanged(int status) {
                            thermalStatus = status;
                            AndroidUtilities.runOnUIThread(() -> pokeThermalTier());
                        }
                    };
            power.addThermalStatusListener(listener);
            thermalStatus = power.getCurrentThermalStatus();
        } catch (Throwable ignored) {
        }
    }

    /**
     * The thermal listener's main-thread poke: every live field recomputes its loop (a
     * SEVERE stop closes it once the settle lands, a status drop re-opens it) and repaints
     * once. Cleared references are pruned on the spot - the list is copy-on-write, so the
     * removal during the iteration is safe.
     */
    private static void pokeThermalTier() {
        for (WeakReference<LyricsBackgroundView> ref : LIVE_FIELDS) {
            LyricsBackgroundView field = ref.get();
            if (field != null) {
                field.applyThermalTier();
            } else {
                LIVE_FIELDS.remove(ref);
            }
        }
    }

    /** One thermal status change: recompute the loop, one repaint. */
    private void applyThermalTier() {
        updateAnimationLoop();
        invalidate();
    }

    /**
     * Whether the track is playing. Paused, the warp settles to a stop and the frame clock drops
     * once the field is at rest (Phase 119); the wake recomputes the loop, so play re-posts from
     * the frozen frame - accumulatedTime is dt-fed, and the chase eases the speed back up through
     * the same per-frame lerp, with no jump either way.
     */
    void setPlaying(boolean value) {
        playing = value;
        updateAnimationLoop();
    }

    /**
     * Whether the player is open at all. A closed player drops the frame clock outright - and so
     * does a paused track once its drift has settled (Phase 119): a still frame while the reader
     * is looking at it, motion resumed from that frame on play.
     */
    void setActive(boolean value) {
        if (active == value) {
            return;
        }
        active = value;
        updateAnimationLoop();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        drawFieldPicture(canvas, false);
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        // The dimness scrim (Phase 132) draws over everything the field painted — the base
        // colour, the raw-cover wash and the raster child's warp — because dispatchDraw runs
        // after the children. Inside drawFieldPicture it would land under the child: the funnel
        // also serves the glass record, whose copy takes its scrim at the funnel's tail.
        if (backgroundStyle == PlayerConfig.BACKGROUND_STYLE_FLUID && dimAlpha > 0) {
            drawScrim(canvas);
        }
    }

    /**
     * The field's current picture, for Phase 121's glass backdrop: everything the screen shows
     * of this view, drawn into the backdrop's own record. The difference from {@link #onDraw}
     * is the field itself - on screen the raster child carries the warp's picture, while the
     * backdrop has no child to draw through and paints the same shader straight in (the
     * polygon field below API 33 is drawn by both paths identically - its fade bookkeeping is
     * wall-clock, so the record and the onDraw reading the same state agree).
     */
    void drawBackdropContent(Canvas canvas) {
        drawFieldPicture(canvas, true);
        // The ambient's colours refract through the glass fills too — the record path cannot
        // see children (the raster is re-painted by hand for the same reason), so the ambient
        // draws itself in here at the field's size. The gate rides the ambient's DRAWING
        // state, not the showing flag: the drop's fade-out keeps painting (the fills fade
        // with the screen) after the showing flag has already released the gates.
        if (canvasAmbient != null && canvasAmbient.isDrawing()) {
            canvasAmbient.drawInto(canvas, getWidth(), getHeight());
        }
        // §007: the scrim LAST — the screen's own order. The view's dispatchDraw draws it
        // over the children (the raster and the ambient alike); the glass record used to
        // take it inside drawFieldPicture instead, under the ambient's drawInto above, so
        // the fills' refraction read the glow undimmed — brighter than the page behind the
        // buttons whenever the ambient was up and the page stood still (the reader's
        // 2026-12-29 report: the paused rotate-in, and the cover through a canvasless
        // lookup window — "the background blur is the correct region, it's just brighter
        // background"; while playing the per-frame re-records hid it in the motion).
        if (backgroundStyle == PlayerConfig.BACKGROUND_STYLE_FLUID && dimAlpha > 0) {
            drawScrim(canvas);
        }
    }

    private void drawFieldPicture(Canvas canvas, boolean forGlassBackdrop) {
        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0) {
            return;
        }
        // The static stops (Phase 132) always have a picture — Amoled is black before any album
        // arrives and MD3 falls to the last surface tone until the palette lands — so the
        // pageWide fallback below never gates them, and neither the wash nor the warp runs. No
        // API gate either: drawColor draws identically on the shader and the soft path.
        if (backgroundStyle == PlayerConfig.BACKGROUND_STYLE_MD3) {
            canvas.drawColor(flatTone);
            return;
        }
        if (backgroundStyle == PlayerConfig.BACKGROUND_STYLE_AMOLED) {
            canvas.drawColor(0xff000000);
            return;
        }
        if (pageWide && !hasPicture()) {
            // No Kawarp on this device and no texture yet (low performance mode, or the artwork
            // has not arrived): leave the pixels alone so the sheet's surface shows through,
            // which is the default look rather than a black page.
            return;
        }
        canvas.drawColor(surfaceColor);

        if (kawarp != null) {
            // A5 gates the wash: valid for the track it was captured for, gone the moment the
            // track changes or the build loop gives up. The healthy first-frames window is
            // unchanged - the capture lands within a frame or two of the bind.
            if (washValid && !kawarp.hasAlbum() && lastArtwork != null && !lastArtwork.isRecycled()) {
                // The blurred album is built off the UI thread, so for the first frames there is
                // nothing to shade with. Paint the cover itself through the field's own filter: the
                // panel then opens on the track's colour instead of a black rectangle. It is
                // centre-cropped, never stretched to the view: the field is a near-square box in
                // one scope and a tall page in another, and a square sleeve spread over that read
                // as one stretched frame before the warp took over. The picture reads through at
                // a third of its strength (the held branch 1.12.122's lift, which main never got):
                // a full-bleed sleeve for those frames flashed the artwork across the whole page
                // on every new track; a wash keeps the colour intent without the picture flash.
                float side = Math.max(width, height);
                float left = (width - side) * 0.5f;
                float top = (height - side) * 0.5f;
                dest.set(left, top, left + side, top + side);
                paint.setAlpha(77);
                int save = canvas.save();
                canvas.clipRect(0f, 0f, width, height);
                canvas.drawBitmap(lastArtwork, null, dest, paint);
                canvas.restoreToCount(save);
                paint.setAlpha(255);
            }
            if (forGlassBackdrop && !(!kawarp.hasAlbum() && lastArtwork != null)) {
                // The backdrop's copy of the raster child's picture (KawarpRasterView.onDraw's
                // condition verbatim: during the wash window the layer clears and the wash is
                // the whole picture, so the shader stays out of it here too). The warp is
                // resolution-free - the shader fills whatever the scaled rect covers, at the
                // backdrop record's own pixel budget.
                canvas.save();
                canvas.scale((float) width / KawarpField.CANVAS_WIDTH,
                        (float) height / KawarpField.CANVAS_HEIGHT);
                kawarp.draw(canvas, KawarpField.CANVAS_WIDTH, KawarpField.CANVAS_HEIGHT);
                canvas.restore();
            }
            // Once the album is in, the raster view draws the shader over this base colour - its
            // grade is the whole dim, as in the app. The reader's dimness scrim (Phase 132) is
            // the one thing over it: on screen it rides dispatchDraw, and the glass record takes
            // it in drawBackdropContent, after the ambient's own draw — the screen's order.
            return;
        }

        long now = System.currentTimeMillis();
        // The new texture fades in over a second; the old one is dropped afterwards.
        float fade = 1f;
        if (pendingTexture != null) {
            fade = LyricsMotion.clamp01((now - pendingSince) / (float) CROSS_FADE_MS);
            if (fade >= 1f) {
                recycle(texture);
                texture = pendingTexture;
                pendingTexture = null;
                textureSince = now;
            }
        }
        if (pendingTexture != null) {
            drawField(canvas, pendingTexture, width, height, now, fade);
        }
        if (texture != null) {
            drawField(canvas, texture, width, height, now, 1f);
        }
        // The pre-33 polygon field's own glass tail (Phase 132): the scrim moved to
        // drawBackdropContent (§007 — the ambient draws under it there, the screen's order).
    }

    /** True when the field has anything at all to paint. */
    private boolean hasPicture() {
        // The wash counts only while it is valid (A5): a stale lastArtwork from a previous
        // track must not hold the page-wide fallback open - the sheet's surface is the answer
        // when this track has nothing yet.
        return (washValid && lastArtwork != null) || texture != null || pendingTexture != null
                || (kawarp != null && kawarp.hasAlbum());
    }

    private void drawField(Canvas canvas, Bitmap bitmap, int width, int height, long now, float alpha) {
        if (bitmap == null || bitmap.isRecycled() || alpha <= 0f) {
            return;
        }
        float rotation = backgroundStill ? 0f : (now - textureSince) / 1000f * ROTATION_SPEED;
        float longer = Math.max(width, height) * BACKGROUND_SIZE;

        paint.setAlpha(Math.round(255f * alpha));
        int circles = backgroundStill ? 1 : CIRCLE_COUNT;
        for (int i = 0; i < circles; i++) {
            float radius = longer * CIRCLE_RADIUS[i];
            float cx = width * CIRCLE_X[i];
            float cy = height * CIRCLE_Y[i];
            if (!backgroundStill) {
                float orbit = rotation * CIRCLE_SPEED[i];
                cx += (float) Math.cos(orbit) * longer * 0.08f;
                cy += (float) Math.sin(orbit) * longer * 0.08f;
            }
            int save = canvas.save();
            canvas.rotate((float) Math.toDegrees(rotation * CIRCLE_SPEED[i]),
                    cx, cy);
            dest.set(cx - radius, cy - radius, cx + radius, cy + radius);
            canvas.drawBitmap(bitmap, null, dest, paint);
            canvas.restoreToCount(save);
        }
        paint.setAlpha(255);
    }

    private static void recycle(Bitmap bitmap) {
        if (bitmap != null && !bitmap.isRecycled()) {
            bitmap.recycle();
        }
    }

    /**
     * The API-33 field's raster: a 300×150 view - the reference's WebGL backbuffer size - on a
     * hardware layer, scaled up to fill the field. The shader fills ~45 000 layer pixels a frame
     * and the GPU stretches the finished texture, which is the app's own pipeline
     * (KawarpBackground.kt rasterises into a fixed 300×150 offscreen layer and scales it
     * bilinearly). A plain hardware Bitmap cannot be drawn into at all on this API ("can't create
     * mutable bitmap with Config.HARDWARE"), so the layer is the raster rather than a bitmap.
     *
     * <p>The whole draw ladder lives in {@link KawarpField#draw}: hardware layer canvas runs the
     * shader, a driver that refuses it (or a software layer when the sheet's canvas is software)
     * falls to the blurred-cover soft field, all at layer size.
     */
    private final class KawarpRasterView extends View {

        KawarpRasterView(Context context) {
            super(context);
            setWillNotDraw(false);
            setLayerType(LAYER_TYPE_HARDWARE, null);
            // Scale from the top-left corner, the reference's TransformOrigin(0, 0) - the default
            // pivot is the view's centre, which shifts the stretched field half a screen over.
            setPivotX(0f);
            setPivotY(0f);
        }

        void updateScale(int width, int height) {
            setScaleX(width / (float) KawarpField.CANVAS_WIDTH);
            setScaleY(height / (float) KawarpField.CANVAS_HEIGHT);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            // A layer keeps whatever was last drawn, so the two no-field states must clear it or
            // stale shader content would linger over the sheet: page-wide with nothing to show
            // (the sheet's own background is the fallback), and the raw-cover first frames, which
            // the parent is painting on its own canvas right now. What it keeps is only correct
            // if the album install was instant: the still path's one draw has to catch the
            // crossfade settled, which is why buildTexture installs without fading and setStill
            // settles the transition before this re-record.
            if ((pageWide && !hasPicture()) || (kawarp != null && !kawarp.hasAlbum() && lastArtwork != null)) {
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);
                return;
            }
            kawarp.draw(canvas, KawarpField.CANVAS_WIDTH, KawarpField.CANVAS_HEIGHT);
        }
    }
}
