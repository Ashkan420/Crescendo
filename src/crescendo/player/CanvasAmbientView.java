package crescendo.player;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;

import org.telegram.messenger.AndroidUtilities;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The page's backdrop while the cover shows a Spotify Canvas: the canvas itself, sampled at
 * 96 px / 33 ms, drawn into an image 80 px wide, blurred and graded there and stretched over
 * the page bilinearly, so the whole effect costs a few thousand pixels instead of a full-screen
 * pass. The verbatim port of the reference's {@code CanvasAmbient} (CanvasAmbient.kt:120-152)
 * with the sheet's own couplings: the reveal's 900 ms ride the reference's
 * {@code cubic-bezier(0.23, 1, 0.32, 1)} (PathInterpolator), and the image is KEPT across songs,
 * so the next canvas blends in over the last one's glow.
 *
 * <p>One divergence from the reference, deliberate: the reference allocates a fresh Bitmap per
 * frame ({@code Bitmap.createBitmap(pixels, …)} in a Compose state); this view re-uses one
 * bitmap per image size and feeds it with {@code setPixels} — the sheet's no-allocation-in-draw
 * rule, and a 33 ms allocation cadence is exactly the churn the rule exists for.
 *
 * <p>Lives inside {@link LyricsBackgroundView}, above the field's raster; the field pauses its
 * warp loop while the ambient holds the picture and resumes when it lets go. The draw runs off
 * the sampler's GL thread on a worker of its own — the reference's {@code withContext(Default)}.
 */
final class CanvasAmbientView extends View {

    /** The sampler's cadence: canvases run 24–30 fps, so faster buys nothing. */
    private static final int SAMPLE_LONG_SIDE = 96;
    private static final long AMBIENT_INTERVAL_MS = 33;
    /** The image is drawn AMBIENT_WIDTH px wide, whatever the page's aspect. */
    private static final int AMBIENT_WIDTH = 80;
    /** The reference's stage reveal: STAGE_FADE_MS on the 0.23,1,0.32,1 bezier. */
    private static final long REVEAL_MS = 900;
    private static final Interpolator REVEAL_CURVE = new PathInterpolator(0.23f, 1f, 0.32f, 1f);
    /** The drop's crossfade to the fluid (the reader's r10 ask): the image fades out over
     *  the resuming warp on the same bezier, half the reveal's length. */
    private static final long FADE_OUT_MS = 450;

    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    /** The stretch target, reused every draw — allocation in a draw path is a bug. */
    private final RectF dst = new RectF();
    private final AtomicReference<MotionCoverStream.Sample> pending = new AtomicReference<>();
    /** §BH (F6): the one-shot shutdown at detach made any re-attach execute on a
     *  shut-down pool — a latent kill for the wash on attach/detach churn (the rotation
     *  family re-seats the ambient). The executor re-creates on attach. */
    private ExecutorService worker = newWorker();

    private static ExecutorService newWorker() {
        return Executors.newSingleThreadExecutor();
    }
    private final Runnable drain = new Runnable() {
        @Override
        public void run() {
            while (true) {
                MotionCoverStream.Sample sample = pending.getAndSet(null);
                if (sample == null) {
                    return;
                }
                drawSample(sample);
            }
        }
    };

    private MotionCoverStream stream;
    private Runnable samplerStop;
    private AmbientImage image;
    private Bitmap bitmap;
    private android.animation.ValueAnimator reveal;
    private float revealValue;
    private boolean attached;
    /** The drop's fade-out is running; its end action owns the terminal state and must not
     *  fire once an attach has reversed the fade (the raced-attach rule). */
    private boolean fadingOut;
    /** The reveal's clock starts at the FIRST FRAME, not at the attach (the reader's r11):
     *  the stream's open spends ~a second before any pixel exists, and a reveal that ran
     *  during that wait landed the image at near-full alpha — a snap-on. Armed here, fired
     *  by the sampler's first landing. */
    private boolean revealPending;

