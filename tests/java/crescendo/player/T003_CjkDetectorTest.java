package crescendo.player;

import crescendo.test.T;

/** CjkDetector.java as it stands: ideographs, kana and hangul count; punctuation does not. */
public final class T003_CjkDetectorTest {

    private T003_CjkDetectorTest() {
    }

    public static void main(String[] args) {
        T.isTrue(CjkDetector.isCjk('\u65E5'), "a CJK unified ideograph");
        T.isTrue(CjkDetector.isCjk('\u304C'), "hiragana");
        T.isTrue(CjkDetector.isCjk('\u30A2'), "katakana");
        T.isTrue(CjkDetector.isCjk('\uD55C'), "a hangul syllable");
        T.isFalse(CjkDetector.isCjk('A'), "Latin");
        T.isFalse(CjkDetector.isCjk('\u3002'), "CJK punctuation is not one of the listed blocks");
        T.isFalse(CjkDetector.isCjk(' '), "a space");
    }
}
