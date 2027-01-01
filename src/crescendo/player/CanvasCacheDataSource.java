package crescendo.player;

import android.net.Uri;

import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.FileDataSource;
import androidx.media3.datasource.TransferListener;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * The canvas player's cache front: a completed download of the URL is served straight from
 * disk ({@link FileDataSource}); otherwise the whole MP4 is downloaded once (on ExoPlayer's
 * loader thread, inside open — the same wait the progressive stream would spend on the same
 * bytes) and stored, and every later play — and every re-open of this playback, since
 * ExoPlayer opens an MP4 several times (header probe, the moov seek, data reads) — serves
 * the seekable file. The §AE tee lost to exactly that multi-open pattern (each position-0
 * re-open truncated the part, every partial close discarded it, nothing ever finalized);
 * this shape downloads once and never truncates.
 *
 * <p>The reference's SimpleCache route is not portable (the class is stripped from this
 * host's jars), so this is the hand-rolled equivalent, built on the surfaces both jars
 * carry ({@link DataSource}, {@link DataSpec}, {@link FileDataSource},
 * {@link DefaultHttpDataSource}).
 *
 * <p>The cache side never breaks playback: a vanished file, a failed download, or any
 * cache-side failure falls through to the plain network path — worst case is exactly the
 * pre-cache behaviour.
 *
 * <p>One instance per load cycle (the factory's {@link #createDataSource()}); ExoPlayer
 * drives open/read/close on its loader thread.
 *
 * <p>The host jar's R8 stripped the throws clauses off {@link DataSource} (its open/read/
 * close declare nothing), so these overrides declare none either — the children's runtime
 * exceptions still propagate into the loader, which catches Throwable; the JDK-checked
 * calls ({@link FileOutputStream}) sit inside the catch-Throwable guards.
 */
final class CanvasCacheDataSource implements DataSource {

    /** {@code androidx.media3.common.C}'s constants are R8-stripped from the host jar; the
     *  two this class needs ride as the literals they are (the MotionCovers precedent). */
    private static final long LENGTH_UNSET = -1L;
    private static final int RESULT_END_OF_INPUT = -1;
    /** A response bigger than this is not a canvas — never download it whole, just stream. */
    private static final long MAX_DOWNLOAD_BYTES = 32L * 1024 * 1024;

    /** What fed the last open — the first-frame timeline line reads it ("hit"/"miss"). */
    static volatile String lastSource = "-";

    private final DefaultHttpDataSource.Factory upstreamFactory;
    private final File cacheDir;
    private final DataSource http;
    private final FileDataSource file = new FileDataSource();

    /** The active child: the cache file when serving from disk, else the network source. */
    private DataSource active;
    private boolean downloadFailed;
    private boolean loggedDecision;
    private Map<String, List<String>> responseHeaders = Collections.emptyMap();

    CanvasCacheDataSource(DefaultHttpDataSource.Factory upstreamFactory, File cacheDir) {
        this.upstreamFactory = upstreamFactory;
        this.cacheDir = cacheDir;
        this.http = upstreamFactory.createDataSource();
    }

    /** The per-player factory: one new front (and one fresh network child) per load cycle. */
    static final class Factory implements DataSource.Factory {
        private final DefaultHttpDataSource.Factory upstream;
        private final File cacheDir;

        Factory(DefaultHttpDataSource.Factory upstream, File cacheDir) {
            this.upstream = upstream;
            this.cacheDir = cacheDir;
        }

        @Override
        public DataSource createDataSource() {
            return new CanvasCacheDataSource(upstream, cacheDir);
        }
    }

    @Override
    public void addTransferListener(TransferListener listener) {
        http.addTransferListener(listener);
        file.addTransferListener(listener);
    }

