#!/bin/bash
# Checks the APK that is kept in the repository (releases/) – the file people download and
# install – against what the sources say it should be.
#
#   tools/check-release-apk.sh [--rebuilt <freshly-built.apk>]
#
# Needs: ANDROID_HOME (for aapt2 and apksigner from the build-tools), python3, sha256sum.
#
# Checks, each reported on its own line; exit status 0 only if all pass:
#  1. releases/ holds exactly one APK, named LegacysSimplePDFs-<versionName>.apk, with the
#     versionName of app/build.gradle.kts;
#  2. the APK is the real app, not a debug build: application ID, versionCode and versionName
#     as in app/build.gradle.kts, minSdk 24, targetSdk 36, not debuggable;
#  3. its signature verifies (APK Signature Scheme v2 or later), it has exactly one signer,
#     and that signer's certificate is the release certificate recorded in
#     releases/release-cert.sha256 – so an APK signed with a debug key or another key fails;
#  4. its bytes are those recorded in releases/<apk>.sha256;
#  5. with --rebuilt: every file inside it (signature files aside) is identical to the file
#     of the same name in an APK freshly built from the current sources
#     (./gradlew :app:assembleRelease, signed or not) – i.e. the APK in the repository is
#     what the sources build. The commit each was built from is printed; a difference there
#     alone (the sources moved on, the app did not) is reported but not judged.
set -u
REPO=$(cd "$(dirname "$0")/.." && pwd)
DIR="$REPO/releases"
PKG=io.github.legacylive88.simplepdfs
REBUILT=""
if [ "${1:-}" = "--rebuilt" ]; then REBUILT=${2:?"--rebuilt needs the path of an APK"}; fi

