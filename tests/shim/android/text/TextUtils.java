package android.text;

/**
 * Test-only stand-in for the one Android class the pure-logic sources touch. android.jar's own
 * entry is a stub whose every method throws, so this copy rides ahead of it on the test
 * classpath. Only the two members the plugin calls are here; add another only when a test
 * needs it, copied from the platform's contract.
 */
public final class TextUtils {

    private TextUtils() {
    }

    public static boolean isEmpty(CharSequence str) {
        return str == null || str.length() == 0;
    }

    public static boolean equals(CharSequence a, CharSequence b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null || a.length() != b.length()) {
            return false;
        }
        return a.toString().equals(b.toString());
    }
}
