package crescendo.player.translation;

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
import java.util.List;
import java.util.Locale;

import org.telegram.messenger.ApplicationLoader;

/**
 * The Genius translation side-cache (DiskGeniusTranslationCache in the reference), beside the
 * machine translation cache but separate from it: one JSON file per song+target, so a replayed
 * song asks Genius once. A found page pair lasts a week and a missing one a day — Genius is slow
 * and its pages are human work, while a miss today may be a page tomorrow. A lookup that failed
 * throws and is not stored, so the next play asks again. Capped at the newest hundred files,
 * wiped by the same Clear-lyrics-cache row that empties the other caches.
 */
public final class GeniusTranslationCache {

    private static final String DIR_NAME = "lyrics_genius";
    /** Bumped whenever the pairing rules change meaningfully, so old files are re-read as absent. */
    private static final int VERSION = 1;
    /** A cache file past this is corrupt or oversized; it reads as absent. */
    private static final long MAX_FILE_BYTES = 2 * 1024 * 1024;
    private static final int KEEP_NEWEST = 100;
    private static final long DAY_MS = 24 * 60 * 60 * 1000L;
    private static final long WEEK_MS = 7 * DAY_MS;

    private GeniusTranslationCache() {
    }

    /** The callback that asks Genius, so the cache owns the storing and the caller the asking. */
    public interface Lookup {
        GeniusTranslationPair find() throws Exception;
    }

    /**
     * The song's pair, from the cache when it has one, from Genius otherwise — the answer stored
     * either way. A throwing lookup is passed straight through and stores nothing.
     */
    public static GeniusTranslationPair find(String title, String artist, String target, Lookup lookup) throws Exception {
        File file = fileOf(title, artist, target);
        Entry entry = readEntry(file);
        if (entry != null && entry.expiresAt > System.currentTimeMillis()) {
            return entry.pair;
        }
        GeniusTranslationPair pair = lookup.find();
        try {
            File directory = dir();
            if (!directory.exists() && !directory.mkdirs()) {
                return pair;
            }
            JSONObject root = new JSONObject();
            root.put("version", VERSION);
            root.put("expiresAt", System.currentTimeMillis() + (pair == null ? DAY_MS : WEEK_MS));
            if (pair == null) {
                root.put("pair", JSONObject.NULL);
            } else {
                JSONObject stored = new JSONObject();
                JSONArray originals = new JSONArray();
                for (String line : pair.originals) {
                    originals.put(line);
                }
                JSONArray translations = new JSONArray();
                for (String line : pair.translations) {
                    translations.put(line);
                }
                stored.put("originals", originals);
                stored.put("translations", translations);
                stored.put("sourceLanguage",
                        pair.sourceLanguage == null ? JSONObject.NULL : pair.sourceLanguage);
                root.put("pair", stored);
            }
            File temporary = new File(directory, file.getName() + ".tmp");
            writeText(temporary, root.toString());
            if (!temporary.renameTo(file) && file.exists()) {
                file.delete();
                temporary.renameTo(file);
            }
            temporary.delete();
            prune(directory);
        } catch (Throwable ignored) {
        }
        return pair;
    }

    /** Empties the folder; the Clear-lyrics-cache row calls it with the other caches' wipes. */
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

    private static File dir() {
        return new File(ApplicationLoader.applicationContext.getCacheDir(), DIR_NAME);
    }

    private static Entry readEntry(File file) {
        try {
            if (!file.isFile() || file.length() > MAX_FILE_BYTES) {
                return null;
            }
            JSONObject root = new JSONObject(readText(file));
            if (root.optInt("version", -1) != VERSION) {
                return null;
            }
            if (root.isNull("pair") || !root.has("pair")) {
                return new Entry(root.optLong("expiresAt", 0), null);
            }
            JSONObject stored = root.optJSONObject("pair");
            if (stored == null) {
                return null;
            }
            JSONArray originals = stored.optJSONArray("originals");
            JSONArray translations = stored.optJSONArray("translations");
            if (originals == null || translations == null
                    || originals.length() != translations.length() || originals.length() == 0) {
                return null;
            }
            List<String> ours = new ArrayList<>();
            for (int i = 0; i < originals.length(); i++) {
                ours.add(originals.isNull(i) ? null : originals.optString(i));
            }
            List<String> theirs = new ArrayList<>();
            for (int i = 0; i < translations.length(); i++) {
                theirs.add(translations.isNull(i) ? null : translations.optString(i));
            }
            String language = stored.isNull("sourceLanguage") ? null : stored.optString("sourceLanguage");
            return new Entry(root.optLong("expiresAt", 0),
                    new GeniusTranslationPair(ours, theirs, language));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final class Entry {
        final long expiresAt;
        final GeniusTranslationPair pair;

        Entry(long expiresAt, GeniusTranslationPair pair) {
            this.expiresAt = expiresAt;
            this.pair = pair;
        }
    }

    private static File fileOf(String title, String artist, String target) {
        String songKey = digest((title == null ? "" : title.trim()) + "|"
                + (artist == null ? "" : artist.trim()), true);
        String targetKey = digest(TranslationLanguages.code(target) == null
                ? "" : TranslationLanguages.code(target), false);
        return new File(dir(), songKey + "-" + targetKey + ".json");
    }

    /** Content-addressed names, no readable keys on disk; the song key lowercases first. */
    private static String digest(String key, boolean lowercase) {
        String value = lowercase ? key.toLowerCase(Locale.ROOT) : key;
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] bytes = sha.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                hex.append(String.format(Locale.ROOT, "%02x", b));
            }
            return hex.toString();
        } catch (Throwable e) {
            return Integer.toHexString(value.hashCode());
        }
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
