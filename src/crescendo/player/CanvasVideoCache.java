package crescendo.player;

import java.io.File;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * The canvas MP4 disk cache: completed downloads live under
 * {@code <cacheDir>/canvas_video/<sha256(url)>.mp4}. The reference streams through a 256 MiB
 * {@code SimpleCache}, but {@code SimpleCache}/{@code CacheDataSource} are stripped from both
 * exteraGram jars (the Phase 68 plan's recorded divergence), so the cache is hand-rolled: a
 * download that ran to its end is a {@code .part} file renamed onto the final name
 * ({@link CanvasCacheDataSource} serves that file directly on a later play), a partial one —
 * a skipped song — is discarded at close, and a sweep clears crashed sessions' leftovers and
 * keeps the folder under {@link #CAP_BYTES}.
 *
 * <p>Everything here is plain {@code java.io} — no media3 types — so the completeness and
 * eviction decisions stay harness-verifiable (the Phase 68 pitfall: pure logic goes through a
 * /tmp javac harness before the build). Every method is best-effort: any failure answers "no
 * cache" and playback stays network-only, exactly the degrade guarantee's door.
 */
final class CanvasVideoCache {

    /** The folder under the app's cache dir; beside the canvas memo's {@code canvas/}. */
    static final String DIR_NAME = "canvas_video";
    /**
     * The cache's size cap; a sweep deletes the oldest completions past it. Canvas MP4s are a
     * few MiB, so this holds dozens — the sweep runs once per process, on the first acquire.
     */
    static final long CAP_BYTES = 64L * 1024 * 1024;
    /** Parts older than this are crashed sessions' leftovers and die in the sweep. */
    static final long STALE_PART_MS = 15L * 60 * 1000;

    private CanvasVideoCache() {
    }

    /** The cache dir under {@code cacheDir}, created if missing; null when the disk says no. */
    static File dir(File cacheDir) {
        try {
            File dir = new File(cacheDir, DIR_NAME);
            if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory()) {
                return null;
            }
            return dir;
        } catch (Throwable t) {
            return null;
        }
    }

    /** The cache file for {@code url}: the SHA-256 of the URL, hex, with the .mp4 tail. */
    static File finalFile(File dir, String url) {
        return new File(dir, key(url) + ".mp4");
    }

    /** The in-flight download for {@code url}: renamed onto the final name at completion. */
    static File partFile(File dir, String url) {
        return new File(dir, key(url) + ".mp4.part");
    }

    /** §BH: the Debugging row's MP4 wipe — every completed and partial file. Returns how many
     * went; the dir itself stays (the next download recreates nothing). */
    static int clearAll(File cacheDir) {
        File dir = dir(cacheDir);
        if (dir == null) {
            return 0;
        }
        File[] files = dir.listFiles();
        int n = 0;
        if (files != null) {
            for (File f : files) {
                if (f.isFile() && f.delete()) {
                    n++;
                }
            }
        }
        return n;
    }

    static String key(String url) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(url.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append("0123456789abcdef".charAt((b >> 4) & 0xF));
                sb.append("0123456789abcdef".charAt(b & 0xF));
            }
            return sb.toString();
        } catch (Throwable t) {
            // The digest lives in every JDK; failing that the sanitized URL is the name.
            return url.replaceAll("[^a-zA-Z0-9._-]", "_");
        }
    }

    /** Whether a completed download of {@code url} sits on disk. */
    static boolean hasComplete(File dir, String url) {
        try {
            File f = finalFile(dir, url);
            return f.isFile() && f.length() > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * The completeness decision. A known expected length decides it alone (a response whose
     * bytes all arrived); only a lengthless response falls back to having read the stream's
     * end — a premature close on a lengthful response never caches a truncated file.
     */
    static boolean isComplete(long written, long expected, boolean sawEnd) {
        if (expected > 0) {
            return written >= expected;
        }
        return sawEnd;
    }

    /** Renames a completed part onto the final name; a failed rename deletes the part. */
    static void finalizePart(File part, File finalFile) {
        try {
            if (!part.renameTo(finalFile)) {
                part.delete();
            }
        } catch (Throwable t) {
            try {
                part.delete();
            } catch (Throwable ignored) {
            }
        }
    }

    /** Deletes a partial download — its bytes will never be reused. */
    static void discardPart(File part) {
        try {
            part.delete();
        } catch (Throwable ignored) {
        }
    }

    /**
     * The one-per-process sweep: stale parts go, then the oldest completions until the folder
     * sits inside {@link #CAP_BYTES}. Runs wherever the first acquire lands (main thread);
     * a live download's fresh part is never touched (its clock started seconds ago).
     */
    static void sweep(File dir, long now) {
        try {
            File[] files = dir.listFiles();
            if (files == null) {
                return;
            }
            long total = 0;
            List<File> finals = new ArrayList<>();
            for (File f : files) {
                if (f.getName().endsWith(".part")) {
                    if (now - f.lastModified() > STALE_PART_MS) {
                        f.delete();
                    }
                } else {
                    total += f.length();
                    finals.add(f);
                }
            }
            if (total <= CAP_BYTES) {
                return;
            }
            finals.sort(Comparator.comparingLong(File::lastModified));
            for (File f : finals) {
                if (total <= CAP_BYTES) {
                    break;
                }
                long len = f.length();
                if (f.delete()) {
                    total -= len;
                }
            }
        } catch (Throwable t) {
            // A sweep failure costs nothing but disk; playback never reads this path.
        }
    }
}
