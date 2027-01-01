package crescendo.player;

import android.text.TextUtils;

import crescendo.player.LyricsDocument.LyricsWord;

import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns a provider's payload into a {@link LyricsDocument}.
 *
 * <p>TTML is the shape everything converges on: the Spicy API's syllable JSON is converted to
 * TTML text and parsed by the same reader, so word timing, background vocals, duets,
 * romanization and translation have exactly one implementation.
 */
public final class LyricsParser {

    private LyricsParser() {
    }

    /** True when the text looks like TTML rather than LRC or plain lyrics. */
    public static boolean looksLikeTtml(String text) {
        if (text == null) {
            return false;
        }
        String head = text.length() > 4096 ? text.substring(0, 4096) : text;
        return head.indexOf("<tt") >= 0 && head.indexOf("</tt>") > 0;
    }

    /** True when the payload is the Spicy API's JSON envelope. */
    public static boolean looksLikeSpicyJson(String text) {
        if (text == null) {
            return false;
        }
        String head = text.trim();
        return head.startsWith("{") && head.contains("\"Body\"");
    }

    /**
     * Parses a provider payload, choosing the reader by content. Returns null when the payload
     * carries nothing usable.
     */
    public static LyricsDocument parse(String text, String provider, int origin) {
        if (TextUtils.isEmpty(text)) {
            return null;
        }
        if (looksLikeSpicyJson(text)) {
            String ttml = spicyJsonToTtml(text);
            return ttml == null ? null : parseTtml(ttml, provider, origin);
        }
        if (looksLikeTtml(text)) {
            return parseTtml(text, provider, origin);
        }
        LyricsDocument lrc = parseLrc(text, provider, origin);
        return lrc != null ? lrc : parsePlain(text, provider, origin);
    }

    // ---------------------------------------------------------------------------------------
    // TTML
    // ---------------------------------------------------------------------------------------

    /**
     * Parses Apple-Music-style lyric TTML.
     *
     * <p>Rules, which follow how the web clients read these documents:
     * <ul>
     *   <li>Names are matched as written, prefix included ({@code ttm:role}, {@code xml:id}).</li>
     *   <li>An element with no attributes and no child elements counts as plain text, so an
     *       attribute-less {@code <span>} is not a syllable, only part of the line's text.</li>
     *   <li>A syllable is one timed {@code <span>}, whole: its text is never split.</li>
     *   <li>A syllable joins the next one when its closing tag touches the next vocal span's
     *       opening tag, neither side has whitespace there, and it does not end in a comma.</li>
     * </ul>
     */
    public static LyricsDocument parseTtml(String xml, String provider, int origin) {
        Element root;
        try {
            root = readTree(xml);
        } catch (Throwable e) {
            return null;
        }
        if (root == null || !"tt".equals(root.name)) {
            return null;
        }
        Element body = root.child("body");
        if (body == null) {
            return null;
        }
        List<Element> divs = divsOf(body);
        if (divs.isEmpty()) {
            return null;
        }

        String timing = root.attr("itunes:timing");
        String type;
        if (timing == null) {
            type = inferType(divs);
        } else {
            String lower = timing.toLowerCase(Locale.ROOT);
            if ("none".equals(lower) || "static".equals(lower)) {
                type = LyricsDocument.PLAIN;
            } else if ("word".equals(lower) || "syllable".equals(lower)) {
                type = LyricsDocument.SYLLABLE;
            } else if ("line".equals(lower)) {
                type = LyricsDocument.LINE;
            } else {
                return null;
            }
        }

        Element metadata = root.child("head") == null ? null : root.child("head").child("metadata");
        List<String> songwriters = songwriters(metadata);
        Map<String, TransliterationLine> transliterations = transliterations(metadata);
        java.util.HashSet<String> oppositeAgents = new java.util.HashSet<>();
        if (metadata != null) {
            for (Element agent : metadata.children("ttm:agent")) {
                if (!agent.isPlain()) {
                    String id = agent.attr("xml:id");
                    if ("v2".equals(id) || "v2000".equals(id)) {
                        oppositeAgents.add(id);
                    }
                }
            }
        }

        LyricsDocument.Builder builder = new LyricsDocument.Builder();
        if (LyricsDocument.PLAIN.equals(type)) {
            staticLines(divs, builder);
        } else if (LyricsDocument.LINE.equals(type)) {
            lineSyncedLines(divs, transliterations, builder);
        } else {
            syllableLines(divs, body, transliterations, oppositeAgents, builder);
        }
        if (builder.isEmpty()) {
            return null;
        }
        LyricsDocument.Attribution attribution = new LyricsDocument.Attribution(
                provider, null, null, null, null, null, songwriters);
        return builder.build(type, provider, origin, attribution, false);
    }

    /** Divs, tolerating documents that hang {@code <p>} straight off {@code <body>}. */
    private static List<Element> divsOf(Element body) {
        ArrayList<Element> divs = new ArrayList<>();
        for (Element div : body.children("div")) {
            if (!div.isPlain()) {
                divs.add(div);
            }
        }
        if (!divs.isEmpty()) {
            return divs;
        }
        List<Element> ps = body.children("p");
        if (ps.isEmpty()) {
            return divs;
        }
        Element wrapper = new Element("div", Collections.<String, String>emptyMap());
        wrapper.children.addAll(ps);
        divs.add(wrapper);
        return divs;
    }

    private static String inferType(List<Element> divs) {
        boolean sawTiming = false;
        for (Element div : divs) {
            for (Element p : div.children("p")) {
                if (p.isPlain()) {
                    continue;
                }
                int timed = 0;
                for (Element span : p.children("span")) {
                    if (isVocalSpan(span) && !TextUtils.isEmpty(span.attr("begin"))) {
                        timed++;
                    }
                }
                if (timed > 1) {
                    return LyricsDocument.SYLLABLE;
                }
                if (timed == 1) {
                    sawTiming = true;
                }
                if (!TextUtils.isEmpty(p.attr("begin"))) {
                    sawTiming = true;
                }
            }
        }
        return sawTiming ? LyricsDocument.LINE : LyricsDocument.PLAIN;
    }

    private static void staticLines(List<Element> divs, LyricsDocument.Builder builder) {
        for (Element div : divs) {
            if (isInstrumentalPart(div)) {
                continue;
            }
            for (Element p : div.children("p")) {
                String text = lineText(p);
                String roman = inlineRoman(p);
                if (!hasLyricsText(text) && !hasLyricsText(roman)) {
                    continue;
                }
                ArrayList<LyricsWord> words = new ArrayList<>(1);
                words.add(new LyricsWord(display(text), 0L, 0L, false, display(roman)));
                builder.addLead(0L, 0L, display(text), words, false, null, null);
            }
        }
    }

