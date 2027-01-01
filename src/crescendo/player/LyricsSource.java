package crescendo.player;

import android.text.TextUtils;

import java.util.Locale;

/**
 * One lyrics provider.
 *
 * <p>{@link #fetch} blocks, so it runs on a pool thread and the repository enforces the deadline
 * around it. Implementations must not touch the UI thread and must translate every failure into
 * a {@link SourceResult} rather than throwing.
 */
public interface LyricsSource {

    int CAP_WORD_SYNC = 1;
    int CAP_LINE_SYNC = 1 << 1;
    int CAP_PLAIN = 1 << 2;
    int CAP_TRANSLATION = 1 << 3;
    int CAP_TRANSLITERATION = 1 << 4;
    int CAP_CONTRIBUTOR = 1 << 5;

    /** Stable id, used in settings and in cache records. */
    String id();

    /** Name shown in settings and the attribution footer. */
    String displayName();

    /** Default rank; lower is asked earlier. */
    int defaultPriority();

    int capabilities();

    /** False when the source cannot run at all, e.g. a provider that needs an unset key. */
    boolean isConfigured();

    /** Why the source cannot run, for the diagnostics list. Null when it can. */
    String configurationProblem();

    SourceResult fetch(LyricsQuery query, int timeoutMs);

    /** What a query needs to carry. Title and artist are already cleaned. */
    final class LyricsQuery {

        public final String artist;
        public final String title;
        public final String album;
        public final int durationSec;
        /** The raw names the player reported, kept for the diagnostics panel. */
        public final String rawArtist;
        public final String rawTitle;

        public LyricsQuery(String artist, String title, String album, int durationSec,
                           String rawArtist, String rawTitle) {
            this.artist = artist;
            this.title = title;
            this.album = album;
            this.durationSec = durationSec;
            this.rawArtist = rawArtist;
            this.rawTitle = rawTitle;
        }

        /**
         * Cache identity: normalized artist, title and duration. Duration is part of it because a
         * remix and the original share a title, and the providers match on length.
         */
        public String key() {
            return lower(artist) + "\u0001" + lower(title) + "\u0001" + durationSec;
        }

        public boolean valid() {
            return !TextUtils.isEmpty(title);
        }

        /** "artist - title" for sources whose search endpoint takes one string. */
        public String searchText() {
            if (TextUtils.isEmpty(artist)) {
                return title == null ? "" : title;
            }
            return artist + " " + title;
        }

        /**
         * The parameters a lookup is built from, as the Logs page and the debug dialog show them:
         * the names the providers are asked with, plus the album and the length the matchers
         * score. Quoted so a name with spaces stays one field when the log is read back. The
         * player's own title rides along whenever the cleaning moved it, so a mangled name is
         * visible as one line — the "Die With A Smile" that once arrived as "Die" was found here.
         */
        public String describeSearch() {
            StringBuilder sb = new StringBuilder("title=\"").append(title)
                    .append("\" artist=\"").append(artist)
                    .append("\" album=\"").append(album == null ? "" : album)
                    .append("\" duration=").append(durationSec).append("s");
            if (rawTitle != null && !rawTitle.equals(title)) {
                sb.append(" raw_title=\"").append(rawTitle).append("\"");
            }
            return sb.toString();
        }

        /**
         * The normalised forms the Spotify matcher scores against, the parser's own view of the
         * same query: with these in the log, a scoring miss can be reproduced from the text alone,
         * without re-deriving the normalisation.
         */
        public String describeNormalised() {
            return "normalised: title=\"" + SpotifyCatalog.Matcher.normalize(title)
                    + "\" artist=\"" + SpotifyCatalog.Matcher.normalize(artist) + "\"";
        }

        private static String lower(String value) {
            return value == null ? "" : value.toLowerCase(Locale.ROOT);
        }
    }

    /** Why a source could not answer. Kept so the settings panel can explain it. */
    final class Failure {

        public static final int NETWORK = 0;
        public static final int CLIENT_REQUEST = 1;
        public static final int SERVER = 2;
        public static final int MALFORMED = 3;
        public static final int TIMEOUT = 4;
        /** The source's own breaker is open and the lookup was not even sent (Spicy's ladder). */
        public static final int COOLING = 5;

