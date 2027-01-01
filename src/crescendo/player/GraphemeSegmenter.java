package crescendo.player;

/**
 * Splits a word into the units a reader counts as letters — graphemes, not code points.
 *
 * <p>The held-word renderer moves each letter on its own and divides the word's sung window over
 * them in equal slices, so the split decides both what moves and how the time is shared. A split
 * per code point agrees with the reader on Latin but not on combining marks or emoji-adjacent
 * text: "é" written as "e" plus U+0301 would count two letters and be drawn apart, where the
 * reference counts one (GraphemeSegmenter.kt:7-37). The segmentation is therefore the reference's
 * port: the platform's ICU character iterator on API 24+, the hand-rolled fallback below that,
 * then the conjunct join over both.
 */
final class GraphemeSegmenter {

    private GraphemeSegmenter() {
    }

    /** Splits {@code text} into graphemes, then joins conjuncts across them. */
    static String[] segment(String text) {
        if (text == null || text.isEmpty()) {
            return new String[0];
        }
        return joinConjuncts(android.os.Build.VERSION.SDK_INT >= 24
                ? segmentWithIcu(text) : fallback(text));
    }

    /** The number of units {@link #segment} returns; layout-time only, so the substrings are fine. */
    static int count(String text) {
        return segment(text).length;
    }

    /**
     * Joins a grapheme ending in a virama (or ZWJ) to the one after it, so a conjunct such as
     * Tamil "ஸ்ரீ" stays one unit and keeps its ligature when each unit is drawn on its own.
     * A virama before whitespace stays put rather than swallowing the space.
     */
    static String[] joinConjuncts(String[] graphemes) {
        if (graphemes.length < 2) {
            return graphemes;
        }
        String[] result = new String[graphemes.length];
        int n = 0;
        for (String grapheme : graphemes) {
            if (n > 0 && endsWithJoiner(result[n - 1]) && !grapheme.trim().isEmpty()) {
                result[n - 1] = result[n - 1] + grapheme;
            } else {
                result[n++] = grapheme;
            }
        }
        return n == result.length ? result : java.util.Arrays.copyOf(result, n);
    }

    private static boolean endsWithJoiner(String text) {
        return !text.isEmpty() && isJoiner(text.codePointBefore(text.length()));
    }

    /**
     * The viramas of the scripts the reference names plus ZWJ (GraphemeSegmenter.kt:29-33). Not
     * every combining signum is listed — only the marks whose follower must be drawn with it.
     */
    private static boolean isJoiner(int codePoint) {
        switch (codePoint) {
            case 0x094D: case 0x09CD: case 0x0A4D: case 0x0ACD: case 0x0B4D: case 0x0BCD:
            case 0x0C4D: case 0x0CCD: case 0x0D4D: case 0x0DCA: case 0x1039: case 0x17D2:
            case 0x200D:
                return true;
            default:
                return false;
        }
    }

    /**
     * One ICU iterator per thread, reused through {@code setText} (Phase 149 F2): a
     * {@code getCharacterInstance()} per call allocated a native-backed iterator for every word
     * of every word-synced line, hundreds of times per switch, and the measure is the only
     * caller. BreakIterator is not thread-safe, so the reuse stays thread-confined —
     * segmentation never leaves the thread that asked for it.
     */
    private static final ThreadLocal<android.icu.text.BreakIterator> ICU_ITERATOR =
            new ThreadLocal<android.icu.text.BreakIterator>() {
                @Override
                protected android.icu.text.BreakIterator initialValue() {
                    return android.icu.text.BreakIterator.getCharacterInstance();
                }
            };

    /**
     * The platform's character iterator. Android's ICU breaks on the extended grapheme cluster
     * rules — combining marks, ZWJ sequences and regional-indicator pairs stay one unit — which
     * is everything the fallback below approximates by hand.
     */
    private static String[] segmentWithIcu(String text) {
        android.icu.text.BreakIterator iterator = ICU_ITERATOR.get();
        iterator.setText(text);
        java.util.ArrayList<String> result = new java.util.ArrayList<>();
        int start = iterator.first();
        int end = iterator.next();
        while (end != android.icu.text.BreakIterator.DONE) {
            result.add(text.substring(start, end));
            start = end;
            end = iterator.next();
        }
        return result.toArray(new String[0]);
    }

    /**
     * The pre-24 path, the reference's fallback (GraphemeSegmenter.kt:48-71): a grapheme is one
     * code point plus whatever joins it — combining marks, variation selectors, emoji modifiers,
     * a ZWJ on either side, or the second half of a regional-indicator pair.
     */
    private static String[] fallback(String text) {
        java.util.ArrayList<String> result = new java.util.ArrayList<>();
        int start = 0;
        int index = 0;
        int regionalCount = 0;
        while (index < text.length()) {
            int codePoint = text.codePointAt(index);
            int width = Character.charCount(codePoint);
            boolean joinsPrevious = index > start && (
                    isCombining(codePoint) || isVariationSelector(codePoint) || isEmojiModifier(codePoint)
                            || codePoint == 0x20E3 || text.codePointBefore(index) == 0x200D
                            || codePoint == 0x200D
                            || (isRegionalIndicator(codePoint) && regionalCount % 2 == 1));
            if (!joinsPrevious && index > start) {
                result.add(text.substring(start, index));
                start = index;
                regionalCount = 0;
            }
            if (isRegionalIndicator(codePoint)) {
                regionalCount++;
            } else if (codePoint != 0x200D) {
                regionalCount = 0;
            }
            index += width;
        }
        result.add(text.substring(start));
        return result.toArray(new String[0]);
    }

    private static boolean isCombining(int codePoint) {
        switch (Character.getType(codePoint)) {
            case Character.NON_SPACING_MARK:
            case Character.COMBINING_SPACING_MARK:
            case Character.ENCLOSING_MARK:
                return true;
            default:
                return false;
        }
    }

    private static boolean isVariationSelector(int codePoint) {
        return (codePoint >= 0xFE00 && codePoint <= 0xFE0F)
                || (codePoint >= 0xE0100 && codePoint <= 0xE01EF);
    }

    private static boolean isEmojiModifier(int codePoint) {
        return codePoint >= 0x1F3FB && codePoint <= 0x1F3FF;
    }

    private static boolean isRegionalIndicator(int codePoint) {
        return codePoint >= 0x1F1E6 && codePoint <= 0x1F1FF;
    }
}
