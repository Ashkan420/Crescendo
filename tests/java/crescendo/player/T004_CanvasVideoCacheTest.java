package crescendo.player;

import crescendo.test.T;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;

/** CanvasVideoCache.java as it stands: hashed names, the completeness rule, and the sweep. */
public final class T004_CanvasVideoCacheTest {

    private T004_CanvasVideoCacheTest() {
    }

    public static void main(String[] args) throws Exception {
        String url = "https://example.invalid/canvas/a.mp4?x=1";
        String key = CanvasVideoCache.key(url);
        T.eq(64, key.length(), "the cache key is the SHA-256 of the URL, in hex");
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            T.isTrue((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'), "a hex digit at " + i);
        }
        T.eq(key, CanvasVideoCache.key(url), "the same URL is the same key");
        T.isFalse(key.equals(CanvasVideoCache.key(url + "2")), "another URL is another key");

        T.isTrue(CanvasVideoCache.isComplete(100L, 100L, false), "every expected byte arrived");
        T.isTrue(CanvasVideoCache.isComplete(120L, 100L, false), "more than expected still counts");
        T.isFalse(CanvasVideoCache.isComplete(99L, 100L, true),
                "a short lengthful response is never complete, even at the stream's end");
        T.isTrue(CanvasVideoCache.isComplete(50L, -1L, true), "a lengthless response counts on its end");
        T.isFalse(CanvasVideoCache.isComplete(50L, -1L, false), "a lengthless response cut short is incomplete");

        stalePartsOnly();
        oldestPastTheCap();
    }

    private static void stalePartsOnly() throws Exception {
        File dir = tempDir();
        try {
            long now = System.currentTimeMillis();
            File done = file(dir, "done.mp4", 40, now - 300_000L);
            File stale = file(dir, "stale.mp4.part", 40,
                    now - CanvasVideoCache.STALE_PART_MS - 60_000L);
            File live = file(dir, "live.mp4.part", 40, now - 1_000L);
            CanvasVideoCache.sweep(dir, now);
            T.isFalse(stale.exists(), "a crashed session's part is swept");
            T.isTrue(live.exists(), "a fresh part belongs to a live download and stays");
            T.isTrue(done.exists(), "a folder under the cap keeps every completion");
        } finally {
            delete(dir);
        }
    }

    private static void oldestPastTheCap() throws Exception {
        File dir = tempDir();
        try {
            long now = System.currentTimeMillis();
            long thirtyMiB = 30L * 1024 * 1024;
            File oldest = sparse(dir, "oldest.mp4", thirtyMiB, now - 300_000L);
            File middle = sparse(dir, "middle.mp4", thirtyMiB, now - 200_000L);
            File newest = sparse(dir, "newest.mp4", thirtyMiB, now - 100_000L);
            CanvasVideoCache.sweep(dir, now);
            T.isFalse(oldest.exists(), "90 MiB against the 64 MiB cap: the oldest completion goes");
            T.isTrue(middle.exists() && newest.exists(), "the two newest stay, 60 MiB, under the cap");
        } finally {
            delete(dir);
        }
    }

    private static File tempDir() throws Exception {
        return Files.createTempDirectory("crescendo-canvas-test").toFile();
    }

    private static File file(File dir, String name, int bytes, long modified) throws Exception {
        File file = new File(dir, name);
        FileOutputStream out = new FileOutputStream(file);
        try {
            out.write(new byte[bytes]);
        } finally {
            out.close();
        }
        file.setLastModified(modified);
        return file;
    }

    /** A file of {@code bytes} with nothing written to it (setLength only). */
    private static File sparse(File dir, String name, long bytes, long modified) throws Exception {
        File file = new File(dir, name);
        RandomAccessFile out = new RandomAccessFile(file, "rw");
        try {
            out.setLength(bytes);
        } finally {
            out.close();
        }
        file.setLastModified(modified);
        return file;
    }

    private static void delete(File dir) {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                file.delete();
            }
        }
        dir.delete();
    }
}
