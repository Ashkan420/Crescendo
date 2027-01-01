package crescendo.player;

import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

/**
 * The log the settings page shows: what the lyrics pipeline did, in order, in memory only.
 *
 * <p>{@link LyricsRepository#lastDebug()} answers "what did the cascade decide"; this answers "in
 * what order did things happen, and what did the network say on the way". Diagnosing a track used to
 * mean adb logcat and a grep, which is no help to anyone holding the phone.
 *
 * <p>Written from provider threads and read from the UI thread, so every entry point is
 * synchronized and a snapshot is a copy: the page is drawn while lookups keep landing.
 *
 * <p>Public so the translation engine's own package ({@code crescendo.player.translation}) writes
 * into the same log; the reader reads one page, not two.
 */
public final class LyricsLog {

    static final int LEVEL_DEBUG = 0;
    static final int LEVEL_INFO = 1;
    static final int LEVEL_WARN = 2;
    static final int LEVEL_ERROR = 3;

    /**
     * Lines kept. A lookup is one line per provider plus the answer, so this is roughly the last
     * fifty tracks — well past the point where the reader is still looking at the same song.
     */
    static final int CAPACITY = 500;

    private static final String DATE_FORMAT = "HH:mm:ss";

    private static final Entry[] RING = new Entry[CAPACITY];
    private static int next;
    private static int size;

    private LyricsLog() {
    }

    public static void debug(String tag, String message) {
        add(LEVEL_DEBUG, tag, message);
    }

    public static void info(String tag, String message) {
        add(LEVEL_INFO, tag, message);
    }

    public static void warn(String tag, String message) {
        add(LEVEL_WARN, tag, message);
    }

    public static void error(String tag, String message) {
        add(LEVEL_ERROR, tag, message);
    }

    /** The logcat tag, so a bug can be read from adb without the reader having to hold the phone. */
    private static final String LOGCAT_TAG = "Crescendo";

    static void add(int level, String tag, String message) {
        // Phase 149 F13: the logcat mirror prints outside the class monitor — a println is a
        // stall every concurrent holder of the lock queues behind, and the ring's semantics
        // only need the buffer writes confined. The line is snapshotted under the lock; the
        // string that prints after is the same one the monitor would have printed.
        final String line;
        synchronized (LyricsLog.class) {
            Entry entry = new Entry();
            entry.millis = System.currentTimeMillis();
            entry.level = level;
            entry.tag = tag == null ? "" : tag;
            entry.message = message == null ? "" : message;
            RING[next] = entry;
            next = (next + 1) % CAPACITY;
            if (size < CAPACITY) {
                size++;
            }
            line = entry.tag + ": " + entry.message;
        }
        // Mirrored to logcat as well: the buffer is what the settings page shows, and this is what
        // makes a report of "it timed out" something that can be read back afterwards.
        try {
            android.util.Log.println(logcatPriority(level), LOGCAT_TAG, line);
        } catch (Throwable ignored) {
        }
    }

    private static int logcatPriority(int level) {
        switch (level) {
            case LEVEL_WARN:
                return android.util.Log.WARN;
            case LEVEL_ERROR:
                return android.util.Log.ERROR;
            case LEVEL_INFO:
                return android.util.Log.INFO;
            default:
                return android.util.Log.DEBUG;
        }
    }

    /**
     * The whole buffer, oldest first, one line each, as
     * {@code <level letter> <HH:mm:ss> <tag>: <message>}. The level letter is what the Logs page
     * colours a line by, which is why it leads, and why this stays plain text for the clipboard.
     */
    static synchronized String snapshot() {
        if (size == 0) {
            return "";
        }
        StringBuilder out = new StringBuilder(size * 72);
        SimpleDateFormat format = new SimpleDateFormat(DATE_FORMAT, Locale.US);
        int start = size == CAPACITY ? next : 0;
        for (int i = 0; i < size; i++) {
            Entry entry = RING[(start + i) % CAPACITY];
            if (out.length() > 0) {
                out.append('\n');
            }
            out.append(letter(entry.level))
                    .append(' ')
                    .append(format.format(new Date(entry.millis)))
                    .append(' ')
                    .append(entry.tag)
                    .append(": ")
                    .append(entry.message);
        }
        return out.toString();
    }

    static synchronized void clear() {
        Arrays.fill(RING, null);
        next = 0;
        size = 0;
    }

    static synchronized int count() {
        return size;
    }

    private static char letter(int level) {
        switch (level) {
            case LEVEL_INFO:
                return 'I';
            case LEVEL_WARN:
                return 'W';
            case LEVEL_ERROR:
                return 'E';
            default:
                return 'D';
        }
    }

    /** One line, stamped when it was written rather than when the page is built. */
    private static final class Entry {
        long millis;
        int level;
        String tag;
        String message;
    }
}
