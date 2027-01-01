package crescendo.player;

import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * The disk half of the lyrics cache.
 *
 * <p>A lookup is written as one JSON record beside its friend's key: the documents that answered,
 * what every other source said, and whether every source ranked above the pick really answered.
 * That last flag is what makes a cached pick usable before its answers are complete: it shows at
 * once, and the sources above it are asked again.
 *
 * <p>The record is dropped when the sources, their order or their switches have changed since it
 * was written, because another arrangement would pick differently.
 */
final class LyricsStore {

    /** Bumped when the record's shape changes, so old files are simply not read. */
    static final int CACHE_VERSION = 1;

    private static final long CACHE_DAYS = 3L;
    private static final String INDEX_SUFFIX = ".json";

    /** Records kept when the count cap bites; the sibling translation caches keep 100 each. */
    static final int MAX_FILES = 500;

    /** Set by the first write of a process, so the prune runs once and on the thread that already writes. */
    private static boolean pruned;

    /** One answer that was stored. */
    static final class StoredHit {
        final String sourceId;
        final String displayName;
        final String origin;
        final LyricsDocument document;

        StoredHit(String sourceId, String displayName, String origin, LyricsDocument document) {
            this.sourceId = sourceId;
            this.displayName = displayName;
            this.origin = origin;
            this.document = document;
        }
    }

    /** One lookup's stored result. */
    static final class Entry {
        final List<StoredHit> hits;
        final List<LyricsSource.Attempt> attempts;
        /** True when the answer is "there are no lyrics", which is worth remembering too. */
        final boolean missing;
        /** False when a source ranked above the pick failed, so the pick is not final. */
        final boolean settled;

        Entry(List<StoredHit> hits, List<LyricsSource.Attempt> attempts, boolean missing, boolean settled) {
            this.hits = hits;
            this.attempts = attempts;
            this.missing = missing;
            this.settled = settled;
        }
    }

    private final File dir;
    private final String order;

    LyricsStore(String orderSignature) {
        this.order = orderSignature == null ? "" : orderSignature;
        File cache = null;
        try {
            cache = ApplicationLoader.applicationContext.getCacheDir();
        } catch (Throwable ignored) {
        }
        this.dir = cache == null ? null : new File(cache, "lyrics");
    }

    /** The stored lookup for {@code key}, or null when there is none worth using. */
    Entry read(String key) {
        if (dir == null) {
            return null;
        }
        JSONObject root = null;
        try {
            File file = fileOf(key);
            if (!file.isFile()) {
                return null;
            }
            root = new JSONObject(readText(file));
        } catch (Throwable ignored) {
            return null;
        }
        try {
            if (root.optInt("version", 0) != CACHE_VERSION) {
                return null;
            }
            if (root.optLong("expiresAt", 0L) < System.currentTimeMillis()) {
                return null;
            }
            if (!TextUtils.equals(order, root.optString("order", ""))) {
                return null;
            }
            ArrayList<StoredHit> hits = new ArrayList<>();
            JSONArray array = root.optJSONArray("hits");
            if (array != null) {
                for (int i = 0; i < array.length(); i++) {
                    JSONObject item = array.optJSONObject(i);
                    if (item == null) {
                        continue;
                    }
                    LyricsDocument document = decodeDocument(item.optJSONObject("document"));
                    if (document == null) {
                        continue;
                    }
                    hits.add(new StoredHit(item.optString("sourceId", null),
                            item.optString("displayName", null), item.optString("origin", null), document));
                }
            }
            ArrayList<LyricsSource.Attempt> attempts = new ArrayList<>();
            JSONArray stored = root.optJSONArray("attempts");
            if (stored != null) {
                for (int i = 0; i < stored.length(); i++) {
                    JSONObject item = stored.optJSONObject(i);
                    if (item != null) {
                        attempts.add(decodeAttempt(item));
                    }
                }
            }
            boolean missing = root.optBoolean("missing", false);
            if (hits.isEmpty() && !missing) {
                return null;
            }
            return new Entry(hits, attempts, missing, root.optBoolean("settled", true));
        } catch (Throwable ignored) {
            return null;
        }
    }

