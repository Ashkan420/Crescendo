package crescendo.test;

/** The whole assertion vocabulary. No framework: a failed check throws, and that is the test's result. */
public final class T {

    private T() {
    }

    public static void isTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    public static void isFalse(boolean condition, String message) {
        isTrue(!condition, message);
    }

    public static void eq(Object expected, Object actual, String message) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(message + " - expected " + expected + " but got " + actual);
        }
    }

    public static void near(float expected, float actual, float tolerance, String message) {
        if (!(Math.abs(expected - actual) <= tolerance)) {
            throw new AssertionError(message + " - expected " + expected
                    + " plus or minus " + tolerance + " but got " + actual);
        }
    }

    public static void inRange(long value, long low, long high, String message) {
        if (value < low || value > high) {
            throw new AssertionError(message + " - expected " + low + " to " + high + " but got " + value);
        }
    }
}
