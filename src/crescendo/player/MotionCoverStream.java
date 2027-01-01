package crescendo.player;

import android.graphics.SurfaceTexture;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Surface;

import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.exoplayer.ExoPlayer;

/**
 * One animated cover playing, shared by everything that shows or samples it. The player decodes
 * once, into a texture of this stream's own; each new frame is then drawn from there into every
 * view showing it ({@link #addView}) and, a few times a second, into a small copy for whoever
 * samples it ({@link #addSampler}). A player can only feed one surface, so this is what lets
 * the cover slot and, later, the ambient show one decode. The verbatim port of the reference's
 * {@code MotionCoverStream} (MotionCoverStream.kt:39-122, v0.19.0).
 *
 * <p>Main thread, apart from the sampler callbacks. {@link MotionCovers} owns the refcount and
 * releases it once nothing holds it.
 */
public final class MotionCoverStream {

    /** The sampler's frame delivery, on the stream's own GL thread. */
    public interface SamplerCallback {
        void onFrame(Sample sample);
    }

    /** The video shape's first arrival (and any change), on the main thread. */
    public interface AspectListener {
        void onAspectChanged(float aspect);
    }

    /** The player's failure, on the main thread — the reference's onFailed (MotionCover.kt:239). */
    public interface FailureListener {
        void onPlayerError(Exception error);
    }

    /** A small copy of one frame: {@code width}×{@code height} ARGB pixels, top row first. */
    public static final class Sample {
        public final int[] pixels;
        public final int width;
        public final int height;
        public final long copyNanos;

        Sample(int[] pixels, int width, int height, long copyNanos) {
            this.pixels = pixels;
            this.width = width;
            this.height = height;
            this.copyNanos = copyNanos;
        }
    }

    final String url;
    final ExoPlayer player;

    /**
     * The acquire's clock anchor (MotionCovers.acquire's t0, before the player build) —
     * our addition, not the reference's: the first-frame and error timeline lines measure
     * the whole delivery from it (the §AA lever's numbers; logging only, nothing gates).
     */
    // Package-private (§BH): the backdrop's view-side first-frame line reads this clock —
    // decode and display are two different proofs, and each logs its own line now.
    final long createdAtMs;

    /** How many hold it; {@link MotionCovers} releases it once none do. */
    int users;

    private int onScreen;
    /** How many of those are covered by something opaque: they don't keep it looping. */
    private int covered;
    /** Whether the player has drawn a frame yet; until it has, there's nothing to hold. */
    private boolean drawn;
    private boolean released;
    /** §BH (F3): the player errored — a failed stream cannot hold the card's hidden
     *  state, whatever its url says. Set beside the listener post; read by the sheet's
     *  escape gate and the seat bails. */
    private volatile boolean failed;
    /** The video's width over its height once it's known, else 0. */
    private volatile float videoAspect;
    private AspectListener aspectListener;
    private FailureListener failureListener;
    private final VideoFanOut fanOut = new VideoFanOut();