    private static void lineSyncedLines(List<Element> divs, Map<String, TransliterationLine> transliterations,
                                        LyricsDocument.Builder builder) {
        for (Element div : divs) {
            if (isInstrumentalPart(div)) {
                continue;
            }
            for (Element p : div.children("p")) {
                ArrayList<Element> vocalSpans = new ArrayList<>();
                for (Element span : p.children("span")) {
                    if (isVocalSpan(span)) {
                        vocalSpans.add(span);
                    }
                }
                Double start = seconds(TextUtils.isEmpty(p.attr("begin"))
                        ? (vocalSpans.isEmpty() ? null : vocalSpans.get(0).attr("begin"))
                        : p.attr("begin"));
                Double end = seconds(TextUtils.isEmpty(p.attr("end"))
                        ? (vocalSpans.isEmpty() ? null : vocalSpans.get(vocalSpans.size() - 1).attr("end"))
                        : p.attr("end"));
                String text = lineText(p);
                TransliterationLine entry = translationEntry(p, transliterations);
                String roman = null;
                if (entry != null && !TextUtils.isEmpty(entry.text)) {
                    roman = entry.text;
                } else if (entry != null && !entry.spans.isEmpty()) {
                    StringBuilder sb = new StringBuilder();
                    for (TimedSpan span : entry.spans) {
                        sb.append(span.text);
                    }
                    roman = sb.toString();
                } else {
                    roman = inlineRoman(p);
                }
                roman = trimToNull(roman);
                if (!hasLyricsText(text) && !hasLyricsText(roman)) {
                    continue;
                }
                long startMs = msOr(start, 0L);
                long endMs = end == null ? startMs : msOr(end, startMs);
                boolean opposite = "true".equalsIgnoreCase(p.attr("spicy:oppositeAligned"));
                ArrayList<LyricsWord> words = new ArrayList<>(1);
                words.add(new LyricsWord(display(text), startMs, endMs, false, null));
                String translation = entry == null ? inlineTranslation(p) : entry.translation;
                builder.addLead(startMs, endMs, display(text), words, opposite,
                        roman == null ? null : display(roman), trimToNull(translation));
            }
        }
    }

    private static final class Syllable {
        final String text;
        final String roman;
        final boolean partOfWord;
        final Double start;
        final Double end;

        Syllable(String text, String roman, boolean partOfWord, Double start, Double end) {
            this.text = text;
            this.roman = roman;
            this.partOfWord = partOfWord;
            this.start = start;
            this.end = end;
        }
    }

    private static void syllableLines(List<Element> divs, Element body,
                                      Map<String, TransliterationLine> transliterations,
                                      java.util.HashSet<String> oppositeAgents,
                                      LyricsDocument.Builder builder) {
        for (Element div : divs) {
            if (isInstrumentalPart(div)) {
                continue;
            }
            for (Element p : div.children("p")) {
                if (p.isPlain()) {
                    continue;
                }
                String agent = firstNonEmpty(p.attr("ttm:agent"), div.attr("ttm:agent"), body.attr("ttm:agent"));
                String aligned = p.attr("spicy:oppositeAligned");
                boolean opposite = aligned == null
                        ? (agent != null && oppositeAgents.contains(agent))
                        : "true".equalsIgnoreCase(aligned);
                TransliterationLine lineEntry = translationEntry(p, transliterations);
                List<Element> pSpans = p.children("span");

                List<Syllable> lead = buildSyllables(p, pSpans, lineEntry == null ? null : lineEntry.spans, false);
                String leadRoman = trimToNull(inlineRoman(p));
                if (lead.isEmpty()) {
                    String fallback = trimToNull(lineText(p));
                    if (fallback != null || leadRoman != null) {
                        lead.add(new Syllable(fallback == null ? "" : fallback, leadRoman, false,
                                seconds(p.attr("begin")), seconds(p.attr("end"))));
                    }
                }
                if (lead.isEmpty()) {
                    continue;
                }

                Double leadStart = minOf(seconds(p.attr("begin")), minStart(lead));
                Double leadEnd = maxOf(seconds(p.attr("end")), maxEnd(lead));

                ArrayList<Object[]> backgrounds = new ArrayList<>();
                for (Element bgSpan : pSpans) {
                    if (!isSpanObject(bgSpan) || !"x-bg".equals(bgSpan.attr("ttm:role"))) {
                        continue;
                    }
                    List<Element> bgChildren = bgSpan.children("span");
                    ArrayList<Element> bgVocal = new ArrayList<>();
                    for (Element child : bgChildren) {
                        if (isVocalSpan(child)) {
                            bgVocal.add(child);
                        }
                    }
                    TransliterationLine bgEntry = translationEntry(bgSpan, transliterations);
                    List<Syllable> syllables = buildSyllables(bgSpan, bgChildren,
                            pickBackgroundTransliterations(bgEntry, lineEntry), true);
                    boolean hasText = false;
                    for (Syllable syllable : syllables) {
                        if (hasLyricsText(syllable.text) || hasLyricsText(syllable.roman)) {
                            hasText = true;
                            break;
                        }
                    }
                    if (!hasText) {
                        continue;
                    }
                    Double start = firstNonNull(
                            bgVocal.isEmpty() ? null : seconds(bgVocal.get(0).attr("begin")),
                            seconds(bgSpan.attr("begin")),
                            syllables.get(0).start);
                    Double end = firstNonNull(
                            bgVocal.isEmpty() ? null : seconds(bgVocal.get(bgVocal.size() - 1).attr("end")),
                            seconds(bgSpan.attr("end")),
                            syllables.get(syllables.size() - 1).end);
                    if (end != null && (leadEnd == null || end > leadEnd)) {
                        leadEnd = end;
                    }
                    if (start != null && (leadStart == null || start < leadStart)) {
                        leadStart = start;
                    }
                    backgrounds.add(new Object[]{syllables, start, end});
                }

                boolean anyText = false;
                for (Syllable syllable : lead) {
                    if (hasLyricsText(syllable.text) || hasLyricsText(syllable.roman)) {
                        anyText = true;
                        break;
                    }
                }
                if (!anyText && backgrounds.isEmpty()) {
                    continue;
                }

                long leadStartMs = msOr(leadStart, 0L);
                long leadEndMs = leadEnd == null ? leadStartMs : msOr(leadEnd, leadStartMs);
                String leadTranslation = lineEntry == null ? inlineTranslation(p) : lineEntry.translation;
                int group = builder.addLead(leadStartMs, leadEndMs, joinSyllables(lead),
                        toWords(lead, leadStartMs), opposite, leadRoman, trimToNull(leadTranslation));
                for (Object[] background : backgrounds) {
                    @SuppressWarnings("unchecked")
                    List<Syllable> syllables = (List<Syllable>) background[0];
                    Double start = (Double) background[1];
                    Double end = (Double) background[2];
                    long startMs = msOr(start, leadStartMs);
                    long endMs = end == null ? startMs : msOr(end, startMs);
                    builder.addBackground(group, startMs, endMs, joinSyllables(syllables),
                            toWords(syllables, startMs), null);
                }
            }
        }
    }

