package crescendo.player.translation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Lines up a Genius page with its translation page, the way parallel texts are aligned: a
 * translation's length follows its original's, so the cheapest monotonic path through one
 * line to one, two to one (merged), one to two (split) and skipped lines, priced by how far
 * each step's lengths are from the page's own ratio, finds which lines belong together.
 * Section starts anchor it: a merge never crosses one, and two sections starting together
 * are likely the same section. Ported verbatim from HumanTranslation.kt's PageAlignment.
 */
final class PageAlignment {

    /** A lyric line, the header of its section ("verse 1"), and whether it starts the section. */
    static final class PageLine {
        final String text;
        final String header;
        final boolean startsSection;

        PageLine(String text, String header, boolean startsSection) {
            this.text = text;
            this.header = header;
            this.startsSection = startsSection;
        }
    }

    /** A page's lyric lines with their sections. */
    static List<PageLine> lines(String text) {
        List<PageLine> out = new ArrayList<>();
        String[] rawLines = text.split("\n", -1);
        String header = null;
        List<String> section = new ArrayList<>();
        for (String raw : rawLines) {
            String line = raw.trim();
            if (line.startsWith("[") && line.endsWith("]") && line.length() >= 2) {
                flush(out, section, header);
                // "[Verse 1: Hyein]" and "[Verse 1]" are the same section.
                String inner = line.substring(1, line.length() - 1);
                int colon = inner.indexOf(':');
                header = (colon >= 0 ? inner.substring(0, colon) : inner).trim().toLowerCase(Locale.ROOT);
            } else {
                section.add(raw);
            }
        }
        flush(out, section, header);
        return out;
    }

    private static void flush(List<PageLine> out, List<String> section, String header) {
        List<String> cleaned = cleanLines(String.join("\n", section));
        for (int i = 0; i < cleaned.size(); i++) {
            out.add(new PageLine(cleaned.get(i), header, i == 0));
        }
        section.clear();
    }

    /**
     * The steps of the cheapest alignment, in order, each as {@code {oursFrom, oursTo,
     * theirsFrom, theirsTo}}.
     */
    static List<int[]> align(List<PageLine> ours, List<PageLine> theirs) {
        List<int[]> result = new ArrayList<>();
        int n = ours.size();
        int m = theirs.size();
        if (n == 0 || m == 0) {
            return result;
        }
        long ourSize = 0;
        long theirSize = 0;
        for (PageLine line : theirs) {
            theirSize += size(line.text);
        }
        for (PageLine line : ours) {
            ourSize += size(line.text);
        }
        double ratio = theirSize / (double) Math.max(1, ourSize);
        double[][] cost = new double[n + 1][m + 1];
        int[][] step = new int[n + 1][m + 1];
        for (double[] row : cost) {
            Arrays.fill(row, Double.POSITIVE_INFINITY);
        }
        cost[0][0] = 0.0;
        for (int i = 0; i <= n; i++) {
            for (int j = 0; j <= m; j++) {
                if (cost[i][j] == Double.POSITIVE_INFINITY) {
                    continue;
                }
                if (i < n && j < m) {
                    relax(cost, step, i, j, 1, 1,
                            length(size(ours.get(i).text), size(theirs.get(j).text), ratio) + anchor(ours, theirs, i, j));
                }
                if (i + 1 < n && j < m && !ours.get(i + 1).startsSection) {
                    relax(cost, step, i, j, 2, 1, MERGE + length(
                            size(ours.get(i).text) + size(ours.get(i + 1).text),
                            size(theirs.get(j).text), ratio) + anchor(ours, theirs, i, j));
                }
                if (i < n && j + 1 < m && !theirs.get(j + 1).startsSection) {
                    relax(cost, step, i, j, 1, 2, MERGE + length(
                            size(ours.get(i).text),
                            size(theirs.get(j).text) + size(theirs.get(j + 1).text), ratio) + anchor(ours, theirs, i, j));
                }
                if (i < n) {
                    relax(cost, step, i, j, 1, 0, SKIP);
                }
                if (j < m) {
                    relax(cost, step, i, j, 0, 1, SKIP);
                }
            }
        }
        int i = n;
        int j = m;
        while (i > 0 || j > 0) {
            int di = step[i][j] / 4;
            int dj = step[i][j] % 4;
            result.add(new int[]{i - di, i, j - dj, j});
            i -= di;
            j -= dj;
        }
        java.util.Collections.reverse(result);
        return result;
    }

    private static void relax(double[][] cost, int[][] step, int i, int j, int di, int dj, double price) {
        double total = cost[i][j] + price;
        if (total < cost[i + di][j + dj]) {
            cost[i + di][j + dj] = total;
            step[i + di][j + dj] = di * 4 + dj;
        }
    }

    /** How much a line says: a CJK character carries about two Latin letters' worth. */
    private static int size(String text) {
        int total = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c)) {
                continue;
            }
            total += c >= 0x2E80 ? 2 : 1;
        }
        return Math.max(1, total);
    }

    private static double length(int original, int translated, double ratio) {
        double l = Math.log((translated + 4.0) / (original * ratio + 4.0));
        return l * l * 6;
    }

    private static double anchor(List<PageLine> ours, List<PageLine> theirs, int i, int j) {
        PageLine a = ours.get(i);
        PageLine b = theirs.get(j);
        if (a.startsSection && b.startsSection) {
            // Null-safe like the reference's `==`: a page that opens without a section header
            // carries a null header on its first line, and this used to throw there.
            return java.util.Objects.equals(a.header, b.header) ? -1.5 : -0.5;
        }
        return a.startsSection != b.startsSection ? 0.8 : 0.0;
    }

    private static final double MERGE = 2.2;
    private static final double SKIP = 4.5;

// --- Page cleaning ------------------------------------------------------------------------

/** Lyric lines only: no [Verse 1] headers, blanks, "(x2)" notes or page boilerplate. */
static List<String> cleanLines(String text) {
    List<String> out = new ArrayList<>();
    for (String raw : text.split("\n", -1)) {
        String line = raw.trim();
        String stripped = line.replaceAll("<[^>]+>", "");
        if (out.isEmpty() && stripped.matches("(?i)^\\s*songtekst\\s+van\\b.*")) {
            continue;
        }
        if (line.isEmpty() || line.startsWith("[") || isAnnotation(line)) {
            continue;
        }
        if (line.matches("(?i)\\d+\\s*(embed|contributors?).*")) {
            continue;
        }
        String kept = line.replaceAll("(?i)\\d*embed$", "").trim();
        if (!kept.isEmpty()) {
            out.add(kept);
        }
    }
    return out;
}

/** A bracketed run on its own, short enough to be a note ("(x2)", "(Ooh)") rather than a lyric. */
private static boolean isAnnotation(String line) {
    return isWrapped(line) && line.trim().length() <= 12;
}

/** Is the whole line one bracketed run? */
private static boolean isWrapped(String line) {
    String l = line.trim();
    if (!l.startsWith("(")) {
        return false;
    }
    int depth = 0;
    for (int i = 0; i < l.length(); i++) {
        char ch = l.charAt(i);
        if (ch == '(') {
            depth++;
        } else if (ch == ')') {
            depth--;
            if (depth == 0) {
                return i == l.length() - 1;
            }
        }
    }
    return false;
}
}