    MotionCoverStream(String url, ExoPlayer player, long createdAtMs) {
        this.url = url;
        this.player = player;
        this.createdAtMs = createdAtMs;
        player.addListener(new Player.Listener() {
            @Override
            public void onRenderedFirstFrame() {
                if (drawn) {
                    return;
                }
                drawn = true;
                LyricsLog.info("canvas", "first frame +"
                        + (SystemClock.elapsedRealtime() - createdAtMs) + " ms ("
                        + CanvasCacheDataSource.lastSource + ")");
                sync();
            }

            @Override
            public void onPlayerError(androidx.media3.common.PlaybackException error) {
                failed = true;
                if (!drawn) {
                    LyricsLog.info("canvas", "player error +"
                            + (SystemClock.elapsedRealtime() - createdAtMs) + " ms: "
                            + error.getMessage());
                }
                FailureListener listener = failureListener;
                if (listener != null) {
                    MAIN_POSTER.post(new Runnable() {
                        @Override
                        public void run() {
                            FailureListener l = failureListener;
                            if (l != null) {
                                l.onPlayerError(error);
                            }
                        }
                    });
                }
            }

            @Override
            public void onVideoSizeChanged(VideoSize videoSize) {
                fanOut.setVideoSize(videoSize.width, videoSize.height);
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoAspect = videoSize.width * videoSize.pixelWidthHeightRatio
                            / videoSize.height;
                    AspectListener listener = aspectListener;
                    if (listener != null) {
                        listener.onAspectChanged(videoAspect);
                    }
                }
            }
        });
        Handler main = new Handler(Looper.getMainLooper());
        fanOut.start(new VideoFanOut.OnSurface() {
            @Override
            public void onSurface(Surface surface) {
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!released) {
                            MotionCoverStream.this.player.setVideoSurface(surface);
                        }
                    }
                });
            }
        });
    }

    /** Registers the video-shape callback; fires at once with the known aspect, if any. */
    public void setAspectListener(AspectListener listener) {
        aspectListener = listener;
        if (listener != null && videoAspect > 0f) {
            listener.onAspectChanged(videoAspect);
        }
    }

    /** Registers the player-failure callback; a stream that fails to play never shows. */
    public void setFailureListener(FailureListener listener) {
        failureListener = listener;
    }

    /** §BH (F2/F3): a released or errored stream is dead for the sheet's purposes — the
     *  hidden card has nothing behind it. */
    public boolean isUsable() {
        return !released && !failed;
    }

    private static final Handler MAIN_POSTER = new Handler(Looper.getMainLooper());

    public float getVideoAspect() {
        return videoAspect;
    }

    void onScreen(boolean started) {
        onScreen = Math.max(0, onScreen + (started ? 1 : -1));
        sync();
    }

    void cover(boolean isCovered) {
        covered = Math.max(0, covered + (isCovered ? 1 : -1));
        sync();
    }

    /**
     * Plays while on screen, uncovered, and not held with the music (the §C held/covered rule).
     * Held from the start (the app opened on a paused song, or it came in covered), it plays
     * until its first frame is drawn, then holds that, so the views and the samplers have a
     * picture. The reference's operator shape is ported whole: the precedence is
     * {@code (onScreen > 0 && !drawn) || (onScreen - covered > 0 && !pausedNow)}.
     */
    void sync() {
        if (released) {
            return;
        }
        boolean playing = onScreen > 0 && !drawn
                || onScreen - covered > 0 && !MotionCovers.pausedNow(url);
        if (playing) {
            player.play();
        } else {
            player.pause();
        }
    }

    /**
     * Draws every frame into {@code texture} (a TextureView's), from the last one on.
     * {@code onFirstFrame} runs on the main thread once a frame is in it. The stream releases
     * the texture once {@link #removeView} has dropped it, so a TextureView handing it over
     * returns false from {@code onSurfaceTextureDestroyed}.
     */
    public void addView(SurfaceTexture texture, Runnable onFirstFrame) {
        fanOut.addOutput(texture, onFirstFrame);
    }

    /** The view's size changed, which resets its buffers to that size; they go back to the video's. */
    public void resizeView(SurfaceTexture texture) {
        fanOut.resizeOutput(texture);
    }

    public void removeView(SurfaceTexture texture) {
        fanOut.removeOutput(texture);
    }

    /**
     * Hands {@code onFrame} a small copy of a frame (ARGB, rows top first, no more than
     * {@code longSide} on its longer side, the video's shape) at most every {@code intervalMs},
     * on the stream's own thread, with how long the copy took. Returns what stops it.
     */
    public Runnable addSampler(int longSide, long intervalMs, SamplerCallback onFrame) {
        return fanOut.addSampler(longSide, intervalMs, onFrame);
    }

    void release() {
        if (released) {
            return;
        }
        released = true;
        player.release();
        fanOut.release();
    }
}
