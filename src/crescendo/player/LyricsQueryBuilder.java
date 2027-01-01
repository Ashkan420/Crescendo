package crescendo.player;

import android.text.TextUtils;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns what the player reports into names a lyrics search can use.
 *
 * <p>Players of local files often report the file name as the title
 * ("03 - Artist - Song (Official Video).mp3") with no artist, or the video's title with the channel
 * as the artist. Both are recovered here; anything already tagged passes through unchanged.
 */
public final class LyricsQueryBuilder {

    public static final class Names {
        public final String title;
        public final String artist;

        Names(String title, String artist) {
            this.title = title;
            this.artist = artist;
        }
    }

    private static final Pattern EXTENSION = Pattern.compile(
            "\\.(mp3|flac|m4a|aac|ogg|oga|opus|wav|wma|aiff?|alac|ape|wv|mka|webm|mp4|m4v|mkv|3gp)$",
            Pattern.CASE_INSENSITIVE);

    /** "03 - ", "1-03. ", "07) ", or a zero-padded bare number, so "7 rings" survives. */
    private static final Pattern TRACK_NUMBER = Pattern.compile(
            "^(?:\\d{1,3}(?:-\\d{1,3})?\\s*[-.)_]\\s*|0\\d\\s+)(?=\\S)");

    /**
     * Download-site leftovers: "(Official Music Video)", "[Lyrics]", "(HD)". Kept narrow so real
     * title brackets ("(Remix)", "(feat. X)", "(Taylor's Version)") survive.
     */
    private static final Pattern JUNK = Pattern.compile(
            "\\s*[(\\[](?:official\\s+)?(?:music\\s+|lyric\\s+|lyrics\\s+)?(?:video|audio|visuali[sz]er|lyrics?|mv|m/v|hd|hq|4k)[)\\]]",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern ARTIST_SEPARATOR = Pattern.compile("\\s+[-–—]\\s+");

    /** Channel names video players report as the artist: "RickAstleyVEVO", "Artist - Topic". */
    private static final Pattern CHANNEL_SUFFIX = Pattern.compile("(?:VEVO|\\s+-\\s+Topic)$");

    // A last bracket of Latin letters only: "夜に駆ける (Yoru ni Kakeru)", "群青 [Gunjou]" - the
    // fullwidth brackets included. The pattern itself is written with regex-level escapes, so
    // the literal stays ASCII.
    private static final Pattern LATIN_BRACKET = Pattern.compile(
            "\\s*[(\\[\\uFF08\\uFF3B]([A-Za-z0-9\\s'\\u2019.,!?&:~-]*[A-Za-z]"
                    + "[A-Za-z0-9\\s'\\u2019.,!?&:~-]*)[)\\]\\uFF09\\uFF3D]$");
    /** Japanese kana, the Han blocks and Hangul: the scripts whose titles get a romanized copy. */
    private static final Pattern CJK = Pattern.compile(
            "[\\u3040-\\u30FF\\u3400-\\u4DBF\\u4E00-\\u9FFF\\uAC00-\\uD7AF]");
    /** What a Latin bracket says when it isn't the title spelled out: a version or a credit. */
    private static final Pattern VERSION_NOTE = Pattern.compile(
            "\\b(?:feat|ft|with|prod|from|remix|mix|ver|version|edit|live|acoustic|inst|"
                    + "instrumental|off\\s+vocal|tv|size|cover|remaster(?:ed)?|english|eng|"
                    + "japanese|korean|chinese|op|ed|opening|ending|ost|theme|soundtrack|demo|"
                    + "bonus|radio|extended|short|full|piano|orchestra|self|re-?recorded|sped|"
                    + "slowed|nightcore)\\b",
            Pattern.CASE_INSENSITIVE);

    /** Telegram channel tags people paste into tags, e.g. "@somechannel" or "t.me/x". */
    private static final Pattern TELEGRAM_TAG = Pattern.compile(
            "(?:^|\\s)(?:@[A-Za-z0-9_]{3,}|https?://t\\.me/\\S+|t\\.me/\\S+)(?=\\s|$)");

    private static final java.util.HashSet<String> UNKNOWN_ARTISTS = new java.util.HashSet<>();

    static {
        UNKNOWN_ARTISTS.add("");
        UNKNOWN_ARTISTS.add("<unknown>");
        UNKNOWN_ARTISTS.add("unknown");
        UNKNOWN_ARTISTS.add("unknown artist");
        UNKNOWN_ARTISTS.add("неизвестен");
        UNKNOWN_ARTISTS.add("исполнитель неизвестен");
    }

    private LyricsQueryBuilder() {
    }

    /** Builds the query the providers are asked with, cleaning both names first. */
    public static LyricsSource.LyricsQuery from(String rawArtist, String rawTitle, String album, int durationSec) {
        String artist = trimToNull(rawArtist);
        String title = trimToNull(rawTitle);
        if (title != null) {
            title = stripTelegramTags(title);
        }
        if (artist != null) {
            artist = stripTelegramTags(artist);
        }
        Names names = clean(title == null ? "" : title, artist == null ? "" : artist);
        String cleanTitle = trimToNull(names.title);
        String cleanArtist = trimToNull(names.artist);
        return new LyricsSource.LyricsQuery(cleanArtist,
                cleanTitle == null ? trimToNull(rawTitle) : cleanTitle,
                trimToNull(album), durationSec, artist, title);
    }

    public static Names clean(String title, String artist) {
        Names names = names(title, artist);
        return new Names(withoutRomanizedTitle(names.title), names.artist);
    }

    /** The names before the romanized-copy rule: file names, junk brackets and channel suffixes. */
    private static Names names(String title, String artist) {
        String rawTitle = title == null ? "" : title.trim();
        String artistTrimmed = artist == null ? "" : artist.trim();
        boolean artistKnown = !UNKNOWN_ARTISTS.contains(artistTrimmed.toLowerCase(Locale.ROOT));
        boolean fileName = EXTENSION.matcher(rawTitle).find();
        if (artistKnown && !fileName) {
            return video(rawTitle, artistTrimmed);
        }

        String name = EXTENSION.matcher(rawTitle).replaceAll("");
        // "Artist_-_Song" style names use underscores for every space.
        if (fileName && name.indexOf(' ') < 0) {
            name = name.replace('_', ' ');
        }
        name = TRACK_NUMBER.matcher(name).replaceAll("");
        name = JUNK.matcher(name).replaceAll("");
        name = name.trim();

        if (artistKnown) {
            return new Names(name.isEmpty() ? rawTitle : name, artistTrimmed);
        }
        String[] parts = ARTIST_SEPARATOR.split(name, 2);
        if (parts.length == 2 && !parts[0].trim().isEmpty() && !parts[1].trim().isEmpty()) {
            return new Names(parts[1].trim(), parts[0].trim());
        }
        return new Names(name.isEmpty() ? rawTitle : name, "");
    }

    /**
     * A tagged track, which is often a video on YouTube Music: "Artist - Song (Official Video)" by
     * the channel "ArtistVEVO". The song's own names come out; anything else passes through.
     *
     * <p>Feat, "with" and remaster notes stay in the title, exactly as the reference leaves them
     * (TrackNameCleaner's junk pattern is deliberately narrow, :19): the Spotify matcher scores
     * title parts, and every provider searches better on the full name. This builder once stripped
     * "(with …)" from the end of a title, and since "with" is an ordinary English word that turned
     * "Die With A Smile" into "Die" and "Building Steam With a Grain of Salt" into "Building
     * Steam" — every source was then asked for a song that does not exist.
     */
    private static Names video(String title, String artist) {
        String channel = CHANNEL_SUFFIX.matcher(artist).replaceAll("").trim();
        if (channel.isEmpty()) {
            channel = artist;
        }
        String name = JUNK.matcher(title).replaceAll("");
        name = name.trim();
        if (name.isEmpty()) {
            name = title;
        }
        String[] parts = ARTIST_SEPARATOR.split(name, 2);
        // Split only when the part before the dash is the channel itself.
        if (parts.length == 2 && !parts[0].trim().isEmpty() && !parts[1].trim().isEmpty()
                && squashed(parts[0]).equals(squashed(channel))) {
            return new Names(parts[1].trim(), parts[0].trim());
        }
        return new Names(name, channel);
    }

    /**
     * Without a romanized copy of the title that some players (YouTube Music) put after the
     * original: "夜に駆ける (Yoru ni Kakeru)" is searched as "夜に駆ける", the name the sources
     * file it under. Only after a title in Japanese, Chinese or Korean script, and never a
     * version or a credit ("(TV Size)", "(feat. X)", "(From "Show")"). The reference's rule,
     * ported whole (TrackNameCleaner.kt:85-90 at v0.20.1, upstream 9d163c2) - as narrow as the
     * junk pattern above, for the reason {@link #video} records.
     */
    static String withoutRomanizedTitle(String title) {
        Matcher bracket = LATIN_BRACKET.matcher(title);
        if (!bracket.find()) {
            return title;
        }
        String rest = title.substring(0, bracket.start()).trim();
        if (!CJK.matcher(rest).find() || VERSION_NOTE.matcher(bracket.group(1)).find()) {
            return title;
        }
        return rest;
    }

    private static String stripTelegramTags(String value) {
        String out = TELEGRAM_TAG.matcher(value).replaceAll(" ").trim();
        return out.isEmpty() ? value : out;
    }

    private static String squashed(String value) {
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** True when the artist name carries no information, so a "artist - title" split is worth trying. */
    public static boolean isGenericArtist(String artist) {
        if (TextUtils.isEmpty(artist)) {
            return true;
        }
        String lower = artist.trim().toLowerCase(Locale.ROOT);
        if (UNKNOWN_ARTISTS.contains(lower)) {
            return true;
        }
        return lower.equals("various artists") || lower.equals("va") || lower.equals("music");
    }

    /** Extracts "artist - title" from one string, or null when there is no separator. */
    public static Names splitArtistTitle(String value) {
        if (value == null) {
            return null;
        }
        Matcher matcher = ARTIST_SEPARATOR.matcher(value.trim());
        if (!matcher.find()) {
            return null;
        }
        String left = value.substring(0, matcher.start()).trim();
        String right = value.substring(matcher.end()).trim();
        if (left.isEmpty() || right.isEmpty()) {
            return null;
        }
        return new Names(right, left);
    }
}