    CanvasAmbientView(Context context) {
        super(context);
        setVisibility(GONE);
    }

    /** Seats the sampler on {@code stream}; the reveal fades in over the field underneath.
     *  A running fade-out reverses into the reveal from wherever it got to — a canvas
     *  answering while the previous one is still fading in is one continuous motion (the
     *  raced-attach rule). */
    void attach(MotionCoverStream newStream) {
        detach();
        attached = true;
        fadingOut = false;
        revealPending = true;
        stream = newStream;
        // The ambient is the canvas's on-screen consumer in the §O build (there is no video
        // seat): without claiming onScreen the §C play gate never opens, the player stays
        // paused forever, and the sampler starves after the decoder's single first frame —
        // the field shows nothing while the glass refraction catches that one frame.
        stream.onScreen(true);
        setVisibility(VISIBLE);
        setAlpha(1f);
        // The reveal itself waits for the first frame (the field's revealPending note).
        samplerStop = stream.addSampler(SAMPLE_LONG_SIDE, AMBIENT_INTERVAL_MS,
                new MotionCoverStream.SamplerCallback() {
                    @Override
                    public void onFrame(MotionCoverStream.Sample sample) {
                        // Conflated: only the latest frame waits; a slow draw drops the rest
                        // (the reference's Channel.CONFLATED).
                        pending.set(sample);
                        try {
                            worker.execute(drain);
                        } catch (RejectedExecutionException rejected) {
                            // §BH (F6): the detach window's race — the sampler's last
                            // frame landing after the shutdown. The pending frame dies
                            // with the detach; nothing to drain.
                        }
                    }
                });
    }

    /** The sampler comes off; the image stays up (kept across songs) until the caller hides. */
    void detach() {
        attached = false;
        if (samplerStop != null) {
            samplerStop.run();
            samplerStop = null;
        }
        if (stream != null) {
            // The screen claim goes back with the sampler — a re-attach re-claims through
            // the attach path (the counter stays balanced).
            stream.onScreen(false);
            stream = null;
        }
    }

    /**
     * §BD walk r1: whether this stream is already the attached one. A same-stream
     * re-attach (a rotate's re-seat, a settings flip, a child sheet's pass) must not cycle
     * the sampler: the attach resets the reveal to wait for a NEW frame, and a PAUSED song
     * never delivers one — the wash fell to the plain fluid until the next frame (the
     * reader's report, on the rotate and on opening the equalizer/queue). The caller keeps
     * its seats.
     */
    boolean isAttachedTo(MotionCoverStream candidate) {
        return attached && stream != null && stream == candidate;
    }

    /** True once the reveal has landed — the field's own warp is covered and can stop paying. */
    boolean isRevealed() {
        return attached && revealValue >= 1f;
    }

    /** The glass record's per-frame hook: the fills' re-records ride this (onWarpTick's shape). */
    interface FrameListener {
        void onAmbientFrame();
    }

    private FrameListener frameListener;

    void setFrameListener(FrameListener listener) {
        frameListener = listener;
    }

    /** §AS (walk r1): the sheet's auto-hide hook — fired at the reveal's START (the canvas's
     *  first frame, the same moment the tint drop lands), not at the reveal's end. */
    private Runnable revealStartedListener;

    void setRevealStartedListener(Runnable listener) {
        revealStartedListener = listener;
    }

    /** §AX (walk r3): the ambient is UP from the reveal's first tick to the fade-out's end —
     *  the sheet's tint drop and the settle logic gate on this, because a paused song
     *  delivers no frames to re-evaluate on: the state must be durable, not a value read. */
    private boolean up;

    boolean isUp() {
        return up;
    }

    /**
     * The glass record's read: the backdrop's draw path cannot see children (the raster is
     * re-painted by hand for the same reason), so the fills' refraction asks for the ambient's
     * bitmap here, at the field's size, with the reveal riding the paint's alpha.
     */
    void drawInto(Canvas canvas, int width, int height) {
        Bitmap current = bitmap;
        if (current == null || revealValue <= 0f) {
            return;
        }
        dst.set(0, 0, width, height);
        paint.setAlpha(Math.round(255f * revealValue));
        canvas.drawBitmap(current, null, dst, paint);
    }