    /** Joins syllable text the way the spacing marks say it was written. */
    private static String joinSyllables(List<Syllable> syllables) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < syllables.size(); i++) {
            Syllable current = syllables.get(i);
            if (i > 0 && !syllables.get(i - 1).partOfWord) {
                sb.append(' ');
            }
            sb.append(current.text);
        }
        return sb.toString();
    }

    /**
     * The source marks a syllable that continues into the next; our words mark the one glued to
     * the previous, which is what the renderer needs to decide whether to draw a space.
     */
    private static List<LyricsDocument.LyricsWord> toWords(List<Syllable> syllables, long lineStartMs) {
        ArrayList<LyricsDocument.LyricsWord> words = new ArrayList<>(syllables.size());
        long previousEnd = lineStartMs;
        for (int i = 0; i < syllables.size(); i++) {
            Syllable syllable = syllables.get(i);
            long start = syllable.start == null ? previousEnd : Math.round(syllable.start * 1000.0);
            long end = syllable.end == null ? start : Math.round(syllable.end * 1000.0);
            previousEnd = end;
            words.add(new LyricsDocument.LyricsWord(display(syllable.text), start, end,
                    i > 0 && syllables.get(i - 1).partOfWord,
                    syllable.roman == null ? null : display(syllable.roman)));
        }
        return words;
    }

    private static List<Syllable> buildSyllables(Element parent, List<Element> siblings,
                                                 List<TimedSpan> transliterations, boolean stripParens) {
        ArrayList<Syllable> out = new ArrayList<>();
        for (int index = 0; index < siblings.size(); index++) {
            Element node = siblings.get(index);
            if (!isVocalSpan(node)) {
                continue;
            }
            String rawText = node.ownText();
            String text = clean(rawText, stripParens);
            if (text.isEmpty()) {
                continue;
            }

            // Only a following vocal span, with no text at all between the tags, continues a word.
            Element next = index + 1 < siblings.size() ? siblings.get(index + 1) : null;
            int position = parent.children.indexOf(node);
            boolean touching = !TextUtils.isEmpty(node.attr("begin"))
                    && !TextUtils.isEmpty(node.attr("end"))
                    && position >= 0 && position + 1 < parent.children.size()
                    && parent.children.get(position + 1) instanceof Element;
            boolean partOfWord = touching && isVocalSpan(next)
                    && !isSpace(next.ownText().isEmpty() ? (char) 0 : next.ownText().charAt(0))
                    && !rawText.trim().endsWith(",")
                    && !isSpace(rawText.isEmpty() ? (char) 0 : rawText.charAt(rawText.length() - 1));

            String roman = null;
            TimedSpan match = findTransliteratedText(transliterations, node.attr("begin"), node.attr("end"));
            if (match != null) {
                roman = clean(match.text, stripParens);
            }
            if (trimToNull(roman) == null) {
                // Apple writes transliterations as metadata blocks, but a syllable may also carry
                // its own x-roman child; that one wins because it belongs to this syllable alone.
                String inline = inlineRoman(node);
                if (trimToNull(inline) != null) {
                    roman = clean(inline, stripParens);
                }
            }
            out.add(new Syllable(text, trimToNull(roman), partOfWord,
                    seconds(node.attr("begin")), seconds(node.attr("end"))));
        }
        return out;
    }

    private static boolean isSpace(char c) {
        return c != 0 && Character.isWhitespace(c);
    }

    private static String clean(String value, boolean stripParens) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        if (!stripParens) {
            return trimmed;
        }
        return trimmed.replace("(", "").replace(")", "").trim();
    }

    /**
     * A line's text: its spans' text, space-joined where the spans do not carry spacing
     * themselves, so trailing whitespace inside a span is preserved exactly.
     */
    private static String lineText(Element p) {
        if (p.isPlain()) {
            return p.ownText();
        }
        ArrayList<String> texts = new ArrayList<>();
        for (Element span : p.children("span")) {
            if (span.isPlain() || isVocalSpan(span)) {
                String own = span.ownText();
                if (!own.isEmpty()) {
                    texts.add(own);
                }
            }
        }
        if (!texts.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < texts.size(); i++) {
                String current = texts.get(i);
                if (i > 0) {
                    String previous = texts.get(i - 1);
                    boolean needsSpace = !Character.isWhitespace(previous.charAt(previous.length() - 1))
                            && !Character.isWhitespace(current.charAt(0));
                    if (needsSpace) {
                        sb.append(' ');
                    }
                }
                sb.append(current);
            }
            return sb.toString();
        }
        for (Node child : p.children) {
            if (child instanceof Text) {
                return p.ownText();
            }
        }
        return null;
    }

    private static String inlineRoman(Element p) {
        for (Element span : p.children("span")) {
            if (isSpanObject(span) && "x-roman".equals(span.attr("ttm:role"))) {
                return span.ownText();
            }
        }
        return null;
    }

    /** An inline translation span, the shape some TTML writers use instead of metadata blocks. */
    private static String inlineTranslation(Element p) {
        for (Element span : p.children("span")) {
            if (isSpanObject(span) && "x-translation".equals(span.attr("ttm:role"))) {
                return span.ownText();
            }
        }
        return null;
    }

    private static boolean isInstrumentalPart(Element div) {
        String part = div.attr("itunes:songPart");
        return "Instrumental".equals(part) || "Outro".equals(part);
    }

    private static boolean isSpanObject(Element node) {
        return node != null && "span".equals(node.name) && !node.isPlain();
    }

    /** A span carrying lyrics text: anything with a {@code ttm:role} is metadata. */
    private static boolean isVocalSpan(Element node) {
        return isSpanObject(node) && node.attr("ttm:role") == null;
    }

    private static final Pattern ZERO_WIDTH = Pattern.compile("[​‎‏⁠﻿]");

    private static String stripZeroWidth(String text) {
        return text == null ? "" : ZERO_WIDTH.matcher(text).replaceAll("");
    }

    private static boolean hasLyricsText(String text) {
        return text != null && !stripZeroWidth(text).trim().isEmpty();
    }

    /** The reference strips zero-width marks when rendering; nothing else reads the word text. */
    private static String display(String text) {
        return stripZeroWidth(text).trim();
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String firstNonEmpty(String... values) {
        for (String value : values) {
            if (!TextUtils.isEmpty(value)) {
                return value;
            }
        }
        return null;
    }

    private static Double minStart(List<Syllable> syllables) {
        Double best = null;
        for (Syllable syllable : syllables) {
            if (syllable.start != null && (best == null || syllable.start < best)) {
                best = syllable.start;
            }
        }
        return best;
    }

    private static Double maxEnd(List<Syllable> syllables) {
        Double best = null;
        for (Syllable syllable : syllables) {
            if (syllable.end != null && (best == null || syllable.end > best)) {
                best = syllable.end;
            }
        }
        return best;
    }

    private static Double minOf(Double a, Double b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return Math.min(a, b);
    }

    private static Double maxOf(Double a, Double b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return Math.max(a, b);
    }

    private static Double firstNonNull(Double... values) {
        for (Double value : values) {
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static long msOr(Double value, long fallback) {
        return value == null ? fallback : Math.round(value * 1000.0);
    }

    // --- Transliterations and songwriters ----------------------------------------------------

    private static final class TimedSpan {
        final String text;
        final Double start;
        final Double end;

        TimedSpan(String text, Double start, Double end) {
            this.text = text;
            this.start = start;
            this.end = end;
        }
    }

    private static final class TransliterationLine {
        final List<TimedSpan> spans = new ArrayList<>();
        final List<TimedSpan> background = new ArrayList<>();
        String text = "";
        /** A translation of the line, from {@code <translations>} or an inline x-translation span. */
        String translation = "";
    }

    private static TransliterationLine translationEntry(Element element, Map<String, TransliterationLine> map) {
        if (map == null) {
            return null;
        }
        String key = element.attr("itunes:key");
        return key == null ? null : map.get(key);
    }

    /**
     * The song's transliterations and translations, keyed by {@code itunes:key}, so a line can pick
     * its own entry. Apple writes them as {@code <transliterations>} and {@code <translations>}
     * blocks in the document's metadata; both carry {@code <text for="L1">} entries.
     */
    private static Map<String, TransliterationLine> transliterations(Element metadata) {
        if (metadata == null) {
            return null;
        }
        LinkedHashMap<String, TransliterationLine> map = new LinkedHashMap<>();
        for (Element itm : metadata.children("iTunesMetadata")) {
            Element transliterationBlock = itm.child("transliterations");
            if (transliterationBlock != null) {
                for (Element transliteration : transliterationBlock.children("transliteration")) {
                    for (Element entry : transliteration.children("text")) {
                        String key = entry.attr("for");
                        if (key == null) {
                            continue;
                        }
                        TransliterationLine line = new TransliterationLine();
                        collectTransliterationSpans(entry.children("span"), line.spans, line.background);
                        line.text = leadText(entry).replaceAll("\\s+", " ").trim();
                        if (line.spans.isEmpty() && line.background.isEmpty() && line.text.isEmpty()) {
                            continue;
                        }
                        TransliterationLine existing = map.get(key);
                        if (existing != null) {
                            existing.spans.addAll(line.spans);
                            existing.background.addAll(line.background);
                            existing.text = joinNonEmpty(existing.text, line.text);
                        } else {
                            map.put(key, line);
                        }
                    }
                }
            }
            Element translationBlock = itm.child("translations");
            if (translationBlock == null) {
                continue;
            }
            for (Element translation : translationBlock.children("translation")) {
                for (Element entry : translation.children("text")) {
                    String key = entry.attr("for");
                    if (key == null) {
                        continue;
                    }
                    String value = leadText(entry).replaceAll("\\s+", " ").trim();
                    if (value.isEmpty()) {
                        continue;
                    }
                    TransliterationLine line = map.get(key);
                    if (line == null) {
                        line = new TransliterationLine();
                        map.put(key, line);
                    }
                    line.translation = joinNonEmpty(line.translation, value);
                }
            }
        }
        return map.isEmpty() ? null : map;
    }

    private static String joinNonEmpty(String a, String b) {
        if (a.isEmpty()) {
            return b;
        }
        if (b.isEmpty()) {
            return a;
        }
        return a + " " + b;
    }

    /** All the text under a node, the spaces between spans included, leaving out x-bg wrappers. */
    private static String leadText(Element node) {
        StringBuilder sb = new StringBuilder();
        for (Node child : node.children) {
            if (child instanceof Text) {
                sb.append(((Text) child).value);
            } else if (child instanceof Element) {
                Element element = (Element) child;
                if (!"x-bg".equals(element.attr("ttm:role"))) {
                    sb.append(leadText(element));
                }
            }
        }
        return sb.toString();
    }

    /** Timed spans are leaves; wrappers are descended into, x-bg ones into the background list. */
    private static void collectTransliterationSpans(List<Element> nodes, List<TimedSpan> out,
                                                    List<TimedSpan> background) {
        for (Element node : nodes) {
            if (!isSpanObject(node)) {
                continue;
            }
            List<Element> children = node.children("span");
            if (!children.isEmpty()) {
                collectTransliterationSpans(children,
                        "x-bg".equals(node.attr("ttm:role")) ? background : out, background);
                continue;
            }
            String begin = node.attr("begin");
            String end = node.attr("end");
            if (begin == null || end == null) {
                continue;
            }
            out.add(new TimedSpan(node.ownText(), seconds(begin), seconds(end)));
        }
    }

    /** A dedicated entry for the x-bg span, else an x-bg wrapper in the line's entry, else the lead spans. */
    private static List<TimedSpan> pickBackgroundTransliterations(TransliterationLine bgEntry,
                                                                  TransliterationLine lineEntry) {
        for (TransliterationLine entry : new TransliterationLine[]{bgEntry, lineEntry}) {
            if (entry == null) {
                continue;
            }
            if (!entry.background.isEmpty()) {
                return entry.background;
            }
            if (!entry.spans.isEmpty()) {
                return entry.spans;
            }
        }
        return null;
    }

    /** Matched by timing, written the same or within 2 ms ("10.5s" vs "00:00:10.500"). */
    private static TimedSpan findTransliteratedText(List<TimedSpan> spans, String begin, String end) {
        if (spans == null || spans.isEmpty() || begin == null || end == null) {
            return null;
        }
        Double b = seconds(begin);
        Double e = seconds(end);
        if (b == null || e == null) {
            return null;
        }
        for (TimedSpan span : spans) {
            if (span.start == null || span.end == null) {
                continue;
            }
            if (Math.abs(span.start - b) <= 0.002 && Math.abs(span.end - e) <= 0.002) {
                return span;
            }
        }
        return null;
    }

    private static List<String> songwriters(Element metadata) {
        if (metadata == null) {
            return Collections.emptyList();
        }
        List<Element> entries = metadata.children("iTunesMetadata");
        Element chosen = null;
        for (Element entry : entries) {
            if (entry.child("songwriters") != null) {
                chosen = entry;
                break;
            }
        }
        if (chosen == null && !entries.isEmpty()) {
            chosen = entries.get(0);
        }
        if (chosen == null) {
            return Collections.emptyList();
        }
        Element block = chosen.child("songwriters");
        if (block == null) {
            return Collections.emptyList();
        }
        ArrayList<String> out = new ArrayList<>();
        for (Element songwriter : block.children("songwriter")) {
            String value = songwriter.ownText().trim();
            if (!value.isEmpty()) {
                out.add(value);
            }
        }
        return out;
    }

    // --- Time ---------------------------------------------------------------------------------

    private static final Pattern OFFSET_TIME =
            Pattern.compile("^([+-]?(?:[0-9]+\\.?[0-9]*|\\.[0-9]+))(ms|h|m|s|f|t)?$");
    private static final Pattern LEADING_FLOAT =
            Pattern.compile("^\\s*[+-]?(?:[0-9]+\\.?[0-9]*|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?");

    /**
     * Clock time {@code [hh:]mm:ss[.fraction]} (a 4th part, SMPTE frames, dropped) or offset time
     * {@code 12.5s} / {@code 300ms} / {@code 2m} / {@code 1.5h}, or {@code SS.mmm}.
     */
    public static Double seconds(String value) {
        if (value == null) {
            return null;
        }
        String time = value.trim();
        if (time.isEmpty()) {
            return null;
        }
        if (time.indexOf(':') >= 0) {
            String[] parts = time.split(":");
            if (parts.length < 2 || parts.length > 4) {
                return null;
            }
            // A fourth part is SMPTE frames and is dropped - from the END. The loop used to
            // start at index 1 instead, dropping the hours and scaling the minutes as hours.
            int counted = parts.length == 4 ? parts.length - 1 : parts.length;
            double total = 0.0;
            for (int i = 0; i < counted; i++) {
                Double part = leadingFloat(parts[i]);
                if (part == null) {
                    return null;
                }
                total += part * Math.pow(60.0, counted - 1 - i);
            }
            return finite(total);
        }
        Matcher match = OFFSET_TIME.matcher(time);
        if (!match.find()) {
            return null;
        }
        Double number = leadingFloat(match.group(1));
        if (number == null) {
            return null;
        }
        String unit = match.group(2);
        if ("ms".equals(unit)) {
            return finite(number / 1000.0);
        }
        if ("h".equals(unit)) {
            return finite(number * 3600.0);
        }
        if ("m".equals(unit)) {
            return finite(number * 60.0);
        }
        if (unit == null || "s".equals(unit)) {
            return finite(number);
        }
        // Frames and ticks need a frame or tick rate, which lyric documents do not carry.
        return null;
    }

    private static Double finite(Double value) {
        return value != null && !value.isNaN() && !value.isInfinite() && value >= 0 ? value : null;
    }

    /** JavaScript {@code parseFloat}: the longest leading number, ignoring what follows. */
    private static Double leadingFloat(String s) {
        Matcher match = LEADING_FLOAT.matcher(s);
        if (!match.find()) {
            return null;
        }
        try {
            return Double.parseDouble(match.group().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // --- Minimal XML tree ---------------------------------------------------------------------

    private static class Node {
    }

    private static final class Text extends Node {
        final String value;

        Text(String value) {
            this.value = value;
        }
    }

    private static final class Element extends Node {
        final String name;
        final Map<String, String> attrs;
        final List<Node> children = new ArrayList<>();

        Element(String name, Map<String, String> attrs) {
            this.name = name;
            this.attrs = attrs;
        }

        String attr(String name) {
            return attrs.get(name);
        }

        List<Element> children(String name) {
            ArrayList<Element> out = new ArrayList<>();
            for (Node child : children) {
                if (child instanceof Element && ((Element) child).name.equals(name)) {
                    out.add((Element) child);
                }
            }
            return out;
        }

        Element child(String name) {
            for (Node child : children) {
                if (child instanceof Element && ((Element) child).name.equals(name)) {
                    return (Element) child;
                }
            }
            return null;
        }

        /** The element's own text, not its children's. */
        String ownText() {
            StringBuilder sb = new StringBuilder();
            for (Node child : children) {
                if (child instanceof Text) {
                    sb.append(((Text) child).value);
                }
            }
            return sb.toString();
        }

        /**
         * An element with no attributes and no child elements reads as plain text, which is what
         * makes an attribute-less {@code <span>} count as text rather than as a syllable.
         */
        boolean isPlain() {
            if (!attrs.isEmpty()) {
                return false;
            }
            for (Node child : children) {
                if (child instanceof Element) {
                    return false;
                }
            }
            return true;
        }
    }

    private static Element readTree(String xml) throws Exception {
        XmlPullParser parser = XmlPullParserFactory.newInstance().newPullParser();
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false);
        parser.setInput(new StringReader(xml));
        ArrayList<Element> stack = new ArrayList<>();
        Element root = null;
        int event = parser.getEventType();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                HashMap<String, String> attrs = new HashMap<>();
                for (int i = 0; i < parser.getAttributeCount(); i++) {
                    attrs.put(parser.getAttributeName(i), parser.getAttributeValue(i));
                }
                Element element = new Element(parser.getName(), attrs);
                if (stack.isEmpty()) {
                    if (root == null) {
                        root = element;
                    }
                } else {
                    stack.get(stack.size() - 1).children.add(element);
                }
                stack.add(element);
            } else if (event == XmlPullParser.END_TAG) {
                if (!stack.isEmpty()) {
                    stack.remove(stack.size() - 1);
                }
            } else if (event == XmlPullParser.TEXT) {
                String text = parser.getText();
                if (text != null && !stack.isEmpty()) {
                    stack.get(stack.size() - 1).children.add(new Text(text));
                }
            }
            event = parser.next();
        }
        return root;
    }

    // ---------------------------------------------------------------------------------------
    // LRC and enhanced LRC
    // ---------------------------------------------------------------------------------------

    private static final Pattern LRC_LINE = Pattern.compile("^((?:\\[\\d{1,3}:\\d{1,2}(?:[.:]\\d{1,3})?])+)(.*)$");
    private static final Pattern LRC_STAMP = Pattern.compile("\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?]");
    /** Inline word marks, as {@code <mm:ss.xx>} or a bare {@code [mm:ss.xx]} inside the text. */
    private static final Pattern LRC_WORD_ANGLE = Pattern.compile("<(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?>");
    private static final Pattern LRC_WORD_SQUARE = Pattern.compile("\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?]");
    private static final Pattern LRC_OFFSET = Pattern.compile("^\\[offset:\\s*([+-]?\\d+)\\s*]", Pattern.CASE_INSENSITIVE);
    private static final Pattern LRC_META = Pattern.compile("^\\[[a-zA-Z#][^\\]]*:.*]$");

    /**
     * Parses LRC, enhanced LRC (inline word marks) or plain text. Word marks keep their timing:
     * a line with marks becomes a {@code SYLLABLE} line, a line with only a start becomes
     * {@code LINE}.
     */
    public static LyricsDocument parseLrc(String text, String provider, int origin) {
        if (TextUtils.isEmpty(text)) {
            return null;
        }
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        String[] rows = normalized.split("\n");

        long offsetMs = 0L;
        LyricsDocument.Builder builder = new LyricsDocument.Builder();
        boolean anyWordTiming = false;
        int group = 0;

        for (String row : rows) {
            String line = row.trim();
            if (line.isEmpty()) {
                continue;
            }
            Matcher off = LRC_OFFSET.matcher(line);
            if (off.find()) {
                try {
                    offsetMs = Long.parseLong(off.group(1));
                } catch (NumberFormatException ignored) {
                }
                continue;
            }
            Matcher head = LRC_LINE.matcher(line);
            if (!head.matches()) {
                continue;
            }
            String stamps = head.group(1);
            String body = head.group(2);

            ArrayList<LyricsDocument.LyricsWord> words = new ArrayList<>();
            String content = extractWordMarks(body, words, offsetMs);
            if (!words.isEmpty()) {
                anyWordTiming = true;
            }

            ArrayList<Long> times = new ArrayList<>();
            Matcher stamp = LRC_STAMP.matcher(stamps);
            while (stamp.find()) {
                times.add(Math.max(0, toMillis(stamp.group(1), stamp.group(2), stamp.group(3)) - offsetMs));
            }
            if (times.isEmpty()) {
                continue;
            }
            for (long time : times) {
                if (words.isEmpty()) {
                    if (content.isEmpty()) {
                        continue;
                    }
                    ArrayList<LyricsDocument.LyricsWord> single = new ArrayList<>(1);
                    single.add(new LyricsDocument.LyricsWord(content, time, time, false, null));
                    builder.addLead(time, time, content, single, false, null, null);
                } else {
                    builder.addLead(time, 0L, content, reanchor(words, time), false, null, null);
                }
                group++;
            }
        }

        if (!builder.isEmpty()) {
            LyricsDocument document = builder.build(anyWordTiming ? LyricsDocument.SYLLABLE : LyricsDocument.LINE,
                    provider, origin, new LyricsDocument.Attribution(provider, null, null, null, null, null, null), false);
            return fillLineEnds(document);
        }
        return parsePlain(text, provider, origin);
    }

    /**
     * Reads inline word marks out of the line body. Both {@code <mm:ss.xx>} and bare
     * {@code [mm:ss.xx]} forms are accepted; anything before the first mark is a leading word
     * that starts with the line.
     */
    private static String extractWordMarks(String body, List<LyricsDocument.LyricsWord> out, long offsetMs) {
        if (body.isEmpty()) {
            return "";
        }
        Matcher marker = LRC_WORD_ANGLE.matcher(body);
        boolean angle = marker.find();
        if (!angle) {
            marker = LRC_WORD_SQUARE.matcher(body);
            if (!marker.find()) {
                return body.trim();
            }
        }
        ArrayList<Long> marks = new ArrayList<>();
        ArrayList<Integer> starts = new ArrayList<>();
        ArrayList<Integer> ends = new ArrayList<>();
        do {
            marks.add(Math.max(0, toMillis(marker.group(1), marker.group(2), marker.group(3)) - offsetMs));
            starts.add(marker.start());
            ends.add(marker.end());
        } while (marker.find());

        String lead = body.substring(0, starts.get(0)).trim();
        if (!lead.isEmpty()) {
            out.add(new LyricsDocument.LyricsWord(lead, marks.get(0), marks.get(0), false, null));
        }
        for (int i = 0; i < marks.size(); i++) {
            int textStart = ends.get(i);
            int textEnd = i + 1 < starts.size() ? starts.get(i + 1) : body.length();
            String raw = body.substring(textStart, textEnd);
            boolean glue = !raw.isEmpty() && Character.isWhitespace(raw.charAt(0)) == false && i > 0;
            String word = raw.trim();
            if (!word.isEmpty()) {
                out.add(new LyricsDocument.LyricsWord(word, marks.get(i),
                        i + 1 < marks.size() ? marks.get(i + 1) : marks.get(i), glue, null));
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < out.size(); i++) {
            if (i > 0 && !out.get(i).glueToPrevious) {
                sb.append(' ');
            }
            sb.append(out.get(i).text);
        }
        return sb.toString();
    }

    /** Words whose end came from the next word's start need the last one closed at the line end. */
    private static List<LyricsDocument.LyricsWord> reanchor(List<LyricsDocument.LyricsWord> words, long lineStart) {
        ArrayList<LyricsDocument.LyricsWord> out = new ArrayList<>(words.size());
        for (int i = 0; i < words.size(); i++) {
            LyricsDocument.LyricsWord word = words.get(i);
            long start = word.startMs <= 0L ? lineStart : word.startMs;
            long end = word.endMs <= start ? start : word.endMs;
            out.add(new LyricsDocument.LyricsWord(word.text, start, end, word.glueToPrevious, word.romanization));
        }
        return out;
    }

    private static long toMillis(String min, String sec, String frac) {
        long ms = Long.parseLong(min) * 60_000L + Long.parseLong(sec) * 1000L;
        if (frac != null) {
            int f = Integer.parseInt(frac);
            if (frac.length() == 1) {
                ms += f * 100L;
            } else if (frac.length() == 2) {
                ms += f * 10L;
            } else {
                ms += f;
            }
        }
        return ms;
    }

    // ---------------------------------------------------------------------------------------
    // Plain text
    // ---------------------------------------------------------------------------------------

    public static LyricsDocument parsePlain(String text, String provider, int origin) {
        if (TextUtils.isEmpty(text)) {
            return null;
        }
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        String[] rows = normalized.split("\n");
        LyricsDocument.Builder builder = new LyricsDocument.Builder();
        for (String row : rows) {
            String line = row.trim();
            if (line.isEmpty() || LRC_META.matcher(line).matches()) {
                continue;
            }
            ArrayList<LyricsDocument.LyricsWord> words = new ArrayList<>(1);
            words.add(new LyricsDocument.LyricsWord(line, 0L, 0L, false, null));
            builder.addLead(0L, 0L, line, words, false, null, null);
        }
        if (builder.isEmpty()) {
            return null;
        }
        return builder.build(LyricsDocument.PLAIN, provider, origin,
                new LyricsDocument.Attribution(provider, null, null, null, null, null, null), false);
    }

    // ---------------------------------------------------------------------------------------
    // Spicy JSON
    // ---------------------------------------------------------------------------------------

    /**
     * Converts the Spicy API's answer into TTML so that one reader handles every provider.
     *
     * <p>Ported from {@code SpicyLyricsTtmlConverter} in SpicyLyricsProvider.kt (:255), because the
     * shape is not what it looks like: an item's timing and syllables live inside
     * {@code Lead}, which is an object with {@code StartTime}, {@code EndTime} and a
     * {@code Syllables} array - not an array itself. Reading {@code Lead} as an array (what this
     * converter did first) produced lines with no words, so a word-synced upload arrived as line
     * timing, and an upload with no {@code Lines} at all arrived as "no usable lyrics".
     *
     * <p>{@code Background} is an array of groups, each with its own {@code Syllables}; every group
     * becomes one {@code x-bg} span. A {@code Type: Interlude} item is dropped, as the reference
     * drops it; the renderer's own dot envelope covers the break. {@code IsPartOfWord} on a syllable
     * says that it joins the *next* one, which TTML spells as a space before that next span.
     */
    public static String spicyJsonToTtml(String json) {
        JSONObject root;
        try {
            root = new JSONObject(json);
        } catch (Throwable e) {
            return null;
        }
        JSONObject body = root.optJSONObject("Body");
        if (body == null) {
            return null;
        }
        JSONArray content = body.optJSONArray("Content");

        String defaultAgent = null;
        boolean wordTimed = false;
        if (content != null) {
            for (int i = 0; i < content.length(); i++) {
                JSONObject item = content.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                JSONObject lead = item.optJSONObject("Lead");
                if (lead != null) {
                    wordTimed = true;
                }
                if (defaultAgent == null) {
                    defaultAgent = spicyString(item, "Agent");
                    if (defaultAgent == null && lead != null) {
                        defaultAgent = spicyString(lead, "Agent");
                    }
                }
            }
        }

        StringBuilder sb = new StringBuilder(8192);
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>");
        sb.append("<tt xmlns=\"http://www.w3.org/ns/ttml\" ");
        sb.append("xmlns:ttm=\"http://www.w3.org/ns/ttml#metadata\" ");
        sb.append("xmlns:itunes=\"http://music.apple.com/lyric-ttml-internal\" ");
        sb.append("xmlns:spicy=\"https://spicylyrics.org/ns/ttml\" ");
        boolean hasContent = content != null && content.length() > 0;
        sb.append("itunes:timing=\"").append(spicyTiming(wordTimed, hasContent)).append("\">");

        sb.append("<head><metadata><iTunesMetadata><songwriters>");
        JSONArray writers = body.optJSONArray("SongWriters");
        if (writers != null) {
            for (int i = 0; i < writers.length(); i++) {
                String name = writers.optString(i, null);
                if (!TextUtils.isEmpty(name)) {
                    sb.append("<songwriter>").append(xml(name)).append("</songwriter>");
                }
            }
        }
        sb.append("</songwriters></iTunesMetadata></metadata></head>");

        sb.append("<body><div>");
        if (content != null && content.length() > 0) {
            int key = 0;
            for (int i = 0; i < content.length(); i++) {
                JSONObject item = content.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                if ("Interlude".equalsIgnoreCase(spicyString(item, "Type"))) {
                    continue;
                }
                JSONObject lead = item.optJSONObject("Lead");
                String agent = spicyString(item, "Agent");
                if (agent == null && lead != null) {
                    agent = spicyString(lead, "Agent");
                }
                boolean opposite;
                if (item.has("OppositeAligned") && !item.isNull("OppositeAligned")) {
                    opposite = item.optBoolean("OppositeAligned", false);
                } else {
                    // The reference reads a line sung by a second voice as opposite-aligned even
                    // without the flag, by comparing the agent with the document's usual one.
                    opposite = agent != null && defaultAgent != null && !agent.equals(defaultAgent);
                }
                key++;
                if (lead == null) {
                    appendSpicyLineParagraph(item, agent, opposite, key, sb);
                } else {
                    appendSpicySyllableParagraph(item, lead, item.optJSONArray("Background"),
                            agent, opposite, key, sb);
                }
            }
        } else {
            appendSpicyStaticLines(body.optJSONArray("Lines"), sb);
        }
        sb.append("</div></body></tt>");
        return sb.toString();
    }

    /** A line-type item: the text and both times sit on the item itself. */
    private static void appendSpicyLineParagraph(JSONObject item, String agent, boolean opposite,
                                                 int key, StringBuilder sb) {
        String text = spicyString(item, "Text");
        Double start = number(item, "StartTime");
        Double end = number(item, "EndTime");
        if (text == null || start == null || end == null) {
            return;
        }
        appendParagraphStart(sb, start, end, agent, opposite, key);
        sb.append(xml(text)).append("</p>");
    }

    /**
     * A syllable-type item: the times live in {@code Lead}, the words in {@code Lead.Syllables},
     * and any background vocals in one or more {@code Background} groups.
     */
    private static void appendSpicySyllableParagraph(JSONObject item, JSONObject lead,
                                                     JSONArray backgrounds, String agent,
                                                     boolean opposite, int key, StringBuilder sb) {
        JSONArray syllables = lead.optJSONArray("Syllables");
        Double start = number(lead, "StartTime");
        Double end = number(lead, "EndTime");
        if (start == null || end == null) {
            double[] bounds = spicyBounds(syllables, backgrounds);
            if (bounds == null) {
                return;
            }
            if (start == null) {
                start = bounds[0];
            }
            if (end == null) {
                end = bounds[1];
            }
        }
        appendParagraphStart(sb, start, end, agent, opposite, key);
        appendSpicySyllableSpans(syllables, sb);
        if (backgrounds != null) {
            for (int g = 0; g < backgrounds.length(); g++) {
                JSONObject group = backgrounds.optJSONObject(g);
                if (group == null) {
                    continue;
                }
                JSONArray groupSyllables = group.optJSONArray("Syllables");
                if (groupSyllables == null || groupSyllables.length() == 0) {
                    continue;
                }
                sb.append("<span ttm:role=\"x-bg\">");
                appendSpicySyllableSpans(groupSyllables, sb);
                sb.append("</span>");
            }
        }
        sb.append("</p>");
    }

    private static void appendParagraphStart(StringBuilder sb, Double start, Double end,
                                             String agent, boolean opposite, int key) {
        sb.append("<p begin=\"").append(secondsAttr(start)).append("\" end=\"")
                .append(secondsAttr(end)).append("\" itunes:key=\"L").append(key).append('"');
        if (!TextUtils.isEmpty(agent)) {
            sb.append(" ttm:agent=\"").append(xml(agent)).append('"');
        }
        // Written as an attribute even when false: the reader only ever looks for "true".
        if (opposite) {
            sb.append(" spicy:oppositeAligned=\"true\"");
        }
        sb.append('>');
    }

    /**
     * One word's worth of spans. A syllable joins the previous one when the *previous* syllable
     * carries {@code IsPartOfWord}, which is the reference's rule (SpicyLyricsProvider.kt:339); the
     * space TTML needs therefore goes before the current span, never after the last one.
     */
    private static void appendSpicySyllableSpans(JSONArray syllables, StringBuilder sb) {
        if (syllables == null) {
            return;
        }
        for (int i = 0; i < syllables.length(); i++) {
            JSONObject syllable = syllables.optJSONObject(i);
            if (syllable == null) {
                continue;
            }
            String text = spicyString(syllable, "Text");
            Double start = number(syllable, "StartTime");
            Double end = number(syllable, "EndTime");
            if (text == null || start == null || end == null) {
                continue;
            }
            boolean attached = i > 0 && syllables.optJSONObject(i - 1) != null
                    && syllables.optJSONObject(i - 1).optBoolean("IsPartOfWord", false);
            sb.append("<span begin=\"").append(secondsAttr(start)).append("\" end=\"")
                    .append(secondsAttr(end)).append("\">");
            if (i > 0 && !attached) {
                sb.append(' ');
            }
            sb.append(xml(text));
            // The API's own transliteration rides inside the syllable it belongs to, which is the
            // one shape the TTML reader already understands.
            String roman = spicyString(syllable, "TransliteratedText");
            if (roman != null) {
                sb.append("<span ttm:role=\"x-roman\">").append(xml(roman)).append("</span>");
            }
            sb.append("</span>");
        }
    }

    /** The earliest start and latest end across a line's syllables and its background groups. */
    private static double[] spicyBounds(JSONArray syllables, JSONArray backgrounds) {
        double[] bounds = {Double.MAX_VALUE, -Double.MAX_VALUE};
        collectSpicyBounds(syllables, bounds);
        if (backgrounds != null) {
            for (int g = 0; g < backgrounds.length(); g++) {
                JSONObject group = backgrounds.optJSONObject(g);
                if (group != null) {
                    collectSpicyBounds(group.optJSONArray("Syllables"), bounds);
                }
            }
        }
        if (bounds[0] == Double.MAX_VALUE) {
            return null;
        }
        return new double[]{bounds[0], Math.max(bounds[1], bounds[0])};
    }

    private static void collectSpicyBounds(JSONArray syllables, double[] bounds) {
        if (syllables == null) {
            return;
        }
        for (int i = 0; i < syllables.length(); i++) {
            JSONObject syllable = syllables.optJSONObject(i);
            if (syllable == null) {
                continue;
            }
            Double start = number(syllable, "StartTime");
            Double end = number(syllable, "EndTime");
            if (start != null) {
                bounds[0] = Math.min(bounds[0], start);
            }
            if (end != null) {
                bounds[1] = Math.max(bounds[1], end);
            }
        }
    }

    /** A string field, or null when it is absent, JSON null, or blank. */
    private static String spicyString(JSONObject object, String key) {
        if (object == null || !object.has(key) || object.isNull(key)) {
            return null;
        }
        Object value = object.opt(key);
        if (!(value instanceof String)) {
            return null;
        }
        String text = ((String) value).trim();
        return text.isEmpty() ? null : text;
    }

    /**
     * The timing a Spicy body declares. Kept free of JSON types on purpose: it is the one
     * decision in the converter that decides how the answer ranks, so the harness can pin it.
     */
    static String spicyTiming(boolean wordTimed, boolean hasContent) {
        // A static upload carries only Lines[].Text. Declared "Line", parseTtml stamped every
        // line at 0 ms and the cascade ranked it with real synced lyrics (rank 2), masking a
        // synced source further down. Declared untimed it is what it is: plain text, rank 1.
        if (wordTimed) {
            return "Word";
        }
        return hasContent ? "Line" : "none";
    }

    private static void appendSpicyStaticLines(JSONArray lines, StringBuilder sb) {
        if (lines == null) {
            return;
        }
        for (int i = 0; i < lines.length(); i++) {
            JSONObject line = lines.optJSONObject(i);
            if (line == null) {
                continue;
            }
            String text = line.optString("Text", "");
            sb.append("<p>").append(xml(text)).append("</p>");
        }
    }

    private static Double number(JSONObject object, String key) {
        if (!object.has(key) || object.isNull(key)) {
            return null;
        }
        double value = object.optDouble(key, Double.NaN);
        return Double.isNaN(value) ? null : value;
    }

    private static String secondsAttr(Double value) {
        return String.format(Locale.ROOT, "%.3fs", value == null ? 0.0 : value);
    }

    private static String xml(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    // ---------------------------------------------------------------------------------------

    /**
     * Leaves every line's end at the next line's start when the provider did not give one, so the
     * renderer's per-word progress denominators are never zero.
     *
     * <p>Enhanced LRC has word timing but often no line ends at all, so a {@code SYLLABLE} document
     * needs the same repair a {@code LINE} one does; words keep their own windows either way.
     */
    public static LyricsDocument fillLineEnds(LyricsDocument document) {
        if (document == null || document.lines.isEmpty()) {
            return document;
        }
        if (!LyricsDocument.LINE.equals(document.syncType) && !LyricsDocument.SYLLABLE.equals(document.syncType)) {
            return document;
        }
        long[] ends = new long[document.lines.size()];
        boolean repaired = false;
        boolean stretched = false;
        for (int i = 0; i < document.lines.size(); i++) {
            LyricsDocument.LyricsLine line = document.lines.get(i);
            long end = line.endMs;
            for (LyricsDocument.LyricsWord word : line.words) {
                if (word.endMs > end) {
                    end = word.endMs;
                }
            }
            if (end <= line.startMs) {
                long next = nextStart(document.lines, i);
                end = next > line.startMs ? next : line.startMs + 4000L;
            }
            if (end != line.endMs) {
                repaired = true;
            }
            if (line.words.size() == 1 && line.words.get(0).endMs <= line.words.get(0).startMs) {
                stretched = true;
            }
            ends[i] = end;
        }
        LyricsDocument.Builder builder = new LyricsDocument.Builder();
        HashMap<Integer, Integer> groups = new HashMap<>();
        for (int i = 0; i < document.lines.size(); i++) {
            LyricsDocument.LyricsLine line = document.lines.get(i);
            if (line.isBackground) {
                continue;
            }
            groups.put(line.groupId, builder.addLead(line.startMs, ends[i], line.text,
                    wordsOf(line, ends[i]), line.isDuetRight, line.romanization, line.translation));
        }
        for (int i = 0; i < document.lines.size(); i++) {
            LyricsDocument.LyricsLine line = document.lines.get(i);
            if (!line.isBackground) {
                continue;
            }
            Integer group = groups.get(line.groupId);
            if (group == null) {
                continue;
            }
            builder.addBackground(group, line.startMs, ends[i], line.text,
                    wordsOf(line, ends[i]), line.romanization);
        }
        if (!repaired && !stretched) {
            return document;
        }
        return builder.build(document.syncType, document.source, document.origin,
                document.attribution, document.instrumental);
    }

    /** Start of the next timed line after {@code index}, or -1 when none follows. */
    private static long nextStart(List<LyricsDocument.LyricsLine> lines, int index) {
        for (int i = index + 1; i < lines.size(); i++) {
            LyricsDocument.LyricsLine line = lines.get(i);
            if (line.startMs > lines.get(index).startMs) {
                return line.startMs;
            }
        }
        return -1L;
    }

    /**
     * The line's words, fitted to its repaired end. A line that never had word timing stays
     * wordless so the renderer sweeps it as one run; only a {@code SYLLABLE} line keeps words.
     */
    private static List<LyricsDocument.LyricsWord> wordsOf(LyricsDocument.LyricsLine line, long endMs) {
        if (line.words.isEmpty()) {
            return line.words;
        }
        // A line-synced LRC line carries one word covering the whole line, with start == end
        // because the format has no word timing. retime() would floor that window at 1 ms, so
        // LyricsMotion.progress reads "sung" on the first frame and the line never part-lights --
        // exactly the reported "line-synced lyrics never animate". The word takes the line.
        if (line.words.size() == 1 && line.words.get(0).endMs <= line.words.get(0).startMs) {
            LyricsDocument.LyricsWord only = line.words.get(0);
            ArrayList<LyricsDocument.LyricsWord> single = new ArrayList<>(1);
            single.add(new LyricsDocument.LyricsWord(only.text, line.startMs, endMs,
                    only.glueToPrevious, only.romanization));
            return single;
        }
        if (endMs == line.endMs) {
            return line.words;
        }
        return retime(line.words, line.startMs, endMs);
    }

    /** The same words, with any window that runs past the line clamped to it. */
    private static List<LyricsDocument.LyricsWord> retime(List<LyricsDocument.LyricsWord> words,
                                                          long lineStart, long lineEnd) {
        ArrayList<LyricsDocument.LyricsWord> out = new ArrayList<>(words.size());
        for (LyricsDocument.LyricsWord word : words) {
            long start = Math.max(word.startMs, lineStart);
            long end = word.endMs <= start ? Math.min(start + 1L, lineEnd) : word.endMs;
            if (end > lineEnd) {
                end = lineEnd;
            }
            out.add(new LyricsDocument.LyricsWord(word.text, start, Math.max(start, end),
                    word.glueToPrevious, word.romanization));
        }
        return out;
    }
}
