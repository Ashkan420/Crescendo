#!/bin/sh
# Crescendo's JVM tests: compiles the REAL plugin sources and the tests against android.jar and
# the host jar, runs every *Test class on the desktop JVM, then checks the Python-to-Java
# settings contract. No device, no deploy, no Gradle, no downloaded framework.
#
#   sh plugins/crescendo/tests/run.sh
#
# Everything it writes lands under tests/out (git-ignored). The host jar is the build chain's
# own compile jar, so a test runs against the same classes javac compiles the plugin against.
set -e
cd "$(dirname "$0")"

# Git Bash rewrites an argument that begins with a relative path and contains both `;` and `:`
# as if it were a POSIX path list: it cuts every absolute jar at its drive colon and points it
# into the Git root, so the host jar never reaches javac or java. Nothing in this script needs
# that rewriting, so it is switched off for the whole script.
export MSYS_NO_PATHCONV=1

ANDROID_JAR="${CRESCENDO_ANDROID_JAR:-C:/Users/Ashkan-PC/AppData/Local/Android/Sdk/platforms/android-36/android.jar}"
HOST_JAR="${CRESCENDO_HOST_JAR:-C:/Programming/exteragram-plugins/md3-build/telegram-apk-13.jar}"
JDK="${CRESCENDO_JDK:-C:/Program Files/Java/jdk-17}"
LIB="lib/kxml2-2.3.0.jar;lib/json-20240303.jar"
OUT=out

for file in "$ANDROID_JAR" "$HOST_JAR" lib/kxml2-2.3.0.jar lib/json-20240303.jar "$JDK/bin/javac.exe" "$JDK/bin/java.exe"; do
    if [ ! -f "$file" ]; then
        echo "tests: missing $file - set CRESCENDO_ANDROID_JAR, CRESCENDO_HOST_JAR or CRESCENDO_JDK" >&2
        exit 1
    fi
done

MAIN_CP="$ANDROID_JAR;$HOST_JAR"
# The shim, the real XML parser and the real org.json ride AHEAD of android.jar: its copies of
# android.text.TextUtils, org.xmlpull and org.json are stubs that only throw.
TEST_CP="$OUT/test;$OUT/main;$OUT/shim;$LIB;$ANDROID_JAR;$HOST_JAR"

rm -rf "$OUT"
mkdir -p "$OUT/main" "$OUT/shim" "$OUT/test"

echo "tests: compiling the plugin sources"
find ../src -name '*.java' > "$OUT/main-sources.txt"
"$JDK/bin/javac.exe" -nowarn --release 11 -encoding UTF-8 -d "$OUT/main" -cp "$MAIN_CP" @"$OUT/main-sources.txt"

echo "tests: compiling the shim, the runner and the tests"
"$JDK/bin/javac.exe" -nowarn --release 11 -encoding UTF-8 -d "$OUT/shim" shim/android/text/TextUtils.java
find java -name '*.java' > "$OUT/test-sources.txt"
"$JDK/bin/javac.exe" -nowarn --release 11 -encoding UTF-8 -d "$OUT/test" -cp "$TEST_CP" @"$OUT/test-sources.txt"

echo "tests: running"
# -noverify: the host jar is dex2jar output without usable stack maps (AGENTS.md section 7).
"$JDK/bin/java.exe" -noverify -Dcrescendo.test.dir="$OUT/test" -cp "$TEST_CP" crescendo.test.Main

echo "tests: settings contract"
python check_settings_contract.py
