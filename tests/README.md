# Tests

One command, run from the plugin repo root:

    sh plugins/crescendo/tests/run.sh

It compiles the real sources under `src` and everything under `java/` against
android.jar and the host jar (the build chain's own compile jars), runs every
class whose file name ends in `Test` on the desktop JVM, and then checks the
Python-to-Java settings contract (`check_settings_contract.py`). The last line
is the summary; the exit code is non-zero on any failure.

## Adding a test

- One class per subject, named `TNNN_<Subject>Test`, in the package of the
  class it tests (package-private members are reachable that way).
- It declares `public static void main(String[] args)` and checks with the
  static helpers in `crescendo.test.T` (`isTrue`, `isFalse`, `eq`, `near`,
  `inRange`). A failed check throws; nothing else is needed to register it.
- Write the failing test first, then the fix.
- Keep the source ASCII-only: non-ASCII characters in Java literals must be
  `\uXXXX` escapes (the build host's javac encoding is untrusted).

## How it works

android.jar holds stubs whose methods only throw, so two real implementations
ride ahead of it on the class path: `shim/android/text/TextUtils.java` for the
one Android class the pure-logic sources call, and `lib/kxml2-2.3.0.jar` for
the XML pull parser `LyricsParser.parseTtml` needs. The JVM runs with
`-noverify` because the host jar is dex2jar output without usable stack maps.
Nothing here touches a phone, and nothing here is built into the plugin.

Machine-specific locations can be overridden with `CRESCENDO_ANDROID_JAR`,
`CRESCENDO_HOST_JAR` and `CRESCENDO_JDK`.

## Not covered here

Anything that needs the Android framework at runtime (views, the audio
session, the disk caches' Android callers) and `GraphemeSegmenter`, whose
primary path is `android.icu.text.BreakIterator`. Those are verified by a
build and a walk on the phone.
