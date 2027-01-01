package crescendo.player.translation;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Language codes and names, ported from the reference's TranslationModels.kt (TranslationLanguages
 * and languageCode). One code is used everywhere: in the settings picker, in the cache key and in
 * what a provider reports back, so a language detected as {@code fil} counts as the picked
 * {@code tl}, and a song answered {@code und} counts as no answer at all.
 */
public final class TranslationLanguages {

    /**
     * Every language the pickers offer, keyed by its {@link #code}, in the reference's stored order
     * (TranslationModels.kt:216-237) — the picker keeps that order, so this map's iteration order
     * is part of the port, which is why it is a LinkedHashMap.
     */
    public static final Map<String, String> COMMON = new LinkedHashMap<>();
    static {
        String[][] entries = {
                {"af", "Afrikaans"}, {"sq", "Albanian"}, {"am", "Amharic"}, {"ar", "Arabic"},
                {"hy", "Armenian"}, {"az", "Azerbaijani"}, {"eu", "Basque"}, {"bn", "Bengali"},
                {"bs", "Bosnian"}, {"bg", "Bulgarian"}, {"my", "Burmese"}, {"ca", "Catalan"},
                {"ceb", "Cebuano"}, {"zh", "Chinese"}, {"hr", "Croatian"}, {"cs", "Czech"},
                {"da", "Danish"}, {"nl", "Dutch"}, {"en", "English"}, {"et", "Estonian"},
                {"tl", "Filipino"}, {"fi", "Finnish"}, {"fr", "French"}, {"ka", "Georgian"},
                {"de", "German"}, {"el", "Greek"}, {"gu", "Gujarati"}, {"ha", "Hausa"},
                {"he", "Hebrew"}, {"hi", "Hindi"}, {"hu", "Hungarian"}, {"is", "Icelandic"},
                {"ig", "Igbo"}, {"id", "Indonesian"}, {"ga", "Irish"}, {"it", "Italian"},
                {"ja", "Japanese"}, {"jv", "Javanese"}, {"kn", "Kannada"}, {"kk", "Kazakh"},
                {"km", "Khmer"}, {"ko", "Korean"}, {"lo", "Lao"}, {"lv", "Latvian"},
                {"lt", "Lithuanian"}, {"mk", "Macedonian"}, {"ms", "Malay"}, {"ml", "Malayalam"},
                {"mr", "Marathi"}, {"mn", "Mongolian"}, {"ne", "Nepali"}, {"no", "Norwegian"},
                {"ps", "Pashto"}, {"fa", "Persian"}, {"pl", "Polish"}, {"pt", "Portuguese"},
                {"pa", "Punjabi"}, {"ro", "Romanian"}, {"ru", "Russian"}, {"sr", "Serbian"},
                {"si", "Sinhala"}, {"sk", "Slovak"}, {"sl", "Slovenian"}, {"so", "Somali"},
                {"es", "Spanish"}, {"sw", "Swahili"}, {"sv", "Swedish"}, {"ta", "Tamil"},
                {"te", "Telugu"}, {"th", "Thai"}, {"tr", "Turkish"}, {"uk", "Ukrainian"},
                {"ur", "Urdu"}, {"uz", "Uzbek"}, {"vi", "Vietnamese"}, {"cy", "Welsh"},
                {"xh", "Xhosa"}, {"yo", "Yoruba"}, {"zu", "Zulu"},
        };
        for (String[] entry : entries) {
            COMMON.put(entry[0], entry[1]);
        }
    }

    private TranslationLanguages() {
    }

    /**
     * The one code a language goes by (TranslationModels.kt:120-128): the region is dropped
     * ({@code zh-TW} is {@code zh}) and an old or alternative code becomes the listed one. Codes
     * that mean "no answer" ({@code und}, {@code auto}) come back null.
     */
    public static String code(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT).replace('_', '-');
        int dash = value.indexOf('-');
        if (dash > 0) {
            value = value.substring(0, dash);
        }
        if (value.isEmpty()) {
            return null;
        }
        if ("iw".equals(value)) return "he";
        if ("in".equals(value)) return "id";
        if ("ji".equals(value)) return "yi";
        if ("jw".equals(value)) return "jv";
        if ("mo".equals(value)) return "ro";
        if ("nb".equals(value)) return "no";
        if ("nn".equals(value)) return "no";
        if ("fil".equals(value)) return "tl";
        if ("tgl".equals(value)) return "tl";
        if ("prs".equals(value)) return "fa";
        if ("und".equals(value) || "auto".equals(value)) {
            return null;
        }
        return value;
    }

    /** The display name of a code, for the prompt's "{language}" and the Phase 52 picker. */
    public static String name(String raw) {
        String value = code(raw);
        if (value != null) {
            String listed = COMMON.get(value);
            if (listed != null) {
                return listed;
            }
        }
        if (raw != null && !raw.isEmpty()) {
            try {
                String display = Locale.forLanguageTag(raw).getDisplayLanguage(Locale.getDefault());
                if (display != null && !display.isEmpty() && !display.equals(raw)) {
                    return display;
                }
            } catch (Throwable ignored) {
            }
            return raw;
        }
        return "English";
    }

    /** The code as Google's endpoints take it: they still use the old codes for Hebrew and Javanese. */
    public static String googleCode(String raw) {
        String value = code(raw);
        if ("he".equals(value)) {
            return "iw";
        }
        if ("jv".equals(value)) {
            return "jw";
        }
        return value != null ? value : raw;
    }
}
