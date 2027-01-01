package crescendo.player.translation;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import crescendo.player.LyricsDocument;

/**
 * The human translation pass, ported from the reference's HumanTranslation.kt with its
 * {@code PageAlignment} and the page-line cleaner the romanization object carries there.
 *
 * <p>A Genius translation page is matched onto the document's lines in order: the pages are first
 * lined up with each other by length ({@link PageAlignment}, a monotonic DP over merges, splits
 * and skips), then the paired original lines are matched to the document's lines by
 * {@link SequenceMatcher#ratio} on NFKC+lowercase+alnum keys. Weak or ambiguous matches leave the
 * machine line alone; a "translation" identical to the original is dropped.
 */
public final class HumanTranslation {

    private static final double MIN_SCORE = 0.85;

    private HumanTranslation() {
    }

    /**
     * The human rows for the document, by line index: the translation where a Genius line matched,
     * null where it did not (the machine fill, or nothing, stays).
     */
    public static String[] align(LyricsDocument document, GeniusTranslationPair pair) {
        int lineCount = document.lines.size();
        String[] out = new String[lineCount];
        if (pair.originals.isEmpty() || pair.originals.size() != pair.translations.size()) {
            return out;
        }
        // Only the lead lines are matched; background vocals ride their lead's match, like the
        // reference's filter on address.backgroundIndex.
        List<Integer> indexes = new ArrayList<>();
        List<String> texts = new ArrayList<>();
        Set<Integer> leadsWithBackground = new HashSet<>();
        for (LyricsDocument.LyricsLine line : document.lines) {
            if (line.isBackground && line.parentIndex() >= 0) {
                leadsWithBackground.add(line.parentIndex());
            }
        }
        for (int i = 0; i < lineCount; i++) {
            LyricsDocument.LyricsLine line = document.lines.get(i);
            if (line.isBackground || !TranslationEngine.isContent(line.displayText())) {
                continue;
            }
            indexes.add(i);
            texts.add(line.displayText());
        }
        if (indexes.isEmpty()) {
            return out;
        }
        int n = indexes.size();
        String[] ourKeys = new String[n];
        String[] ourTexts = new String[n];
        for (int i = 0; i < n; i++) {
            ourKeys[i] = key(texts.get(i));
            ourTexts[i] = texts.get(i);
        }
        int m = pair.originals.size();
        String[] theirKeys = new String[m];
        String[] theirBare = new String[m];
        for (int j = 0; j < m; j++) {
            theirKeys[j] = key(pair.originals.get(j));
            theirBare[j] = key(pair.originals.get(j).replaceAll("\\([^()]*\\)", " ")
                    .replaceAll("\\[[^\\[\\]]*]", " "));
        }
        String[] matched = alignCore(ourKeys, ourTexts, theirKeys, theirBare,
                pair.translations.toArray(new String[0]), leadsWithBackground);
        for (int i = 0; i < n; i++) {
            if (matched[i] != null) {
                out[indexes.get(i)] = matched[i];
            }
        }
        return out;
    }

    /**
     * The monotonic matcher: one of our lines may take one of theirs or none of theirs, weak
     * pairings are dropped rather than forced, and a repeated chorus reuses an exact original
     * only when every occurrence on the page has the same translation — different human readings
     * stay ambiguous.
     *
     * @param ourTexts   the document lines, for the identical-translation drop
     * @param leadsBackground whether this our line leads background vocals, whose page line then
     *                      matches (and translates) with its bracketed parts stripped
     */
    static String[] alignCore(String[] ourKeys, String[] ourTexts, String[] theirKeys,
                              String[] theirBare, String[] translations, Set<Integer> leadsBackground) {
        int n = ourKeys.length;
        int m = theirKeys.length;
        String[] out = new String[n];
        if (n == 0 || m == 0) {
            return out;
        }
        double[][] score = new double[n + 1][m + 1];
        int[][] move = new int[n + 1][m + 1];
        for (int i = 1; i <= n; i++) {
            for (int j = 1; j <= m; j++) {
                double dropOurs = score[i - 1][j];
                double dropTheirs = score[i][j - 1];
                double best = Math.max(dropOurs, dropTheirs);
                int step = dropOurs >= dropTheirs ? 2 : 3;
                String a = ourKeys[i - 1];
                String b = leadsBackground.contains(i - 1) ? theirBare[j - 1] : theirKeys[j - 1];
                double similarity = a.isEmpty() || b.isEmpty() ? 0.0 : SequenceMatcher.of(a, b).ratio();
                if (similarity >= MIN_SCORE) {
                    double take = score[i - 1][j - 1] + similarity - MIN_SCORE + 0.01;
                    if (take > best) {
                        best = take;
                        step = 1;
                    }
                }
                score[i][j] = best;
                move[i][j] = step;
            }
        }
        int i = n;
        int j = m;
        while (i > 0 && j > 0) {
            switch (move[i][j]) {
                case 1:
                    out[i - 1] = translated(translations[j - 1], leadsBackground.contains(i - 1));
                    i--;
                    j--;
                    break;
                case 2:
                    i--;
                    break;
                default:
                    j--;
                    break;
            }
        }
        // A collapsed repeated chorus may reuse an exact original only when every occurrence on
        // the page has the same translation; a mixed song's page keeps the lines already in the
        // target language as they are.
        for (int k = 0; k < n; k++) {
            List<Integer> exact = new ArrayList<>();
            for (int t = 0; t < m; t++) {
                String theirs = leadsBackground.contains(k) ? theirBare[t] : theirKeys[t];
                if (!ourKeys[k].isEmpty() && ourKeys[k].equals(theirs)) {
                    exact.add(t);
                }
            }
            List<String> readings = new ArrayList<>();
            for (int t : exact) {
                String reading = translated(translations[t], leadsBackground.contains(k));
                if (reading != null) {
                    readings.add(reading);
                }
            }
            List<String> distinct = new ArrayList<>(new HashSet<>(readings));
            if (exact.size() > 1 && distinct.size() > 1) {
                out[k] = null;
            } else if (out[k] == null && distinct.size() == 1) {
                out[k] = distinct.get(0);
            }
            if (out[k] != null && TranslationEngine.sameText(out[k], ourTexts[k])) {
                out[k] = null;
            }
        }
        return out;
    }

    /** A lead's translation loses the bracketed background markers the page carries. */
    private static String translated(String text, boolean leadsBackground) {
        if (leadsBackground) {
            text = text.replaceAll("\\([^()]*\\)", " ").replaceAll("\\[[^\\[\\]]*]", " ")
                    .replaceAll("\\s+", " ").trim();
        }
        return text == null || text.trim().isEmpty() ? null : text;
    }

    /** The same words, whatever the case, spacing and punctuation. */
    private static String key(String text) {
        StringBuilder out = new StringBuilder(text.length());
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                out.append(c);
            }
        }
        return out.toString();
    }
}
