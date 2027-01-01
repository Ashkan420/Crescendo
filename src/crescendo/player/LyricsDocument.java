package crescendo.player;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;

/**
 * Provider-neutral lyrics model, shared by every source and by the renderer.
 *
 * <p>A document is a flat, ordered list of {@link LyricsLine}. A line may carry word timing when
 * its provider gave it; a line without words is drawn as a whole. Background vocals and the
 * opposite (duet) vocalist are lines in the same flat list, tied to the line they belong to by
 * {@link LyricsLine#groupId} and linked through {@link #childrenOf(int)}.
 *
 * <p>Word timing is never flattened: a {@code SYLLABLE} document keeps every word's window all
 * the way to the renderer.
 */
public final class LyricsDocument {

    /** Word-by-word or syllable-by-syllable timing. */
    public static final String SYLLABLE = "SYLLABLE";
    /** One timestamp per line. */
    public static final String LINE = "LINE";
    /** No timing at all. */
    public static final String PLAIN = "PLAIN";

    public static final int SOURCE_FILE = 0;
    public static final int SOURCE_ONLINE = 1;

    /**
     * Reference PIN_LOOKAHEAD (ScrollPolicyController.kt:52): the anchor line keeps the view
     * unless its group is still singing when this many real lines after it have started.
     */
    private static final int PIN_LOOKAHEAD = 2;

    /** A word inside a line. Only {@code SYLLABLE} documents populate these. */
    public static final class LyricsWord {

        public final String text;
        public final long startMs;
        public final long endMs;
        /**
         * True when this word continues the previous one with no space between them, either
         * because the source said so ({@code IsPartOfWord}) or because the timing marks were
         * written flush against each other.
         */
        public final boolean glueToPrevious;
        /** Transliteration of this word, when the source shipped one. */
        public final String romanization;

        public LyricsWord(String text, long startMs, long endMs, boolean glueToPrevious, String romanization) {
            this.text = text == null ? "" : text;
            this.startMs = startMs;
            this.endMs = endMs;
            this.glueToPrevious = glueToPrevious;
            this.romanization = romanization;
        }

        public long durationMs() {
            return Math.max(0L, endMs - startMs);
        }
    }

    /** One lyric line. */
    public static final class LyricsLine {

        public final long startMs;
        public final long endMs;
        /** The line as written, word spacing included. */
        public final String text;
        /** Word timing; empty for {@code LINE} and {@code PLAIN} documents. */
        public final List<LyricsWord> words;
        /** Background vocals ({@code ttm:role="x-bg"}), drawn under their parent line. */
        public final boolean isBackground;
        /** The opposite vocalist in a duet, aligned to the right edge. */
        public final boolean isDuetRight;
        /** Transliteration of the whole line, when the source shipped one. */
        public final String romanization;
        /** Translation of the whole line, when the source shipped one. */
        public final String translation;
        /** Ties background vocals to the lead line they belong to. */
        public final int groupId;

        /** Index in {@link #lines} of the lead line this one hangs under, or -1. Set by the document. */
        int parentIndex = -1;

        public LyricsLine(long startMs, long endMs, String text, List<LyricsWord> words,
                          boolean isBackground, boolean isDuetRight,
                          String romanization, String translation, int groupId) {
            this.startMs = startMs;
            this.endMs = endMs;
            this.text = text == null ? "" : text;
            this.words = words == null ? Collections.<LyricsWord>emptyList() : words;
            this.isBackground = isBackground;
            this.isDuetRight = isDuetRight;
            this.romanization = romanization;
            this.translation = translation;
            this.groupId = groupId;
        }

        public long durationMs() {
            return Math.max(0L, endMs - startMs);
        }

        public boolean isTimed() {
            return startMs >= 0;
        }

        /** True when the line has no words to sweep, so it is drawn as one run of text. */
        public boolean isWholeLine() {
            return words.isEmpty();
        }

        public String displayText() {
            if (!words.isEmpty()) {
                return joinWords(words);
            }
            return text;
        }

        public int parentIndex() {
            return parentIndex;
        }
    }

    /** Where the lyrics came from, for the attribution footer. */
    public static final class Attribution {