BT=$(ls -d "${ANDROID_HOME:-/opt/android-sdk}"/build-tools/*/ 2>/dev/null | sort -V | tail -1)
AAPT="${BT}aapt2"; SIGNER="${BT}apksigner"
[ -x "$AAPT" ] && [ -x "$SIGNER" ] || { echo "aapt2/apksigner not found: set ANDROID_HOME"; exit 2; }

FAIL=0
ok()   { echo "ok      $*"; }
fail() { echo "FAILED  $*"; FAIL=1; }

GRADLE="$REPO/app/build.gradle.kts"
WANT_NAME=$(sed -nE 's/^ *versionName *= *"([^"]+)".*/\1/p' "$GRADLE" | head -1)
WANT_CODE=$(sed -nE 's/^ *versionCode *= *([0-9]+).*/\1/p' "$GRADLE" | head -1)

# 1. One APK, named after the version
mapfile -t APKS < <(find "$DIR" -maxdepth 1 -name '*.apk' | sort)
if [ "${#APKS[@]}" -ne 1 ]; then
    fail "releases/ holds ${#APKS[@]} APKs; it should hold exactly one"
    [ "${#APKS[@]}" -eq 0 ] && exit 1
fi
APK=${APKS[0]}; NAME=$(basename "$APK")
[ "$NAME" = "LegacysSimplePDFs-$WANT_NAME.apk" ] \
    && ok "releases/$NAME is named after version $WANT_NAME (app/build.gradle.kts)" \
    || fail "releases/$NAME should be LegacysSimplePDFs-$WANT_NAME.apk (versionName in app/build.gradle.kts)"

# 2. The real app, as the build file describes it
BADGING=$("$AAPT" dump badging "$APK" 2>/dev/null)
# aapt2 writes name='value' in the package line and name:'value' on lines of their own.
field() { echo "$BADGING" | grep -oE "(^|[ ])$1[:=]'[^']*'" | head -1 | cut -d"'" -f2; }
[ "$(field "package: name")" = "$PKG" ] && ok "application ID $PKG" \
    || fail "application ID is '$(field "package: name")', not $PKG (a debug build ends in .debug)"
[ "$(field versionCode)" = "$WANT_CODE" ] && [ "$(field versionName)" = "$WANT_NAME" ] \
    && ok "versionCode $WANT_CODE, versionName $WANT_NAME" \
    || fail "versionCode/versionName are $(field versionCode)/$(field versionName), not $WANT_CODE/$WANT_NAME"
[ "$(field minSdkVersion)" = "24" ] && [ "$(field targetSdkVersion)" = "36" ] \
    && ok "minSdk 24, targetSdk 36" \
    || fail "minSdk/targetSdk are '$(field minSdkVersion)'/'$(field targetSdkVersion)', not 24/36"
echo "$BADGING" | grep -q "application-debuggable" \
    && fail "the APK is debuggable: a debug build, not a release" || ok "not debuggable"

# 3. Signature and signer
CERTS=$("$SIGNER" verify --verbose --print-certs "$APK" 2>&1)
if [ $? -eq 0 ]; then ok "signature verifies"; else fail "signature does not verify: $(echo "$CERTS" | grep -iE "error|does not" | head -2 | tr '\n' ' ')"; fi
echo "$CERTS" | grep -qE "Verified using v(2|3|3\.1) scheme.*: true" \
    && ok "signed with APK Signature Scheme v2 or later" || fail "no v2/v3 signature"
SIGNERS=$(echo "$CERTS" | grep -E "^Number of signers:" | grep -oE "[0-9]+$")
GOT_CERT=$(echo "$CERTS" | sed -nE 's/^Signer #1 certificate SHA-256 digest: ([0-9a-f]+)$/\1/p')
WANT_CERT=$(tr -d ' \n:' < "$DIR/release-cert.sha256" 2>/dev/null | tr 'A-F' 'a-f')
[ "$SIGNERS" = "1" ] && ok "one signer" || fail "number of signers is '${SIGNERS:-none}', not 1"
if [ -n "$WANT_CERT" ] && [ "$GOT_CERT" = "$WANT_CERT" ]; then
    ok "signed with the release certificate (SHA-256 ${GOT_CERT:0:16}…)"
else
    fail "signer certificate is ${GOT_CERT:-none}, not the release certificate in releases/release-cert.sha256 (${WANT_CERT:-missing})"
fi

# 4. Recorded checksum
if [ -f "$APK.sha256" ]; then
    (cd "$DIR" && sha256sum --quiet -c "$NAME.sha256" >/dev/null 2>&1) \
        && ok "SHA-256 matches releases/$NAME.sha256" \
        || fail "SHA-256 is $(sha256sum "$APK" | cut -c1-64), not the one in releases/$NAME.sha256"
else
    fail "releases/$NAME.sha256 is missing"
fi

# 5. Same contents as a fresh build from the sources
if [ -n "$REBUILT" ]; then
    python3 -I - "$APK" "$REBUILT" <<'PY' || FAIL=1
import re, sys, zipfile
SIG = re.compile(r"^META-INF/([^/]+\.(SF|RSA|DSA|EC)|MANIFEST\.MF)$")
VCS = "META-INF/version-control-info.textproto"
def entries(path):
    with zipfile.ZipFile(path) as z:
        return {i.filename: (i.CRC, i.file_size) for i in z.infolist() if not SIG.match(i.filename)}, \
               (z.read(VCS).decode() if VCS in z.namelist() else "")
(a, va), (b, vb) = entries(sys.argv[1]), entries(sys.argv[2])
commit = lambda t: (re.search(r'revision:\s*"([0-9a-f]+)"', t) or [None, "not recorded"])[1]
print(f"info    committed APK built from commit {commit(va)}, rebuilt one from {commit(vb)}")
differ = sorted(n for n in a.keys() | b.keys() if n != VCS and a.get(n) != b.get(n))
if differ:
    print(f"FAILED  {len(differ)} of {len(a)} files differ from the fresh build, e.g. " + ", ".join(differ[:5]))
    sys.exit(1)
print(f"ok      all {len(a) - (VCS in a)} files are identical to the fresh build's (signature files aside)")
PY
fi

[ $FAIL -eq 0 ] && echo "PASSED: releases/$NAME" || echo "FAILED: releases/$NAME"
exit $FAIL
