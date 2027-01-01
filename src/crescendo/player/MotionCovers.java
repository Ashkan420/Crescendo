package crescendo.player;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import androidx.media3.common.MediaItem;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;

import java.io.File;
import java.util.HashMap;

/**
 * The process-wide stream registry: one player per URL, refcounted acquire/release, the shared
 * pause gate, and the capability probe. The verbatim port of the reference's
 * {@code MotionCovers} (MotionCover.kt:303-410, v0.19.0) minus the pieces this host cannot
 * carry:
 *
 * <ul>
 * <li><b>The 256 MiB stream cache is gone</b> — {@code SimpleCache}/{@code CacheDataSource}
 * are stripped from both exteraGram jars (the Phase 68 plan's recorded divergence). The MP4
 * rides a plain {@link DefaultHttpDataSource} with the reference's browser User-Agent, and a
 * canvas re-streams on a later play. The lookups stay memoised; only the bytes repeat.</li>
 * <li><b>The pause gate is one switch</b> — the reference's per-LoopKind picker collapses into
 * {@link #setMusicPaused} (the body's own rule: a loop holds its frame when the music pauses).
 * 68e's animated covers can grow the kinds back.</li>
 * <li><b>The player is built by hand</b> — the host's R8-stripped {@code ExoPlayer.Builder}
 * lost {@code setMediaSourceFactory}, so the browser-UA source is built directly
 * ({@code ProgressiveMediaSource.Factory → createMediaSource → player.setMediaSource}, the
 * javap-verified route in both jars) instead of the reference's Builder configuration.</li>
 * </ul>
 *
 * <p>Main thread only for the registry calls; the stream's own work runs on its threads.
 */
public final class MotionCovers {

    /** The reference's browser User-Agent (MotionCover.kt:408) — canvas/cover CDNs edge-check. */
    private static final String BROWSER_UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";

    // The host jar's R8 stripped the media3 constant fields (javap on C: only the UUIDs
    // survive; Player's constants are gone the same way), so the two the builder needs ride
    // as the literals they are: C.TRACK_TYPE_AUDIO = 0, Player.REPEAT_MODE_ONE = 1.
    private static final int TRACK_TYPE_AUDIO = 0;
    private static final int REPEAT_MODE_ONE = 1;

    /** Streams by URL, with how many hold each. Main thread. */
    private static final HashMap<String, MotionCoverStream> STREAMS = new HashMap<>();

    private static volatile boolean musicPaused;
    private static Boolean supported;

    private MotionCovers() {
    }

    /**
     * The one-time capability probe: everything the playback side touches must resolve on this
     * host, or the whole feature reports none and every consumer keeps the still cover — the
     * degrade guarantee's door. The compile jars carry the surface (verified for both), but a
     * weird host build can strip what the app itself never uses, so this stands between the
     * jar check and the reader.
     */
    public static boolean isSupported() {
        Boolean known = supported;
        if (known != null) {
            return known;
        }
        boolean ok;
        try {
            Class.forName("androidx.media3.exoplayer.ExoPlayer");
            Class.forName("androidx.media3.exoplayer.ExoPlayer$Builder");
            Class.forName("androidx.media3.common.VideoSize");
            Class.forName("androidx.media3.exoplayer.source.ProgressiveMediaSource");
            Class.forName("androidx.media3.datasource.DefaultHttpDataSource");
            Class.forName("androidx.media3.datasource.FileDataSource");
            ok = true;
        } catch (Throwable t) {
            ok = false;
        }
        supported = ok;
        return ok;
    }

    /**
     * Whether the loops hold their frames right now: the music's own pause state, pushed by the
     * sheet's play-state pass. The reference's per-LoopKind picker collapses into this one gate
     * — a paused song holds every loop (the body's rule).
     */
    static void setMusicPaused(boolean paused) {
        if (musicPaused == paused) {
            return;
        }
        musicPaused = paused;
        for (MotionCoverStream stream : STREAMS.values()) {
            stream.sync();
        }
    }

    static boolean pausedNow(String url) {
        return musicPaused;
    }

    /** The stream of {@code url}, held by this acquire: one player for every view of it. */
    static MotionCoverStream acquire(Context context, String url) {
        MotionCoverStream stream = STREAMS.get(url);
        if (stream == null) {
            sweepOnce(context);
            // The acquire's timeline, for the §AA lever's numbers: the player build runs on
            // the main thread (the known tens-of-ms hitch), the first frame measures the
            // whole delivery from here. Logging only — nothing gates on these values.
            long t0 = SystemClock.elapsedRealtime();
            ExoPlayer player = player(context, url);
            LyricsLog.info("canvas", "acquire: player built in "
                    + (SystemClock.elapsedRealtime() - t0) + " ms");
            stream = new MotionCoverStream(url, player, t0);
            STREAMS.put(url, stream);
        }
        stream.users++;
        return stream;
    }

    /** The cache sweep runs once per process, on the first new-stream acquire. */
    private static boolean swept;

    private static void sweepOnce(Context context) {
        if (swept) {
            return;
        }
        swept = true;
        CanvasVideoCache.sweep(new File(context.getCacheDir(), CanvasVideoCache.DIR_NAME),
                System.currentTimeMillis());
    }

    /**
     * Lets go of a stream; the last one out releases it a moment later, so a view handing over
     * to another keeps the same player (the reference's deferred release).
     */
    static void release(final MotionCoverStream stream) {
        stream.users--;
        if (stream.users > 0) {
            return;
        }
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                if (stream.users > 0) {
                    return;
                }
                if (STREAMS.get(stream.url) == stream) {
                    STREAMS.remove(stream.url);
                }
                stream.release();
            }
        });
    }

    /**
     * The muted, repeat-one, audio-less player the reference builds (MotionCover.kt:368-400),
     * with {@link CanvasCacheDataSource} under the source factory — the stream cache the
     * reference's SimpleCache carried, hand-rolled because those classes are stripped from
     * this host's jars (the Phase 68 plan's recorded divergence).
     */
    private static ExoPlayer player(Context context, String url) {
        DefaultHttpDataSource.Factory upstream = new DefaultHttpDataSource.Factory()
                .setUserAgent(BROWSER_UA);
        DataSource.Factory sourceFactory = new CanvasCacheDataSource.Factory(upstream,
                CanvasVideoCache.dir(context.getCacheDir()));
        ProgressiveMediaSource source = new ProgressiveMediaSource.Factory(sourceFactory)
                .createMediaSource(MediaItem.fromUri(url));
        ExoPlayer player = new ExoPlayer.Builder(context).build();
        // Never asks for audio focus (the default), so the music app is left alone.
        player.setVolume(0f);
        player.setRepeatMode(REPEAT_MODE_ONE);
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setTrackTypeDisabled(TRACK_TYPE_AUDIO, true)
                .build());
        player.setMediaSource(source);
        player.prepare();
        // Started once a view of it is on screen (MotionCoverStream.sync).
        player.setPlayWhenReady(false);
        return player;
    }
}