    void write(String key, Entry entry) {
        if (dir == null || entry == null) {
            return;
        }
        if (!pruned) {
            // Once per process, on the first write: drop what nothing will ever read again.
            pruned = true;
            prune(dir, System.currentTimeMillis(), CACHE_DAYS * 86_400_000L + 86_400_000L);
        }
        try {
            JSONObject root = new JSONObject();
            root.put("version", CACHE_VERSION);
            root.put("expiresAt", System.currentTimeMillis() + CACHE_DAYS * 86_400_000L);
            root.put("order", order);
            root.put("missing", entry.missing);
            root.put("settled", entry.settled);
            JSONArray hits = new JSONArray();
            for (StoredHit hit : entry.hits) {
                JSONObject item = new JSONObject();
                item.put("sourceId", hit.sourceId);
                item.put("displayName", hit.displayName);
                item.put("origin", hit.origin);
                item.put("document", encodeDocument(hit.document));
                hits.put(item);
            }
            root.put("hits", hits);
            JSONArray attempts = new JSONArray();
            for (LyricsSource.Attempt attempt : entry.attempts) {
                attempts.put(encodeAttempt(attempt));
            }
            root.put("attempts", attempts);

            if (!dir.isDirectory() && !dir.mkdirs()) {
                return;
            }
            File target = fileOf(key);
            File temp = new File(dir, target.getName() + ".tmp");
            writeText(temp, root.toString());
            if (!temp.renameTo(target)) {
                // A rename onto an existing file fails on some filesystems; replace it by hand.
                target.delete();
                temp.renameTo(target);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * The disk half's housekeeping, in {@code CanvasVideoCache.sweep}'s shape: records older
     * than {@code keepMs} go, and past {@link #MAX_FILES} the oldest go until the folder fits.
     * The three-day TTL used to stop reads only - nothing ever deleted, so one file per song
     * stayed for the life of the install. Returns how many files went.
     */
    static int prune(File dir, long nowMs, long keepMs) {
        File[] files = dir == null ? null : dir.listFiles();
        if (files == null) {
            return 0;
        }
        ArrayList<File> records = new ArrayList<>();
        int removed = 0;
        for (File file : files) {
            if (!file.getName().endsWith(INDEX_SUFFIX)) {
                continue;
            }
            if (nowMs - file.lastModified() > keepMs) {
                if (file.delete()) {
                    removed++;
                }
            } else {
                records.add(file);
            }
        }
        if (records.size() > MAX_FILES) {
            records.sort(Comparator.comparingLong(File::lastModified));
            int kept = records.size();
            for (File file : records) {
                if (kept <= MAX_FILES) {
                    break;
                }
                if (file.delete()) {
                    kept--;
                    removed++;
                }
            }
        }
        return removed;
    }

    /**
     * Drops every stored lookup; the next ones ask the sources again. Returns how many entries were
     * removed, which is what the Clear cache row reports back to the reader.
     */
    int clear() {
        if (dir == null) {
            return 0;
        }
        int removed = 0;
        try {
            File[] files = dir.listFiles();
            if (files == null) {
                return 0;
            }
            for (File file : files) {
                if (file.delete()) {
                    removed++;
                }
            }
        } catch (Throwable ignored) {
        }
        return removed;
    }

    private File fileOf(String key) {
        return new File(dir, digest(key) + INDEX_SUFFIX);
    }

    /** Title, artist and length, hashed so the name stays a name. */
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

    // --- Document records ---------------------------------------------------------------------

    private static JSONObject encodeDocument(LyricsDocument document) throws Exception {
        JSONObject out = new JSONObject();
        out.put("sync", document.syncType);
        out.put("source", document.source);
        out.put("origin", document.origin);
        out.put("instrumental", document.instrumental);

        LyricsDocument.Attribution attribution = document.attribution;
        if (attribution != null) {
            JSONObject value = new JSONObject();
            value.put("provider", attribution.provider);
            value.put("origin", attribution.origin);
            value.put("uploader", attribution.uploader);
            value.put("uploaderUrl", attribution.uploaderUrl);
            value.put("uploaderAvatarUrl", attribution.uploaderAvatarUrl);
            value.put("maker", attribution.maker);
            value.put("makerUrl", attribution.makerUrl);
            value.put("makerAvatarUrl", attribution.makerAvatarUrl);
            JSONArray writers = new JSONArray();
            for (String writer : attribution.songwriters) {
                writers.put(writer);
            }
            value.put("songwriters", writers);
            out.put("attribution", value);
        }

        JSONArray lines = new JSONArray();
        for (LyricsDocument.LyricsLine line : document.lines) {
            JSONObject value = new JSONObject();
            value.put("start", line.startMs);
            value.put("end", line.endMs);
            value.put("text", line.text);
            value.put("background", line.isBackground);
            value.put("duet", line.isDuetRight);
            value.put("roman", line.romanization);
            value.put("translation", line.translation);
            value.put("group", line.groupId);
            if (!line.words.isEmpty()) {
                JSONArray words = new JSONArray();
                for (LyricsDocument.LyricsWord word : line.words) {
                    JSONObject entry = new JSONObject();
                    entry.put("text", word.text);
                    entry.put("start", word.startMs);
                    entry.put("end", word.endMs);
                    entry.put("glue", word.glueToPrevious);
                    entry.put("roman", word.romanization);
                    words.put(entry);
                }
                value.put("words", words);
            }
            lines.put(value);
        }
        out.put("lines", lines);
        return out;
    }

    private static LyricsDocument decodeDocument(JSONObject value) {
        if (value == null) {
            return null;
        }
        String sync = value.optString("sync", null);
        if (TextUtils.isEmpty(sync)) {
            return null;
        }
        LyricsDocument.Attribution attribution = null;
        JSONObject meta = value.optJSONObject("attribution");
        if (meta != null) {
            ArrayList<String> writers = new ArrayList<>();
            JSONArray array = meta.optJSONArray("songwriters");
            if (array != null) {
                for (int i = 0; i < array.length(); i++) {
                    String writer = array.optString(i, null);
                    if (!TextUtils.isEmpty(writer)) {
                        writers.add(writer);
                    }
                }
            }
            attribution = new LyricsDocument.Attribution(
                    meta.optString("provider", null), meta.optString("origin", null),
                    meta.optString("uploader", null), meta.optString("uploaderUrl", null),
                    // optString answers null on a missing key, so cache entries written before the
                    // avatar fields existed read back without them and draw their rows bare.
                    meta.optString("uploaderAvatarUrl", null),
                    meta.optString("maker", null), meta.optString("makerUrl", null),
                    meta.optString("makerAvatarUrl", null), writers);
        }

        LyricsDocument.Builder builder = new LyricsDocument.Builder();
        JSONArray lines = value.optJSONArray("lines");
        if (lines != null) {
            for (int i = 0; i < lines.length(); i++) {
                JSONObject item = lines.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                List<LyricsDocument.LyricsWord> words = new ArrayList<>();
                JSONArray array = item.optJSONArray("words");
                if (array != null) {
                    for (int j = 0; j < array.length(); j++) {
                        JSONObject entry = array.optJSONObject(j);
                        if (entry == null) {
                            continue;
                        }
                        words.add(new LyricsDocument.LyricsWord(
                                entry.optString("text", ""),
                                entry.optLong("start", 0L),
                                entry.optLong("end", 0L),
                                entry.optBoolean("glue", false),
                                entry.optString("roman", null)));
                    }
                }
                builder.add(new LyricsDocument.LyricsLine(
                        item.optLong("start", 0L), item.optLong("end", 0L),
                        item.optString("text", ""), words,
                        item.optBoolean("background", false), item.optBoolean("duet", false),
                        item.optString("roman", null), item.optString("translation", null),
                        item.optInt("group", 0)));
            }
        }
        if (builder.isEmpty() && !value.optBoolean("instrumental", false)) {
            return null;
        }
        LyricsDocument document = builder.build(sync, value.optString("source", null),
                value.optInt("origin", LyricsDocument.SOURCE_ONLINE), attribution,
                value.optBoolean("instrumental", false));
        return document;
    }

    // --- Attempt records ----------------------------------------------------------------------

    private static JSONObject encodeAttempt(LyricsSource.Attempt attempt) throws Exception {
        JSONObject out = new JSONObject();
        out.put("sourceId", attempt.sourceId);
        out.put("displayName", attempt.displayName);
        out.put("outcome", attempt.outcome);
        out.put("detail", attempt.detail);
        out.put("elapsed", attempt.elapsedMs);
        out.put("sync", attempt.syncType);
        return out;
    }

    private static LyricsSource.Attempt decodeAttempt(JSONObject item) {
        return new LyricsSource.Attempt(
                item.optString("sourceId", null), item.optString("displayName", null),
                item.optInt("outcome", LyricsSource.Attempt.OUTCOME_SKIPPED),
                item.optString("detail", null), item.optLong("elapsed", 0L),
                item.optString("sync", null));
    }
}
