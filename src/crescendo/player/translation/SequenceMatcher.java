package crescendo.player.translation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A port of CPython's {@code difflib.SequenceMatcher} as the Genius blend uses it: always with no
 * junk function and {@code autojunk=false}, so no element is ever treated as junk or as popular.
 * Its matching blocks and ratios are the ones Python returns for the same input, which is what
 * the blend's tuned thresholds (the 0.85 line-match floor in HumanTranslation) were measured
 * against.
 *
 * <p>Sequences are compared as int arrays; {@link #of(CharSequence, CharSequence)} turns strings
 * into them per UTF-16 unit, like the rest of the aligner.
 */
public final class SequenceMatcher {

    /** One matched run: {@code a} elements {@code [a, a+size)} equal {@code b} elements {@code [b, b+size)}. */
    public static final class Block {
        public final int a;
        public final int b;
        public final int size;

        Block(int a, int b, int size) {
            this.a = a;
            this.b = b;
            this.size = size;
        }
    }

    private final int[] a;
    private final int[] b;
    /** Every position of each element in {@code b}, ascending (difflib's b2j). */
    private final Map<Integer, int[]> b2j = new HashMap<>();

    private List<Block> blocks;

    private SequenceMatcher(int[] a, int[] b) {
        this.a = a;
        this.b = b;
        Map<Integer, List<Integer>> lists = new HashMap<>();
        for (int j = 0; j < b.length; j++) {
            List<Integer> positions = lists.get(b[j]);
            if (positions == null) {
                positions = new ArrayList<>();
                lists.put(b[j], positions);
            }
            positions.add(j);
        }
        for (Map.Entry<Integer, List<Integer>> entry : lists.entrySet()) {
            int[] positions = new int[entry.getValue().size()];
            for (int i = 0; i < positions.length; i++) {
                positions[i] = entry.getValue().get(i);
            }
            b2j.put(entry.getKey(), positions);
        }
    }

    /** The longest block matching inside these ranges. With nothing junk, difflib's extension
     *  loops cannot grow a longest match, so they are omitted. */
    public Block findLongestMatch(int alo, int ahi, int blo, int bhi) {
        int besti = alo;
        int bestj = blo;
        int bestsize = 0;
        // j2len[j + 1] is the length of the match ending at a[i - 1] and b[j], for the previous i.
        int[] j2len = new int[b.length + 1];
        int[] newj2len = new int[b.length + 1];
        int[] touched = new int[0];
        for (int i = alo; i < ahi; i++) {
            int[] js = b2j.get(a[i]);
            int[] nowTouched = new int[js == null ? 0 : js.length];
            int n = 0;
            if (js != null) {
                for (int j : js) {
                    if (j < blo) {
                        continue;
                    }
                    if (j >= bhi) {
                        break;
                    }
                    int k = j2len[j] + 1;
                    newj2len[j + 1] = k;
                    nowTouched[n++] = j + 1;
                    if (k > bestsize) {
                        besti = i - k + 1;
                        bestj = j - k + 1;
                        bestsize = k;
                    }
                }
            }
            for (int t : touched) {
                j2len[t] = 0;
            }
            int[] swap = j2len;
            j2len = newj2len;
            newj2len = swap;
            touched = Arrays.copyOf(nowTouched, n);
        }
        return new Block(besti, bestj, bestsize);
    }

    /** The matching blocks, largest-structure first then ordered by position, with the sentinel terminator. */
    public List<Block> matchingBlocks() {
        if (blocks != null) {
            return blocks;
        }
        List<int[]> queue = new ArrayList<>();
        queue.add(new int[]{0, a.length, 0, b.length});
        List<Block> found = new ArrayList<>();
        while (!queue.isEmpty()) {
            int[] range = queue.remove(queue.size() - 1);
            int alo = range[0], ahi = range[1], blo = range[2], bhi = range[3];
            Block x = findLongestMatch(alo, ahi, blo, bhi);
            if (x.size > 0) {
                found.add(x);
                if (alo < x.a && blo < x.b) {
                    queue.add(new int[]{alo, x.a, blo, x.b});
                }
                if (x.a + x.size < ahi && x.b + x.size < bhi) {
                    queue.add(new int[]{x.a + x.size, ahi, x.b + x.size, bhi});
                }
            }
        }
        found.sort((p, q) -> {
            if (p.a != q.a) {
                return Integer.compare(p.a, q.a);
            }
            if (p.b != q.b) {
                return Integer.compare(p.b, q.b);
            }
            return Integer.compare(p.size, q.size);
        });
        int i1 = 0, j1 = 0, k1 = 0;
        List<Block> out = new ArrayList<>();
        for (Block block : found) {
            if (i1 + k1 == block.a && j1 + k1 == block.b) {
                k1 += block.size;
            } else {
                if (k1 > 0) {
                    out.add(new Block(i1, j1, k1));
                }
                i1 = block.a;
                j1 = block.b;
                k1 = block.size;
            }
        }
        if (k1 > 0) {
            out.add(new Block(i1, j1, k1));
        }
        out.add(new Block(a.length, b.length, 0));
        blocks = out;
        return out;
    }

    /** A similarity in [0, 1]: twice the matched elements over both lengths together. */
    public double ratio() {
        int matches = 0;
        for (Block block : matchingBlocks()) {
            matches += block.size;
        }
        return ratioOf(matches);
    }

    /** An upper bound on {@link #ratio()} from the shared multiset alone, without alignment. */
    public double quickRatio() {
        Map<Integer, Integer> full = new HashMap<>();
        for (int elt : b) {
            Integer count = full.get(elt);
            full.put(elt, count == null ? 1 : count + 1);
        }
        Map<Integer, Integer> avail = new HashMap<>();
        int matches = 0;
        for (int elt : a) {
            Integer numb = avail.containsKey(elt) ? avail.get(elt) : full.get(elt);
            int value = numb == null ? 0 : numb;
            avail.put(elt, value - 1);
            if (value > 0) {
                matches++;
            }
        }
        return ratioOf(matches);
    }

    private double ratioOf(int matches) {
        int length = a.length + b.length;
        return length > 0 ? 2.0 * matches / length : 1.0;
    }

    public static SequenceMatcher of(CharSequence a, CharSequence b) {
        int[] left = new int[a.length()];
        for (int i = 0; i < left.length; i++) {
            left[i] = a.charAt(i);
        }
        int[] right = new int[b.length()];
        for (int i = 0; i < right.length; i++) {
            right[i] = b.charAt(i);
        }
        return new SequenceMatcher(left, right);
    }
}
