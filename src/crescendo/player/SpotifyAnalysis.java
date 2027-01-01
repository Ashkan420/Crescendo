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

/**
 * Spotify's AudioAnalysis (Phase 86) — the parts the background reads: the track's tempo and
 * loudness, its sections, and the loudness envelope of its segments (Spotify's short sound
 * events, a note or a hit each). Times are seconds, loudness in dB.
 *
 * <p>This is the document upstream's energy mode is actually built on (BackgroundMotion.kt's
 * TrackMotion): the segment envelope is exact and pre-smoothed at segment scale, the tempo is
 * Spotify's own, and the whole document is known in advance — the three things the live
 * analyzer chain (Phase 105/141) cannot be. The beats, bars, tatums, pitches, timbre and
 * rhythmstring on the wire have no plugin consumer and are not parsed (the Phase 86 record's
 * inventory); sections' own tempo is deliberately dead too (upstream v0.20 folded it out).
 *
 * <p>Pure arithmetic: no Android on the hot path, nothing allocated per frame — the envelope
 * arrays and the two cursors build once at construction, and {@link #energyAt} walks them.
 * The envelope math is the /tmp p86 harness's slice verbatim (34 asserts, the Creep probe's
 * own numbers).
 */
public final class SpotifyAnalysis {

    /** The track's tempo in BPM — Spotify's own, no octave hunt (Part E's consumer feed). */
    public final float tempo;
    /** The track's overall loudness in dB. The envelope is what gets mapped, not this. */
    public final float loudness;

    private final Section[] sections;
    private final Segment[] segments;

    /** Spotify's largest blocks, with their own tempo — carried, deliberately unconsumed. */
    public static final class Section {
        public final float start;
        public final float duration;
        public final float loudness;
        public final float tempo;

        Section(float start, float duration, float loudness, float tempo) {
            this.start = start;
            this.duration = duration;
            this.loudness = loudness;
            this.tempo = tempo;
        }
    }

    /** A short sound event: its loudness as it starts, at its peak, and when the peak comes. */
    public static final class Segment {
        public final float start;
        public final float loudnessStart;
        public final float loudnessMax;
        /** start + loudness_max_time, the upstream derivation (AudioAnalysis.kt:89). */
        public final float peakAt;

        Segment(float start, float loudnessStart, float loudnessMax, float peakAt) {
            this.start = start;
            this.loudnessStart = loudnessStart;
            this.loudnessMax = loudnessMax;
            this.peakAt = peakAt;
        }
    }

    // --- The envelope: the TrackMotion port (BackgroundMotion.kt:63-160), verbatim ----------------

    /** Segment loudness envelope: three points per segment (start, peak, end). */
    private final double[] envTime;
    private final float[] envLoudness;
    private final double[] sectionStart;
    private final float[] sectionLoudness;
    /** The track's own quiet and loud, the duration-weighted percentile window. */
    private final float quietDb;
    private final float loudDb;

    /** Forward playback walks the cursor; anything else (a seek, a restart) searches. */
    private int envCursor;
    private int sectionCursor;

    /** Percentiles of segment loudness that map to energy 0 and 1 (BackgroundMotion.kt:43-44). */
    static final float ENERGY_LOW_PERCENTILE = 0.1f;
    static final float ENERGY_HIGH_PERCENTILE = 0.95f;
    /** Narrowest loudness window, so a flat track doesn't turn noise into motion (:47). */
    static final float MIN_ENERGY_RANGE_DB = 6f;

