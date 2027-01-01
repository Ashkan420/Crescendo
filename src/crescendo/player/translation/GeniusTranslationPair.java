package crescendo.player.translation;

import java.util.ArrayList;
import java.util.List;

/**
 * The lines of a Genius song page and of its translation page, paired up ({@code PageAlignment}):
 * translators merge two sung lines into one, split one into two, and lay out sections their own
 * way, so the pages are lined up by length rather than by count. Two lines sharing one translated
 * line both get it; one line split in two gets both, joined.
 */
public final class GeniusTranslationPair {
    public final List<String> originals;
    public final List<String> translations;
    public final String sourceLanguage;

    GeniusTranslationPair(List<String> originals, List<String> translations, String sourceLanguage) {
        this.originals = originals;
        this.translations = translations;
        this.sourceLanguage = sourceLanguage;
    }

    /** The paired lines of the two page texts, or null when nothing pairs. */
    public static GeniusTranslationPair fromText(String original, String translation, String sourceLanguage) {
        List<PageAlignment.PageLine> ourLines = PageAlignment.lines(original);
        List<PageAlignment.PageLine> theirLines = PageAlignment.lines(translation);
        List<int[]> steps = PageAlignment.align(ourLines, theirLines);
        List<String> ours = new ArrayList<>();
        List<String> theirs = new ArrayList<>();
        for (int[] step : steps) {
            if (step[0] == step[1] || step[2] == step[3]) {
                continue;
            }
            StringBuilder joined = new StringBuilder();
            for (int j = step[2]; j < step[3]; j++) {
                if (joined.length() > 0) {
                    joined.append(' ');
                }
                joined.append(theirLines.get(j).text);
            }
            String text = joined.toString();
            for (int i = step[0]; i < step[1]; i++) {
                ours.add(ourLines.get(i).text);
                theirs.add(text);
            }
        }
        if (ours.isEmpty()) {
            return null;
        }
        String language = sourceLanguage == null || sourceLanguage.trim().isEmpty()
                ? null : sourceLanguage.trim().toLowerCase(java.util.Locale.ROOT);
        return new GeniusTranslationPair(ours, theirs, language);
    }
}