        /** The source the plugin queried, e.g. {@code "Spicy Lyrics"}. */
        public final String provider;
        /** Who that source credits in turn, e.g. {@code "Apple Music"}. */
        public final String origin;
        /** Uploader handle, without the leading {@code @}. */
        public final String uploader;
        public final String uploaderUrl;
        /** Uploader's avatar, https-only (the reference's guard, SpicyLyricsProvider.kt:242). */
        public final String uploaderAvatarUrl;
        /** Maker or transcriber handle, without the leading {@code @}. */
        public final String maker;
        public final String makerUrl;
        /** Maker's avatar, https-only (the reference's guard, SpicyLyricsProvider.kt:242). */
        public final String makerAvatarUrl;
        public final List<String> songwriters;

        public Attribution(String provider, String origin, String uploader, String uploaderUrl,
                           String maker, String makerUrl, List<String> songwriters) {
            this(provider, origin, uploader, uploaderUrl, null, maker, makerUrl, null, songwriters);
        }

        public Attribution(String provider, String origin, String uploader, String uploaderUrl,
                           String uploaderAvatarUrl, String maker, String makerUrl,
                           String makerAvatarUrl, List<String> songwriters) {
            this.provider = provider;
            this.origin = origin;
            this.uploader = uploader;
            this.uploaderUrl = uploaderUrl;
            this.uploaderAvatarUrl = uploaderAvatarUrl;
            this.maker = maker;
            this.makerUrl = makerUrl;
            this.makerAvatarUrl = makerAvatarUrl;
            this.songwriters = songwriters == null ? Collections.<String>emptyList() : songwriters;
        }

        public Attribution withProvider(String value) {
            return new Attribution(value, origin, uploader, uploaderUrl, uploaderAvatarUrl,
                    maker, makerUrl, makerAvatarUrl, songwriters);
        }

        public boolean isEmpty() {
            return (provider == null || provider.isEmpty())
                    && (origin == null || origin.isEmpty())
                    && (uploader == null || uploader.isEmpty())
                    && (maker == null || maker.isEmpty());
        }
    }

    /** {@link #SYLLABLE}, {@link #LINE} or {@link #PLAIN}. */
    public final String syncType;
    /** Display name of the source this document came from. */
    public final String source;
    /** {@link #SOURCE_FILE} or {@link #SOURCE_ONLINE}. */
    public final int origin;
    public final List<LyricsLine> lines;
    public final Attribution attribution;
    public final boolean instrumental;

    /** Indices into {@link #lines} of the lead lines, in time order. */
    private final int[] leadIndices;
    private final long[] leadStarts;
    /** {@code children[leadPosition]} holds the indices of that lead line's background vocals. */
    private final int[][] children;
    /** For a line index, its position in {@link #leadIndices}; -1 for a background line. */
    private final int[] leadPositionOfLine;
    private final long endMs;

    private LyricsDocument(String syncType, String source, int origin, List<LyricsLine> lines,
                           Attribution attribution, boolean instrumental) {
        this.syncType = syncType;
        this.source = source;
        this.origin = origin;
        this.lines = Collections.unmodifiableList(lines);
        this.attribution = attribution != null ? attribution : new Attribution(source, null, null, null, null, null, null);
        this.instrumental = instrumental;

        ArrayList<Integer> leads = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            if (!lines.get(i).isBackground) {
                leads.add(i);
            }
        }
        int leadCount = leads.size();
        leadIndices = new int[leadCount];
        leadStarts = new long[leadCount];
        leadPositionOfLine = new int[lines.size()];
        for (int i = 0; i < lines.size(); i++) {
            leadPositionOfLine[i] = -1;
        }
        for (int i = 0; i < leadCount; i++) {
            int index = leads.get(i);
            leadIndices[i] = index;
            leadStarts[i] = lines.get(index).startMs;
            leadPositionOfLine[index] = i;
        }

        children = new int[leadCount][];
        int[] counts = new int[leadCount];
        for (int i = 0; i < lines.size(); i++) {
            LyricsLine line = lines.get(i);
            if (!line.isBackground) {
                continue;
            }
            int parent = line.parentIndex;
            if (parent < 0 || parent >= lines.size()) {
                continue;
            }
            int position = leadPositionOfLine[parent];
            if (position >= 0) {
                counts[position]++;
            }
        }
        for (int i = 0; i < leadCount; i++) {
            children[i] = counts[i] == 0 ? EMPTY : new int[counts[i]];
        }
        int[] filled = new int[leadCount];
        for (int i = 0; i < lines.size(); i++) {
            LyricsLine line = lines.get(i);
            if (!line.isBackground) {
                continue;
            }
            int parent = line.parentIndex;
            if (parent < 0 || parent >= lines.size()) {
                continue;
            }
            int position = leadPositionOfLine[parent];
            if (position >= 0) {
                children[position][filled[position]++] = i;
            }
        }