    /** Package-visible: fromSpotify and fromJson build documents; nothing else may. */
    SpotifyAnalysis(float tempo, float loudness, Section[] sections, Segment[] segments) {
        this.tempo = tempo;
        this.loudness = loudness;
        this.sections = sections == null ? new Section[0] : sections;
        this.segments = segments == null ? new Segment[0] : segments;

        // A segment has no duration here: it runs to the next one, and the last to the
        // analysis' end (the last section's start + duration, or its own start when sections
        // are gone — BackgroundMotion.kt:77-78).
        int count = this.segments.length;
        envTime = new double[count * 3];
        envLoudness = new float[count * 3];
        boolean hasTrackEnd = this.sections.length > 0;
        float trackEnd = hasTrackEnd
                ? this.sections[this.sections.length - 1].start
                        + this.sections[this.sections.length - 1].duration
                : 0f;
        // The levels the percentiles weigh: one (loudnessMax, seconds) pair per segment, or
        // the sections' own loudness when there are no segments (:93-95).
        float[] levelValue = new float[count > 0 ? count : this.sections.length];
        float[] levelWeight = new float[levelValue.length];
        int levels = 0;
        for (int i = 0; i < count; i++) {
            Segment s = this.segments[i];
            Segment next = i + 1 < count ? this.segments[i + 1] : null;
            float end = next != null ? next.start
                    : Math.max(hasTrackEnd ? trackEnd : s.start, s.start);
            // The peak is coerced into the segment's span (:86), so the three points stay
            // ordered whatever the document's loudness_max_time said.
            float peakAt = Math.max(s.start, Math.min(s.peakAt, Math.max(end, s.start)));
            envTime[i * 3] = s.start;
            envLoudness[i * 3] = s.loudnessStart;
            envTime[i * 3 + 1] = peakAt;
            envLoudness[i * 3 + 1] = s.loudnessMax;
            envTime[i * 3 + 2] = end;
            envLoudness[i * 3 + 2] = next != null ? next.loudnessStart : s.loudnessStart;
            levelValue[levels] = s.loudnessMax;
            levelWeight[levels] = end - s.start;
            levels++;
        }
        if (levels == 0) {
            for (Section section : this.sections) {
                levelValue[levels] = section.loudness;
                levelWeight[levels] = section.duration;
                levels++;
            }
        }

        // The track's own quiet and loud, weighted by how long each level lasts (:97-103).
        float quiet = weightedPercentile(levelValue, levelWeight, levels, ENERGY_LOW_PERCENTILE);
        float loud = weightedPercentile(levelValue, levelWeight, levels, ENERGY_HIGH_PERCENTILE);
        float mid = (quiet + loud) / 2f;
        float half = Math.max(loud - quiet, MIN_ENERGY_RANGE_DB) / 2f;
        quietDb = mid - half;
        loudDb = mid + half;

        sectionStart = new double[this.sections.length];
        sectionLoudness = new float[this.sections.length];
        for (int i = 0; i < this.sections.length; i++) {
            sectionStart[i] = this.sections[i].start;
            sectionLoudness[i] = this.sections[i].loudness;
        }
    }

    /** Energy 0..1 at {@code t} seconds, unsmoothed; 0 outside the analysed span (:107-110). */
    public float energyAt(float t) {
        float db = envTime.length > 0 ? envelopeAt(t) : sectionLoudnessAt(t);
        if (Float.isNaN(db)) {
            return 0f;
        }
        return Math.max(0f, Math.min(1f, (db - quietDb) / (loudDb - quietDb)));
    }

    /** The stored segment count, for the fetch line's Logs shape. */
    int segmentCount() {
        return segments.length;
    }

    /** NaN is the port's "outside the span" (the Kotlin null). */
    private float envelopeAt(float t) {
        double[] times = envTime;
        double tt = t;
        if (tt < times[0] || tt >= times[times.length - 1]) {
            return Float.NaN;
        }
        int i = envCursor;
        // Forward playback walks the cursor; anything else (a seek, a restart) searches
        // (:112-126) — and a gap past two seconds searches too, so a stall cannot drift.
        if (i >= times.length - 1 || times[i] > tt || tt - times[i] > 2) {
            i = Math.max(0, upperBound(times, tt) - 1);
        } else {
            while (i < times.length - 2 && times[i + 1] <= tt) {
                i++;
            }
        }
        envCursor = i;
        double span = times[i + 1] - times[i];
        float f = span > 0 ? (float) ((tt - times[i]) / span) : 0f;
        return envLoudness[i] + (envLoudness[i + 1] - envLoudness[i]) * f;
    }

    /** The segment-less documents' fallback (:128-136); no upper bound — upstream's own shape. */
    private float sectionLoudnessAt(float t) {
        double[] starts = sectionStart;
        if (starts.length == 0 || t < starts[0]) {
            return Float.NaN;
        }
        int i = sectionCursor;
        if (i >= starts.length || starts[i] > t) {
            i = 0;
        }
        while (i < starts.length - 1 && starts[i + 1] <= t) {
            i++;
        }
        sectionCursor = i;
        return sectionLoudness[i];
    }

    /**
     * The duration-weighted percentile (:138-148): the filtered pairs sorted by value, the
     * weights accumulated, and the first value at or past the share returned. Empty after the
     * filter answers −20 dB (the window then straddles it with the 6 dB floor).
     */
    private static float weightedPercentile(float[] values, float[] weights, int count, float p) {
        int kept = 0;
        float[] keptValue = new float[count];
        float[] keptWeight = new float[count];
        for (int i = 0; i < count; i++) {
            if (Float.isFinite(values[i]) && weights[i] > 0f) {
                keptValue[kept] = values[i];
                keptWeight[kept] = weights[i];
                kept++;
            }
        }
        if (kept == 0) {
            return -20f;
        }
        sortPairs(keptValue, keptWeight, kept);
        double total = 0;
        for (int i = 0; i < kept; i++) {
            total += keptWeight[i];
        }
        double acc = 0;
        for (int i = 0; i < kept; i++) {
            acc += keptWeight[i];
            if (acc >= total * p) {
                return keptValue[i];
            }
        }
        return keptValue[kept - 1];
    }

