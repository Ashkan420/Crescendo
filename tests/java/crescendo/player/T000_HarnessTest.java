package crescendo.player;

import crescendo.test.T;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

/**
 * The harness itself. A plain JVM lacks three things plugin code assumes: android.jar's classes
 * are stubs that only throw, so the TextUtils shim and the real XML parser must ride ahead of
 * it, and the host jar must be on the classpath. When this test fails, no other test's result
 * means anything - which is why it sorts first.
 */
public final class T000_HarnessTest {

    private T000_HarnessTest() {
    }

    public static void main(String[] args) throws Exception {
        // android.jar's TextUtils would throw RuntimeException("Stub!") here.
        T.isTrue(android.text.TextUtils.isEmpty(""), "TextUtils.isEmpty(\"\") answers through the shim");
        T.isFalse(android.text.TextUtils.isEmpty("x"), "TextUtils.isEmpty(\"x\") answers through the shim");

        // android.jar's XmlPullParserFactory is a stub; kxml2 answers the real one.
        XmlPullParser parser = XmlPullParserFactory.newInstance().newPullParser();
        T.isTrue(parser.getClass().getName().startsWith("org.kxml2."),
                "XmlPullParserFactory answers kxml2, got " + parser.getClass().getName());

        // The host jar is on the classpath (loaded, not initialised).
        Class.forName("org.telegram.messenger.FourierTransform", false,
                T000_HarnessTest.class.getClassLoader());

        System.out.println("      java " + System.getProperty("java.version")
                + ", parser " + parser.getClass().getName());
    }
}