    /** The structural kill (a style flip away from Fluid): everything down at once, the
     *  held image with it — the next attach starts from a clean field. */
    void hide() {
        detach();
        if (reveal != null) {
            reveal.cancel();
            reveal = null;
        }
        fadingOut = false;
        revealValue = 0f;
        image = null;
        bitmap = null;
        setVisibility(GONE);
    }

    /**
     * The drop's crossfade (the reader's r10: "a crossfade to and from fluid and ambient"):
     * the sampler comes off at once — the image freezes — and the picture fades out over
     * the warp that resumes beneath it (the field's loop un-pauses the moment the showing
     * flag drops, so the fluid is already moving under the fade). The image is CLEARED at
     * the end: the r9 rule is that the previous song's canvas does not intervene, and the
     * old keep-across-songs bitmap was exactly the "frame of a canvas i went next song on"
     * the walk caught — the next attach's reveal faded the stale frame in before the new
     * stream's first sample swapped it. Every terminal state clears it now.
     */
    void fadeOut() {
        detach();
        if (bitmap == null || revealValue <= 0f) {
            finishHide();
            return;
        }
        fadingOut = true;
        if (reveal != null) {
            reveal.cancel();
        }
        reveal = android.animation.ValueAnimator.ofFloat(revealValue, 0f);
        reveal.setDuration(FADE_OUT_MS);
        reveal.setInterpolator(REVEAL_CURVE);
        reveal.addUpdateListener(new android.animation.ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(android.animation.ValueAnimator animation) {
                // The paint's alpha stays the fade's single source; the listener poke re-records
                // the glass fills and the backdrop with the fading image (the sampler is off —
                // its frame cadence no longer drives them).
                revealValue = (float) animation.getAnimatedValue();
                invalidate();
                if (frameListener != null) {
                    frameListener.onAmbientFrame();
                }
            }
        });
        reveal.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                if (fadingOut) {
                    finishHide();
                }
            }
        });
        reveal.start();
    }

    /** Whether the ambient is currently painting anything — the glass record's gate: the
     *  fade-out keeps painting after the showing flag has released the sheet's gates, and
     *  the fills must fade with the screen, not jump. */
    boolean isDrawing() {
        return getVisibility() == VISIBLE && revealValue > 0f && bitmap != null;
    }

    /** The fade's terminal state: the picture down, the held image gone, the field clean. */
    private void finishHide() {
        fadingOut = false;
        up = false;
        revealValue = 0f;
        image = null;
        bitmap = null;
        setVisibility(GONE);
        invalidate();
        // §AX (walk r3): the tint drop's restore waits for this — the fade-out's last tick
        // still had the ambient up, and nothing pokes after it. One final update.
        if (frameListener != null) {
            frameListener.onAmbientFrame();
        }
    }

    private void startReveal() {
        if (reveal != null) {
            reveal.cancel();
        }
        // §AX (walk r3): the ambient is up from this instant — the tint drop's gate and the
        // settle logic read the state, not a value a paused song would never tick again.
        up = true;
        reveal = android.animation.ValueAnimator.ofFloat(revealValue, 1f);
        reveal.setDuration(REVEAL_MS);
        reveal.setInterpolator(REVEAL_CURVE);
        reveal.addUpdateListener(new android.animation.ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(android.animation.ValueAnimator animation) {
                // The paint's alpha is the fade's single source (both onDraw and the glass
                // record's drawInto read it) — the view's own setAlpha would multiply a
                // second revealValue on top, and the glass refraction then led the field
                // through the whole 900 ms (the reader's walk r3: the buttons showed the
                // ambient sooner than the background).
                revealValue = (float) animation.getAnimatedValue();
                invalidate();
                // §AX (walk r3): the reveal's ticks drive the sheet's re-records and the
                // backdrop's redraws too — a paused song's reveal window is the ONLY thing
                // ticking (no video frames), and the melt band and the glass reflections
                // need them to converge with the ambient.
                if (frameListener != null) {
                    frameListener.onAmbientFrame();
                }
            }
        });
        // §AS (walk r1): the auto-hide's base is the canvas's first frame — the reveal's
        // start — fired here, before the animator even runs.
        if (revealStartedListener != null) {
            revealStartedListener.run();
        }
        reveal.start();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        // A size change rebuilds the image at the new aspect — but the PICTURE STAYS. The
        // reference's own remember(pageSize) drops the accumulated glow because the reference
        // re-samples every frame; a paused song never delivers one, so a rotate or a child
        // sheet's bar re-show (the queue sheet's dialog takes focus and the parent's bar
        // re-shows, growing the decor's content insets) left the ambient with no bitmap and
        // the wash fell to the plain fluid until the next frame — the reader's carried
        // §BD fluid reset, invisible to the attach/detach caller trace. The old bitmap
        // stretches to the new size until the next sample lands (a paused song holds it);
        // the accumulator still drops, so the next frame rebuilds the glow at the new shape.
        image = null;
    }

    /** The sampler's frame → the ambient's image → the reusable bitmap → one invalidate. */
    private void drawSample(final MotionCoverStream.Sample sample) {
        if (!attached || sample.pixels.length == 0) {
            return;
        }
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        // §BH: the drain's locals snapshot — the UI thread nulls image/bitmap (hide,
        // finishHide, onSizeChanged's rotate rebuild) while the pool draws, and the
        // field reads after the create block raced straight into the null (the
        // AmbientImage.width NPE in the drain pool: three FATALs across 638/639, two
        // more on the 1.12.652 rotate — the 640 record's "locals snapshot drops a
        // lost-race frame" never landed; its commit touched three files, this one
        // none). A frame that loses the race now DROPS instead of the process.
        AmbientImage img = image;
        Bitmap bmp = bitmap;
        if (img == null || bmp == null) {
            int height = Math.max(1, Math.round(AMBIENT_WIDTH * (float) h / w));
            img = new AmbientImage(AMBIENT_WIDTH, height);
            bmp = Bitmap.createBitmap(AMBIENT_WIDTH, height, Bitmap.Config.ARGB_8888);
            image = img;
            bitmap = bmp;
        }
        final int[] pixels = img.draw(sample.pixels, sample.width, sample.height);
        bmp.setPixels(pixels, 0, img.width, 0, 0, img.width, img.height);
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                if (attached) {
                    if (revealPending) {
                        // The reveal's clock starts here — the first frame's landing (the
                        // field's revealPending note).
                        revealPending = false;
                        startReveal();
                    }
                    invalidate();
                    // The glass fills re-record per ambient frame — the same ride the warp's
                    // tick gives them (GlassBackdrop.onWarpTick), otherwise the refraction
                    // shows the field without the ambient.
                    if (frameListener != null) {
                        frameListener.onAmbientFrame();
                    }
                }
            }
        });
    }

    @Override
    protected void onDraw(Canvas canvas) {
        Bitmap current = bitmap;
        if (current == null || revealValue <= 0f) {
            return;
        }
        // Bilinear stretch: the image is already blurred, so scaling it up only softens it more.
        paint.setAlpha(Math.round(255f * revealValue));
        dst.set(0, 0, getWidth(), getHeight());
        canvas.drawBitmap(current, null, dst, paint);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        // §BH (F6): a re-attach of a detached-and-shut-down view re-creates the drain
        // pool — the one-shot shutdown stops being a lifetime sentence for the wash.
        if (worker.isShutdown()) {
            worker = newWorker();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        detach();
        worker.shutdown();
    }

    private static void AndroidUtilities_runOnMain(Runnable runnable) {
        android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
        handler.post(runnable);
    }
}