    /** Index of the first element greater than {@code t} (:151-159). */
    private static int upperBound(double[] arr, double t) {
        int lo = 0;
        int hi = arr.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (arr[mid] <= t) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    /** One-time construction sort of the (value, weight) pairs by value, ascending, stable. */
    private static void sortPairs(float[] values, float[] weights, int count) {
        for (int i = 1; i < count; i++) {
            float v = values[i];
            float w = weights[i];
            int j = i - 1;
            while (j >= 0 && values[j] > v) {
                values[j + 1] = values[j];
                weights[j + 1] = weights[j];
                j--;
            }
            values[j + 1] = v;
            weights[j + 1] = w;
        }
    }

    // --- The wire parse (Part A) ------------------------------------------------------------------

    /**
     * Spotify's audio-analysis document, or null when it lacks the track or the sections. The
     * field contract is upstream's fromSpotify (AudioAnalysis.kt:66-96) narrowed to what we
     * read: no beats, bars, tatums, pitches, timbre or rhythm — nothing parses them. A
     * section-less document is refused (upstream's own rule, :69): the envelope fallback and
     * the track-end bound both hang off sections. Segments empty is legal — the
     * section-loudness fallback covers it. Malformed anywhere → null, nothing cached.
     */
    public static SpotifyAnalysis fromSpotify(String body) {
        if (TextUtils.isEmpty(body)) {
            return null;
        }
        try {
            JSONObject root = new JSONObject(body);
            JSONObject track = root.optJSONObject("track");
            JSONArray sections = root.optJSONArray("sections");
            if (track == null || sections == null || sections.length() == 0) {
                return null;
            }
            Section[] secs = new Section[sections.length()];
            for (int i = 0; i < sections.length(); i++) {
                JSONObject o = sections.optJSONObject(i);
                if (o == null) {
                    return null;
                }
                secs[i] = new Section((float) o.optDouble("start", 0),
                        (float) o.optDouble("duration", 0),
                        (float) o.optDouble("loudness", 0),
                        (float) o.optDouble("tempo", 0));
            }
            JSONArray wire = root.optJSONArray("segments");
            int count = wire == null ? 0 : wire.length();
            Segment[] segs = new Segment[count];
            for (int i = 0; i < count; i++) {
                JSONObject o = wire.optJSONObject(i);
                if (o == null) {
                    return null;
                }
                float start = (float) o.optDouble("start", 0);
                // The peak's position is the wire's loudness_max_time from the segment's start
                // (AudioAnalysis.kt:89); the envelope build coerces it into the segment's span.
                float peakAt = start + (float) o.optDouble("loudness_max_time", 0);
                segs[i] = new Segment(start,
                        (float) o.optDouble("loudness_start", 0),
                        (float) o.optDouble("loudness_max", 0),
                        peakAt);
            }
            return new SpotifyAnalysis((float) track.optDouble("tempo", 0),
                    (float) track.optDouble("loudness", 0), secs, segs);
        } catch (Throwable ignored) {
            return null;
        }
    }

    // --- The compact disk-cache copy (Part A) ------------------------------------------------------

    /**
     * The compact copy for the disk cache (the reference's own contract, AudioAnalysis.kt:47-63
     * — built by hand so nothing reflective can break it): only what we read, rounded to the
     * millisecond (or thousandth of a dB), which is all anything here needs. ~22 KB per track
     * measured on the probe against the ~344 KB wire body, which is parsed and discarded.
     * Null on an internal failure — the caller treats it as a miss and the next appearance
     * refetches.
     */
    public String toJson() {
        try {
            JSONObject root = new JSONObject();
            root.put("tempo", round3(tempo));
            root.put("loudness", round3(loudness));
            JSONArray sections = new JSONArray();
            for (Section section : this.sections) {
                JSONArray a = new JSONArray();
                a.put(round3(section.start));
                a.put(round3(section.duration));
                a.put(round3(section.loudness));
                a.put(round3(section.tempo));
                sections.put(a);
            }
            root.put("sections", sections);
            JSONArray segments = new JSONArray();
            for (Segment segment : this.segments) {
                JSONArray a = new JSONArray();
                a.put(round3(segment.start));
                a.put(round3(segment.loudnessStart));
                a.put(round3(segment.loudnessMax));
                a.put(round3(segment.peakAt));
                segments.put(a);
            }
            root.put("segments", segments);
            return root.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Reads what {@link #toJson} wrote; null when the copy is malformed — it is refetched. */
    static SpotifyAnalysis fromJson(String json) {
        if (TextUtils.isEmpty(json)) {
            return null;
        }
        try {
            JSONObject root = new JSONObject(json);
            JSONArray sections = root.optJSONArray("sections");
            if (sections == null) {
                return null;
            }
            Section[] secs = new Section[sections.length()];
            for (int i = 0; i < sections.length(); i++) {
                JSONArray a = sections.optJSONArray(i);
                if (a == null || a.length() < 4) {
                    return null;
                }
                secs[i] = new Section((float) a.optDouble(0, 0), (float) a.optDouble(1, 0),
                        (float) a.optDouble(2, 0), (float) a.optDouble(3, 0));
            }
            JSONArray segments = root.optJSONArray("segments");
            int count = segments == null ? 0 : segments.length();
            Segment[] segs = new Segment[count];
            for (int i = 0; i < count; i++) {
                JSONArray a = segments.optJSONArray(i);
                if (a == null || a.length() < 4) {
                    return null;
                }
                segs[i] = new Segment((float) a.optDouble(0, 0), (float) a.optDouble(1, 0),
                        (float) a.optDouble(2, 0), (float) a.optDouble(3, 0));
            }
            return new SpotifyAnalysis((float) root.optDouble("tempo", 0),
                    (float) root.optDouble("loudness", 0), secs, segs);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Rounded to the millisecond (or thousandth of a dB) — upstream's numbers() shape. */
    private static double round3(float value) {
        return Math.round(value * 1000.0) / 1000.0;
    }

    // --- The disk cache (Part A) --------------------------------------------------------------------

    /** A month on disk, the reference's own TTL (SpotifyTrackExtras.kt:217). */
    private static final long ANALYSIS_TTL_MS = 30L * 24L * 60L * 60L * 1000L;
    /** The cached no-analysis answer (SpotifyTrackExtras.kt:214) — the file's whole text. */
    private static final String NONE_MARKER = "none";

    /**
     * The cached no-analysis answer, as a marker object: a track Spotify has none for never
     * re-asks per track change (Part A). {@link #cached} returns this, a document, or null.
     */
    public static final Object NONE = new Object();

    /**
     * The cached answer for {@code id}: a {@code SpotifyAnalysis}, {@link #NONE} when Spotify
     * is known to have none, or null when there is nothing worth using (missing, stale,
     * unreadable — the caller fetches). File shape follows the LyricsStore pattern; the
     * reference's own folder name (<code>spotify/analysis/&lt;id&gt;.json</code>,
     * SpotifyTrackExtras.kt:117).
     */
    public static Object cached(String id) {
        if (TextUtils.isEmpty(id)) {
            return null;
        }
        File file = fileOf(id);
        if (file == null || !file.isFile()) {
            return null;
        }
        long age = System.currentTimeMillis() - file.lastModified();
        if (age < 0 || age >= ANALYSIS_TTL_MS) {
            return null;
        }
        try {
            String text = readText(file);
            if (NONE_MARKER.equals(text)) {
                return NONE;
            }
            return fromJson(text);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Writes the compact copy, or the {@code none} marker when {@code analysis} is null (a 404
     * — the reference caches only Missing/analysis, SpotifyTrackExtras.kt:144-146, so a
     * transport failure or a malformed body never lands here). A temp file then rename, the
     * LyricsStore write shape.
     */
    public static void store(String id, SpotifyAnalysis analysis) {
        if (TextUtils.isEmpty(id)) {
            return;
        }
        File file = fileOf(id);
        if (file == null) {
            return;
        }
        try {
            String text = analysis != null ? analysis.toJson() : NONE_MARKER;
            if (text == null) {
                return;
            }
            File dir = file.getParentFile();
            if (dir != null && !dir.isDirectory()) {
                dir.mkdirs();
            }
            File temp = new File(dir, file.getName() + ".tmp");
            writeText(temp, text);
            if (!temp.renameTo(file)) {
                file.delete();
                temp.renameTo(file);
            }
        } catch (Throwable ignored) {
        }
    }

    private static File fileOf(String id) {
        try {
            File cache = ApplicationLoader.applicationContext.getCacheDir();
            return cache == null ? null : new File(cache, "spotify/analysis/" + id + ".json");
        } catch (Throwable ignored) {
            return null;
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
