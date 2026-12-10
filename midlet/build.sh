#!/bin/sh
# Builds dist/SignalME.jar and dist/SignalME.jad in a JDK 8 container (CLDC 1.1 needs -target 1.3,
# ProGuard does the preverification). Needs Docker and curl; the SDK jars come from Maven Central.
#
# usage: ./build.sh [server-url] [jar-url-base]
#   server-url    preset for Settings > Server URL, e.g. http://example.org/j2me
#                 (written to the JAD as SignalME-URL; empty = the user enters it on the phone)
#   jar-url-base  where the JAR will be downloaded from, e.g. http://example.org/app
#                 (MIDlet-Jar-URL in the JAD; empty = relative "SignalME.jar". Some phones,
#                 e.g. Motorola, only install from a JAD with an absolute URL)
# The same values can be given as SIGNALME_URL and JAR_URL_BASE in the environment.
set -e
cd "$(dirname "$0")"
SERVER_URL=${1:-${SIGNALME_URL:-}}
JAR_BASE=${2:-${JAR_URL_BASE:-}}
VERSION=$(cat VERSION)

# ---- SDK jars (compile-time only, not part of the app) ----
MAVEN=https://repo1.maven.org/maven2
mkdir -p lib
fetch() {   # <maven path> <sha256>
    f=lib/$(basename "$1")
    if [ ! -f "$f" ]; then
        echo "downloading $(basename "$1")"
        curl -sfL --retry 3 -o "$f.tmp" "$MAVEN/$1"
        mv "$f.tmp" "$f"
    fi
    echo "$2  $f" | sha256sum -c --quiet - || { echo "checksum mismatch: $f"; rm -f "$f"; exit 1; }
}
fetch org/microemu/cldcapi11/2.0.4/cldcapi11-2.0.4.jar f86f41bfb4097e4bd9cdfeca528960f6977cbda0f5785342adef9909a6a3baef
fetch org/microemu/midpapi20/2.0.4/midpapi20-2.0.4.jar b7f6ed5e0344c7000643ecc114e6edff3587e8e77face546af0e12ffd6dbe826
fetch org/microemu/microemu-jsr-135/2.0.4/microemu-jsr-135-2.0.4.jar 9de8726d16d559da98bd36b30e83c992ced946200e80d93a9f4c61f71ceda6af
fetch org/microemu/microemu-jsr-75/2.0.4/microemu-jsr-75-2.0.4.jar d4372cf344ee03f0261ae58bd3d2becb4aed98272bca7c6bb98749efd11b4601
fetch net/sf/proguard/proguard-base/6.2.2/proguard-base-6.2.2.jar 7587a3a415d6aea1946f597f4babe710a245f085bac4dc5e7cda653acfc39b03

# ---- compile, package, shrink + preverify ----
docker run --rm -u "$(id -u):$(id -g)" -e HOME=/tmp -v "$PWD":/w -w /w eclipse-temurin:8-jdk sh -ec "
rm -rf build && mkdir -p build/classes dist
LIBS=lib/cldcapi11-2.0.4.jar:lib/midpapi20-2.0.4.jar:lib/microemu-jsr-135-2.0.4.jar:lib/microemu-jsr-75-2.0.4.jar
javac -encoding UTF-8 -nowarn -source 1.3 -target 1.3 -bootclasspath \$LIBS -d build/classes src/*.java >build/javac.log 2>&1 || { grep -v -e '^warning' -e '^Note:' build/javac.log; exit 1; }
cp res/* build/classes/ 2>/dev/null || true
sed 's/@VERSION@/$VERSION/' MANIFEST.MF > build/MANIFEST.MF
cd build/classes && jar cfm ../raw.jar ../MANIFEST.MF . && cd ../..
java -jar lib/proguard-base-6.2.2.jar -injars build/raw.jar -outjars dist/SignalME.jar \
  -libraryjars lib/cldcapi11-2.0.4.jar -libraryjars lib/midpapi20-2.0.4.jar \
  -libraryjars lib/microemu-jsr-135-2.0.4.jar -libraryjars lib/microemu-jsr-75-2.0.4.jar \
  -microedition -dontoptimize -overloadaggressively -repackageclasses '' -allowaccessmodification \
  -keep 'public class * extends javax.microedition.midlet.MIDlet' -dontnote -printmapping build/mapping.txt >build/proguard.log
"

# ---- JAD ----
SIZE=$(stat -c %s dist/SignalME.jar)
JAR_URL=SignalME.jar
[ -n "$JAR_BASE" ] && JAR_URL="${JAR_BASE%/}/SignalME.jar"
{ grep -v -e '^Manifest-Version' -e '^Created-By' build/MANIFEST.MF | sed '/^$/d'
  [ -n "$SERVER_URL" ] && echo "SignalME-URL: $SERVER_URL"
  echo "MIDlet-Jar-URL: $JAR_URL"
  echo "MIDlet-Jar-Size: $SIZE"
} > dist/SignalME.jad
echo "built dist/SignalME.jar ($SIZE bytes), version $VERSION"