    @Override
    public long open(DataSpec spec) {
        reset();
        String url = spec.uri.toString();
        // The disk path, at ANY position: once the file exists, every open of this
        // playback — the extractor's seeks re-open at offsets — serves the seekable file
        // (FileDataSource honors spec.position). Only a vanished file falls through.
        if (cacheDir != null && CanvasVideoCache.hasComplete(cacheDir, url)) {
            long length = openCachedFile(spec, CanvasVideoCache.finalFile(cacheDir, url));
            if (length >= 0) {
                lastSource = "hit";
                logDecision(spec, "cache: hit");
                return length;
            }
        }
        // The one-shot download, at the file's head only: continuation opens with no file
        // yet are the fallback path's own seeks — straight to the network.
        if (spec.position == 0 && cacheDir != null
                && (spec.length == LENGTH_UNSET || spec.length <= MAX_DOWNLOAD_BYTES)) {
            if (downloadAndStore(spec.uri, url)) {
                long length = openCachedFile(spec, CanvasVideoCache.finalFile(cacheDir, url));
                if (length >= 0) {
                    lastSource = "miss";
                    logDecision(spec, "cache: miss -> download");
                    return length;
                }
            }
        }
        // The network path: a continuation open with no file yet, a response too big to
        // download whole, no writable cache dir, or any cache-side failure — the exact
        // pre-cache behaviour.
        active = http;
        long length = http.open(spec);
        grabHeaders();
        lastSource = "net";
        if (downloadFailed) {
            logDecision(spec, "cache: download failed -> net");
        } else if (spec.position == 0) {
            logDecision(spec, "cache: net (uncached)");
        }
        return length;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) {
        return active.read(buffer, offset, length);
    }

    @Override
    public Uri getUri() {
        return active == null ? null : active.getUri();
    }

    @Override
    public Map<String, List<String>> getResponseHeaders() {
        return responseHeaders;
    }

    @Override
    public void close() {
        DataSource child = active;
        active = null;
        if (child != null) {
            child.close();
        }
    }

    /**
     * Opens the completed cache file for serving; -1 (and a fall-through) on any failure.
     * {@link FileDataSource} opens {@code spec.uri} — the network URL, never the cache —
     * so the serve builds its own spec over the cache file, keeping the caller's position
     * and length (the file's bytes map 1:1 to the response). The §AF walk's miss: without
     * the swap every serve threw and every open re-downloaded.
     */
    private long openCachedFile(DataSpec spec, File cacheFile) {
        try {
            active = file;
            return file.open(new DataSpec(Uri.fromFile(cacheFile), spec.position, spec.length));
        } catch (Throwable t) {
            try {
                file.close();
            } catch (Throwable ignored) {
            }
            active = null;
            return -1L;
        }
    }

    /**
     * The one-shot download: the whole MP4 to the part file, EOF or the expected length
     * finalizes it. Returns false (and discards the part) on any failure or a short read —
     * the playback falls through to the network path, never breaks.
     */
    private boolean downloadAndStore(Uri uri, String url) {
        File part = CanvasVideoCache.partFile(cacheDir, url);
        File finalFile = CanvasVideoCache.finalFile(cacheDir, url);
        FileOutputStream out = null;
        long expected = LENGTH_UNSET;
        long written = 0;
        boolean sawEnd = false;
        try {
            long length = http.open(new DataSpec(uri));
            grabHeaders();
            if (length != LENGTH_UNSET && length > MAX_DOWNLOAD_BYTES) {
                throw new IllegalStateException("response too big to cache: " + length);
            }
            expected = length;
            out = new FileOutputStream(part);
            byte[] buf = new byte[64 * 1024];
            while (true) {
                int r = http.read(buf, 0, buf.length);
                if (r == RESULT_END_OF_INPUT) {
                    sawEnd = true;
                    break;
                }
                if (r <= 0) {
                    throw new IllegalStateException("unexpected read " + r);
                }
                out.write(buf, 0, r);
                written += r;
                if (expected == LENGTH_UNSET && written > MAX_DOWNLOAD_BYTES) {
                    throw new IllegalStateException("lengthless response over the cap");
                }
            }
        } catch (Throwable t) {
            downloadFailed = true;
            LyricsLog.info("canvas", "cache: download failed (" + t.getClass().getSimpleName()
                    + "), streaming instead");
        }
        if (out != null) {
            try {
                out.close();
            } catch (Throwable ignored) {
            }
        }
        try {
            http.close();
        } catch (Throwable ignored) {
        }
        if (!CanvasVideoCache.isComplete(written, expected, sawEnd)) {
            downloadFailed = true;
            CanvasVideoCache.discardPart(part);
            return false;
        }
        CanvasVideoCache.finalizePart(part, finalFile);
        return true;
    }

    private void grabHeaders() {
        try {
            responseHeaders = http.getResponseHeaders();
        } catch (Throwable t) {
            responseHeaders = Collections.emptyMap();
        }
    }

    private void reset() {
        active = null;
        downloadFailed = false;
        responseHeaders = Collections.emptyMap();
    }

    /** The once-per-instance decision line, with the file's tail for the reader. */
    private void logDecision(DataSpec spec, String line) {
        if (loggedDecision) {
            return;
        }
        loggedDecision = true;
        LyricsLog.info("canvas", line + " " + spec.uri.getLastPathSegment());
    }
}
