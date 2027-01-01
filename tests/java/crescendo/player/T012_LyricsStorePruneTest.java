package crescendo.player;

import crescendo.test.T;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;

/** LyricsStore.prune: expired records go, and past the cap the oldest go. */
public final class T012_LyricsStorePruneTest {

    private T012_LyricsStorePruneTest() {
    }

    public static void main(String[] args) throws Exception {
        long day = 86_400_000L;
        long now = 1_700_000_000_000L;

        File dir = tempDir();
        try {
            File fresh = file(dir, "fresh.json", now - day);
            File old = file(dir, "old.json", now - 5 * day);
            File stranger = file(dir, "half.tmp", now - 5 * day);
            int removed = LyricsStore.prune(dir, now, 4 * day);
            T.eq(1, removed, "one record is past its keep window");
            T.isFalse(old.exists(), "the expired record goes");
            T.isTrue(fresh.exists(), "the fresh record stays");
            T.isTrue(stranger.exists(), "a file that is not a record is none of prune's business");
        } finally {
            delete(dir);
        }

        File capped = tempDir();
        try {
            int total = LyricsStore.MAX_FILES + 20;
            for (int i = 0; i < total; i++) {
                // Older as i grows, so the last twenty files are the oldest.
                file(capped, "r" + i + ".json", now - 1_000L * (i + 1));
            }
            int removed = LyricsStore.prune(capped, now, 4 * day);
            T.eq(20, removed, "past the file cap the oldest records go");
            T.eq(LyricsStore.MAX_FILES, capped.listFiles().length, "and exactly the cap remains");
        } finally {
            delete(capped);
        }
    }

    private static File tempDir() throws Exception {
        return Files.createTempDirectory("crescendo-lyrics-store-test").toFile();
    }

    private static File file(File dir, String name, long modified) throws Exception {
        File file = new File(dir, name);
        FileOutputStream out = new FileOutputStream(file);
        try {
            out.write(new byte[16]);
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