        long last = 0L;
        for (int i = 0; i < lines.size(); i++) {
            long end = lines.get(i).endMs;
            if (end > last) {
                last = end;
            }
        }
        this.endMs = last;
    }

    private static final int[] EMPTY = new int[0];

    public boolean isEmpty() {
        return lines.isEmpty();
    }

    /** True when the lines carry time, so the renderer can follow playback. */
    public boolean isTimed() {
        return !PLAIN.equals(syncType);
    }

    public boolean isWordSynced() {
        return SYLLABLE.equals(syncType);
    }

    /** End of the last line, or 0 for an untimed document. */
    public long endMs() {
        return endMs;
    }

    public Attribution attribution() {
        return attribution;
    }

    /**
     * The same document with richer attribution, for a provider that has to read the payload before
     * it can name its uploader. The line list is shared, not copied.
     */
    public LyricsDocument withAttribution(Attribution value) {
        if (value == null) {
            return this;
        }
        return new LyricsDocument(syncType, source, origin, lines, value, instrumental);
    }

    /**
     * The same document with a whole-line translation per line (the translation engine's answer),
     * rebuilt rather than mutated because lines are final — the {@code fillLineEnds} shape. Lines
     * are kept in document order (the builder's stable sort preserves it), and the line list is
     * rebuilt from scratch, so background vocals keep their parent links through the builder.
     */
    public LyricsDocument withTranslations(String[] perLine) {
        if (perLine == null || perLine.length < lines.size()) {
            return this;
        }
        // The new group ids are handed out in the order the leads are re-added, which is the
        // sorted order - not the order the original builder met them. Map old to new first, the
        // fillLineEnds shape, or a vocal re-added under its old id lands under another lead.
        HashMap<Integer, Integer> groups = new HashMap<>();
        int next = 0;
        for (int i = 0; i < lines.size(); i++) {
            LyricsLine line = lines.get(i);
            if (!line.isBackground && !groups.containsKey(line.groupId)) {
                groups.put(line.groupId, next++);
            }
        }
        Builder builder = new Builder();
        for (int i = 0; i < lines.size(); i++) {
            LyricsLine line = lines.get(i);
            String translation = perLine[i];
            if (line.isBackground) {
                Integer group = groups.get(line.groupId);
                if (group != null) {
                    builder.addBackground(group, line.startMs, line.endMs, line.text,
                            line.words, line.romanization, translation);
                }
            } else {
                builder.addLead(line.startMs, line.endMs, line.text, line.words, line.isDuetRight,
                        line.romanization,
                        translation != null && !translation.trim().isEmpty() ? translation : line.translation);
            }
        }
        return builder.build(syncType, source, origin, attribution, instrumental);
    }

    /**
     * The lead line being sung at {@code ms}, as an index into {@link #lines}, or -1 before the
     * first line. Background vocals are never returned: they hang under their lead line.
     */
    public int indexAt(long ms) {
        if (leadIndices.length == 0) {
            return -1;
        }
        int lo = 0;
        int hi = leadIndices.length - 1;
        int found = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (leadStarts[mid] <= ms) {
                found = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return found < 0 ? -1 : leadIndices[found];
    }

    /**
     * The document's first lead line's index, or -1 when there are none. The distance ladder's
     * opening anchor sits one slot before it: the app's leading interlude is a synthesized line
     * in exactly that slot (LyricsTimelineBuilder.kt:34-37), and its blur ladder hangs there
     * from the first frame, so the first sung line reads at distance 1.
     */
    public int firstLeadIndex() {
        return leadIndices.length == 0 ? -1 : leadIndices[0];
    }

    /**
     * The line the view should keep centred while {@code ms} plays: the plugin's port of the
     * reference's scroll policy (ScrollPolicyController.selectTargetIndex), the branch for leads
     * sung at the same time.
     *
     * <p>Every line whose own {@code startMs..endMs} window covers the clock is active, leads and
     * background vocals alike, so a second voice starting while the first still sings does not
     * take the view - both stay on screen. The anchor is the first active lead; the handover to a
     * later one comes only when the anchor's group is still singing by the time the second real
     * line after it starts ({@link #PIN_LOOKAHEAD}), and then it lands on the first active lead
     * while the active leads are adjacent (no real line between them), else the last.
     *
     * <p>A background vocal belongs to the lead it hangs under, but one still active under a later
     * lead is the tail of a line already passed, so it never drags the view back up: only vocals
     * whose lead is the frontmost active one count as part of it. A group ends at its lead's end
     * or its last background vocal's, whichever is later - and the lead's own end already carries
     * that stretch, because both parsers widen a lead's window over the vocals sung under it (the
     * reference's TtmlLyricsParser: "Background vocals can start before, or run past, the lead
     * line; the lead's window covers them"). That stretch is wanted: while a lead and its vocal
     * are both still on screen singing, the view holds the pair until the vocal finishes too, and
     * only the lookahead rule below hands over earlier. A line "starts" when its own words do
     * ({@link #sungFromMs}), not when a background vocal sung ahead of the group does.
     *
     * @return the index of the line to keep centred, or -1 when no line's window covers {@code ms}
     */
    public int selectTargetIndex(long ms) {
        int count = lines.size();
        // The active sweep: the first and last active lines and the frontmost lead any active
        // line belongs to, which is what a still-singing background vocal is judged against.
        int firstActive = -1;
        int frontLead = -1;
        for (int i = 0; i < count; i++) {
            LyricsLine line = lines.get(i);
            if (ms < line.startMs || ms > line.endMs) {
                continue;
            }
            if (firstActive < 0) {
                firstActive = i;
            }
            int lead = leadIndexOf(i);
            if (lead > frontLead) {
                frontLead = lead;
            }
        }
        if (firstActive < 0) {
            return -1;
        }
        // The active leads in order, backgrounds dropped when they hang under one the song has
        // already passed. Document order keeps this non-decreasing: a vocal's lead always sits
        // above it, and a kept vocal's lead is the frontmost one there is.
        int anchor = -1;
        int lastLead = -1;
        for (int i = firstActive; i < count; i++) {
            LyricsLine line = lines.get(i);
            if (ms < line.startMs || ms > line.endMs) {
                continue;
            }
            int lead = leadIndexOf(i);
            if (line.isBackground && lead < frontLead) {
                continue;
            }
            if (anchor < 0) {
                anchor = lead;
            }
            lastLead = lead;
        }

        // The handover test: the second real line after the anchor, against when the anchor's
        // whole group (its background vocals included) is done singing.
        int lookahead = -1;
        int seen = 0;
        for (int i = anchor + 1; i < count; i++) {
            if (lines.get(i).isBackground) {
                continue;
            }
            if (++seen == PIN_LOOKAHEAD) {
                lookahead = i;
                break;
            }
        }
        long groupEnd = lines.get(anchor).endMs;
        for (int k = anchor + 1; k < count && lines.get(k).isBackground; k++) {
            long end = lines.get(k).endMs;
            if (end > groupEnd) {
                groupEnd = end;
            }
        }
        if (lookahead < 0 || groupEnd <= sungFromMs(lookahead)) {
            return anchor;
        }
        for (int i = anchor + 1; i < lastLead; i++) {
            if (!lines.get(i).isBackground) {
                // A real line stands between the active leads, so they are not adjacent and the
                // view moves to the last of them rather than holding the first.
                return lastLead;
            }
        }
        return anchor;
    }

    /**
     * When this line's own words begin: the first word that is not blank, floored at the line's
     * own start - a group may start earlier, with a background vocal sung ahead of it
     * (ScrollPolicyController.sungFrom).
     */
    public long sungFromMs(int index) {
        LyricsLine line = lines.get(index);
        List<LyricsWord> words = line.words;
        for (int i = 0; i < words.size(); i++) {
            String text = words.get(i).text;
            if (text != null && !text.trim().isEmpty()) {
                return Math.max(words.get(i).startMs, line.startMs);
            }
        }
        return line.startMs;
    }

    /**
     * The lead line this index hangs under: itself for a lead, {@link LyricsLine#parentIndex} for
     * a background vocal the document linked, and otherwise the nearest lead above it.
     */
    private int leadIndexOf(int index) {
        LyricsLine line = lines.get(index);
        if (!line.isBackground) {
            return index;
        }
        if (line.parentIndex >= 0) {
            return line.parentIndex;
        }
        int j = index;
        while (j > 0 && lines.get(j).isBackground) {
            j--;
        }
        return j;
    }

    /** Indices of the background vocals belonging to the lead line at {@code index}. */
    public int[] childrenOf(int index) {
        if (index < 0 || index >= leadPositionOfLine.length) {
            return EMPTY;
        }
        int position = leadPositionOfLine[index];
        return position < 0 ? EMPTY : children[position];
    }

    /** Second line of a duet, when {@code index} is a lead line and it sings from the right. */
    public boolean isDuetRight(int index) {
        return index >= 0 && index < lines.size() && lines.get(index).isDuetRight;
    }

    /** Joins words with the spacing their timing marks implied. */
    public static String joinWords(List<LyricsWord> words) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < words.size(); i++) {
            LyricsWord word = words.get(i);
            if (i > 0 && !word.glueToPrevious) {
                sb.append(' ');
            }
            sb.append(word.text);
        }
        return sb.toString();
    }

    /** Collects lines and turns them into a document. */
    public static final class Builder {

        private final ArrayList<LyricsLine> lines = new ArrayList<>();
        private int nextGroup = 0;

        /** Adds a lead line and returns the group id a background vocal should carry. */
        public int addLead(long startMs, long endMs, String text, List<LyricsWord> words,
                           boolean duetRight, String romanization, String translation) {
            int group = nextGroup++;
            lines.add(new LyricsLine(startMs, endMs, text, words, false, duetRight, romanization, translation, group));
            return group;
        }

        /** Adds a background vocal under the group returned by {@link #addLead}. */
        public void addBackground(int group, long startMs, long endMs, String text,
                                  List<LyricsWord> words, String romanization) {
            addBackground(group, startMs, endMs, text, words, romanization, null);
        }

        /** Adds a background vocal that carries its own whole-line translation. */
        public void addBackground(int group, long startMs, long endMs, String text,
                                  List<LyricsWord> words, String romanization, String translation) {
            lines.add(new LyricsLine(startMs, endMs, text, words, true, false, romanization, translation, group));
        }

        public void add(LyricsLine line) {
            lines.add(line);
        }

        public int size() {
            return lines.size();
        }

        public boolean isEmpty() {
            return lines.isEmpty();
        }

        public LyricsDocument build(String syncType, String source, int origin,
                                    Attribution attribution, boolean instrumental) {
            Collections.sort(lines, ORDER);
            // Attach each background line to the last lead line of its group that comes before it.
            int highestGroup = -1;
            for (LyricsLine line : lines) {
                if (line.groupId > highestGroup) {
                    highestGroup = line.groupId;
                }
            }
            int[] leadOfGroup = new int[highestGroup + 1];
            for (int i = 0; i < leadOfGroup.length; i++) {
                leadOfGroup[i] = -1;
            }
            for (int i = 0; i < lines.size(); i++) {
                LyricsLine line = lines.get(i);
                if (line.groupId >= 0 && line.groupId < leadOfGroup.length) {
                    if (line.isBackground) {
                        line.parentIndex = leadOfGroup[line.groupId];
                    } else {
                        leadOfGroup[line.groupId] = i;
                    }
                }
            }
            return new LyricsDocument(syncType, source, origin, lines, attribution, instrumental);
        }
    }

    /** Time order, with a lead line ahead of a background vocal that starts at the same moment. */
    private static final Comparator<LyricsLine> ORDER = new Comparator<LyricsLine>() {
        @Override
        public int compare(LyricsLine a, LyricsLine b) {
            if (a.startMs != b.startMs) {
                return a.startMs < b.startMs ? -1 : 1;
            }
            if (a.isBackground != b.isBackground) {
                return a.isBackground ? 1 : -1;
            }
            return 0;
        }
    };

    /** A document with no lyrics, used for tracks the providers call instrumental. */
    public static LyricsDocument instrumental(String source) {
        return new LyricsDocument(PLAIN, source, SOURCE_ONLINE, new ArrayList<LyricsLine>(),
                new Attribution(source, null, null, null, null, null, null), true);
    }
}
