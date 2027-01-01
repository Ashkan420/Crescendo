package crescendo.player.translation;

import crescendo.player.LyricsLog;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;

import org.telegram.messenger.ApplicationLoader;

/**
 * The translation side-cache, beside the lyrics store but separate from it (DiskTranslationCache
 * in the reference): one JSON file per song+target+provider, so a re-loaded song answers with no
 * network. Modest and disposable — never a second permanent lyrics library — so it is capped at
 * the newest hundred files and wiped by the same Clear-lyrics-cache row that empties the store.
 *
 * <p>The file shape is deliberately smaller than the reference's full result: the plugin keeps
 * only the per-line texts it fills {@code line.translation} with.
 *
 * <p>Public so PlayerHook's Clear-lyrics-cache entry can wipe it alongside the lyrics store.
 */
public final class TranslationCache {

    /** The engine's own log tag — a write failure is a translate-flow event, not a store one. */
    private static final String TAG = "translate";
    private static final String DIR_NAME = "lyrics_trans";
    /** Bumped whenever the fill rules change meaningfully, so old files are re-read as absent. */
    private static final int VERSION = 1;
    /** A translation file past this is corrupt or oversized; it reads as absent. */
    private static final long MAX_FILE_BYTES = 2 * 1024 * 1024;
    private static final int KEEP_NEWEST = 100;

    private TranslationCache() {
    }

    private static File dir() {
        return new File(ApplicationLoader.applicationContext.getCacheDir(), DIR_NAME);
    }

    /** The lines the key's song was answered with, or null when nothing usable is stored. */
    static String[] read(String key, int lineCount) {
        File file = fileOf(key);
        try {
            if (!file.isFile() || file.length() > MAX_FILE_BYTES) {
                return null;
            }
            JSONObject root = new JSONObject(readText(file));
            if (root.optInt("version", -1) != VERSION) {
                return null;
            }
            if (lineCount >= 0 && root.optInt("count", -1) != lineCount) {
                return null;
            }
            JSONArray lines = root.optJSONArray("lines");
            if (lines == null) {
                return null;
            }
            String[] out = new String[lines.length()];
            for (int i = 0; i < out.length; i++) {
                out[i] = lines.isNull(i) ? null : lines.optString(i, null);
            }
            return lineCount >= 0 && out.length != lineCount ? null : out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Stores the lines for the key's song; failures are swallowed, a cache never breaks a song. */
    static void write(String key, String[] lines) {
        try {
            File directory = dir();
            if (!directory.exists() && !directory.mkdirs()) {
                return;
            }
            JSONObject root = new JSONObject();
            root.put("version", VERSION);
            root.put("count", lines.length);
            JSONArray array = new JSONArray();
            for (String line : lines) {
                array.put(line == null ? JSONObject.NULL : line);
            }
            root.put("lines", array);
            File destination = fileOf(key);
            File temporary = new File(directory, destination.getName() + ".tmp");
            writeText(temporary, root.toString());
            if (!temporary.renameTo(destination) && destination.exists()) {
                destination.delete();
                temporary.renameTo(destination);
            }
            prune(directory);
        } catch (Throwable e) {
            // Silent since Phase 51; a persistently failing write (the phone has sat at 100%
            // disk) made every arrival re-ask with no sign of why — one warn line each.
            LyricsLog.warn(TAG, "the translation cache write failed: " + e);
        }
    }

    /** Empties the folder; the Clear-lyrics-cache row calls it with the store's own wipe. */
    public static int clear() {
        File directory = dir();
        File[] files = directory.listFiles();
        int removed = 0;
        if (files != null) {
            for (File file : files) {
                if (file.delete()) {
                    removed++;
                }
            }
        }
        directory.delete();
        return removed;
    }

    private static void prune(File directory) {
        File[] files = directory.listFiles();
        if (files == null || files.length <= KEEP_NEWEST) {
            return;
        }
        ArrayList<File> sorted = new ArrayList<>(Arrays.asList(files));
        sorted.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (int i = KEEP_NEWEST; i < sorted.size(); i++) {
            sorted.get(i).delete();
        }
    }

    private static File fileOf(String key) {
        return new File(dir(), digest(key) + ".json");
    }

    /** The same shape LyricsStore.digest uses: content-addressed names, no readable keys on disk. */
    private static String digest(String key) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] bytes = sha.digest((key == null ? "" : key).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                sb.append(String.format(Locale.ROOT, "%02x", b));
            }
            return sb.toString();
        } catch (Throwable e) {
            return Integer.toHexString(key == null ? 0 : key.hashCode());
        }
    }

    private static String readText(File file) throws Exception {
        InputStream in = new FileInputStream(file);
        try {
            byte[] buffer = new byte[(int) Math.min(Integer.MAX_VALUE, file.length())];
            int read = 0;
            while (read < buffer.length) {
                int count = in.read(buffer, read, buffer.length - read);
                if (count <= 0) {
                    break;
                }
                read += count;
            }
            return new String(buffer, 0, read, StandardCharsets.UTF_8);
        } finally {
            try {
                in.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static void writeText(File file, String text) throws Exception {
        FileOutputStream out = new FileOutputStream(file);
        try {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } finally {
            try {
                out.close();
            } catch (Exception ignored) {
            }
        }
    }
}