        public final int category;
        public final String message;
        public final boolean retryable;

        public Failure(int category, String message, boolean retryable) {
            this.category = category;
            this.message = message;
            this.retryable = retryable;
        }

        public String describe() {
            String label;
            switch (category) {
                case NETWORK:
                    label = "network error";
                    break;
                case CLIENT_REQUEST:
                    label = "request rejected";
                    break;
                case SERVER:
                    label = "server error";
                    break;
                case TIMEOUT:
                    label = "timed out";
                    break;
                case COOLING:
                    label = "cooling down";
                    break;
                default:
                    label = "unreadable response";
                    break;
            }
            return TextUtils.isEmpty(message) ? label : label + ": " + message;
        }
    }

    /** A provider's answer: lyrics, a clean miss, or a reason it could not answer. */
    final class SourceResult {

        public static final int KIND_HIT = 0;
        public static final int KIND_MISS = 1;
        public static final int KIND_UNAVAILABLE = 2;

        public final int kind;
        public final LyricsDocument document;
        public final Failure failure;
        /** Where the source says its own lyrics came from, e.g. "Apple Music". */
        public final String origin;

        private SourceResult(int kind, LyricsDocument document, Failure failure, String origin) {
            this.kind = kind;
            this.document = document;
            this.failure = failure;
            this.origin = origin;
        }

        public static SourceResult hit(LyricsDocument document) {
            return new SourceResult(KIND_HIT, document, null, null);
        }

        public static SourceResult hit(LyricsDocument document, String origin) {
            return new SourceResult(KIND_HIT, document, null, origin);
        }

        public static SourceResult miss() {
            return new SourceResult(KIND_MISS, null, null, null);
        }

        public static SourceResult unavailable(int category, String message, boolean retryable) {
            return new SourceResult(KIND_UNAVAILABLE, null, new Failure(category, message, retryable), null);
        }

        public boolean isHit() {
            return kind == KIND_HIT;
        }

        public boolean isUnavailable() {
            return kind == KIND_UNAVAILABLE;
        }
    }

    /** What one source did for one lookup, shown in Last Lookup Debug Info. */
    final class Attempt {

        public static final int OUTCOME_HIT = 0;
        public static final int OUTCOME_MISS = 1;
        public static final int OUTCOME_FAILED = 2;
        public static final int OUTCOME_TIMEOUT = 3;
        public static final int OUTCOME_DISABLED = 4;
        public static final int OUTCOME_SKIPPED = 5;
        public static final int OUTCOME_SHADOWED = 6;

        public final String sourceId;
        public final String displayName;
        public final int outcome;
        public final String detail;
        public final long elapsedMs;
        /** {@code SYLLABLE}, {@code LINE} or {@code PLAIN} for a hit; null otherwise. */
        public final String syncType;

        public Attempt(String sourceId, String displayName, int outcome, String detail,
                       long elapsedMs, String syncType) {
            this.sourceId = sourceId;
            this.displayName = displayName;
            this.outcome = outcome;
            this.detail = detail;
            this.elapsedMs = elapsedMs;
            this.syncType = syncType;
        }

        public String describe() {
            String label;
            switch (outcome) {
                case OUTCOME_HIT:
                    label = syncType == null ? "hit" : "hit (" + syncType.toLowerCase(Locale.ROOT) + ")";
                    break;
                case OUTCOME_MISS:
                    label = "no match";
                    break;
                case OUTCOME_FAILED:
                    label = "failed";
                    break;
                case OUTCOME_TIMEOUT:
                    label = "timed out";
                    break;
                case OUTCOME_DISABLED:
                    label = "disabled";
                    break;
                case OUTCOME_SKIPPED:
                    label = "skipped";
                    break;
                default:
                    label = "not used";
                    break;
            }
            StringBuilder sb = new StringBuilder();
            sb.append(displayName).append(": ").append(label);
            if (!TextUtils.isEmpty(detail)) {
                sb.append(" — ").append(detail);
            }
            if (elapsedMs > 0) {
                sb.append(" (").append(elapsedMs).append(" ms)");
            }
            return sb.toString();
        }
    }
}
