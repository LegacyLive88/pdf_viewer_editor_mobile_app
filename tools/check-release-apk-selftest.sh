#!/bin/bash
# Tests tools/check-release-apk.sh itself: it must pass the APK in releases/ and fail each of a
# set of wrong ones, for the reason that makes it wrong. Nothing in the repository is changed;
# every case is a copy of the parts the check reads, in a temporary folder.
#
#   tools/check-release-apk-selftest.sh [<debug.apk>]
#
# <debug.apk> (from ./gradlew :app:assembleDebug) adds the cases "a debug build in place of
# the release" and "--rebuilt against an APK built from other code". Needs what
# check-release-apk.sh needs. Exit status 0 only if every case comes out as expected.
set -u
REPO=$(cd "$(dirname "$0")/.." && pwd)
DEBUG_APK=${1:-}
TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
REL=$(find "$REPO/releases" -maxdepth 1 -name '*.apk' | head -1)
[ -n "$REL" ] || { echo "no APK in releases/"; exit 2; }
NAME=$(basename "$REL")
PASS=0; FAILS=0

# A copy of what the check reads: the script, the build file, releases/.
setup() {
    local d="$TMP/$1"; mkdir -p "$d/tools" "$d/app" "$d/releases"
    cp "$REPO/tools/check-release-apk.sh" "$d/tools/"
    cp "$REPO/app/build.gradle.kts" "$d/app/"
    cp "$REPO/releases/release-cert.sha256" "$REPO/releases/$NAME.sha256" "$d/releases/"
    cp "$REL" "$d/releases/"
    echo "$d"
}
# expect <case> <pass|fail> <text the output must contain> -- <check arguments>
expect() {
    local name=$1 want=$2 text=$3; shift 4
    local out rc; out=$(bash "$D/tools/check-release-apk.sh" "$@" 2>&1); rc=$?
    local got=pass; [ $rc -ne 0 ] && got=fail
    if [ "$got" = "$want" ] && echo "$out" | grep -qF -- "$text"; then
        local verb=passes; [ "$want" = fail ] && verb=fails
        echo "ok      $name: $verb, \"$text\""; PASS=$((PASS + 1))
    else
        echo "FAILED  $name: expected to $want with \"$text\"; it ${got}ed:"; echo "$out" | sed 's/^/          /'
        FAILS=$((FAILS + 1))
    fi
}

D=$(setup good)
expect "the APK in releases/" pass "PASSED" --

D=$(setup tampered)
python3 -I - "$D/releases/$NAME" <<'PY'
import struct, sys, zipfile
path = sys.argv[1]
with zipfile.ZipFile(path) as z:
    h = z.getinfo("classes.dex").header_offset
with open(path, "r+b") as f:
    # The local header's own name and extra lengths (zipalign pads the extra field there).
    f.seek(h + 26); n, e = struct.unpack("<HH", f.read(4))
    off = h + 30 + n + e + 100      # a byte well inside the entry's data
    f.seek(off); b = f.read(1); f.seek(off); f.write(bytes([b[0] ^ 0xFF]))
PY
expect "one byte of classes.dex changed" fail "signature does not verify" --
expect "one byte of classes.dex changed (checksum)" fail "not the one in releases/" --

D=$(setup other-key)
echo "0000000000000000000000000000000000000000000000000000000000000000" > "$D/releases/release-cert.sha256"
expect "signed with a key other than the recorded one" fail "not the release certificate" --

D=$(setup no-checksum)
rm "$D/releases/$NAME.sha256"
expect "checksum file missing" fail ".sha256 is missing" --

D=$(setup misnamed)
mv "$D/releases/$NAME" "$D/releases/LegacysSimplePDFs-0.9.0.apk"
mv "$D/releases/$NAME.sha256" "$D/releases/LegacysSimplePDFs-0.9.0.apk.sha256"
expect "named after another version" fail "should be $NAME" --

D=$(setup version-moved-on)
sed -i -E 's/^( *versionCode *= *)[0-9]+/\1999/' "$D/app/build.gradle.kts"
expect "build file has moved on to another versionCode" fail "not 999/" --

D=$(setup two-apks)
cp "$D/releases/$NAME" "$D/releases/LegacysSimplePDFs-0.9.0.apk"
expect "two APKs in releases/" fail "holds 2 APKs" --

D=$(setup empty)
rm "$D/releases/$NAME"
expect "no APK in releases/" fail "holds 0 APKs" --

if [ -n "$DEBUG_APK" ]; then
    D=$(setup debug-build)
    cp "$DEBUG_APK" "$D/releases/$NAME"
    (cd "$D/releases" && sha256sum "$NAME" > "$NAME.sha256")
    expect "a debug build in place of the release" fail "a debug build ends in .debug" --
    expect "a debug build in place of the release (debuggable)" fail "the APK is debuggable" --
    expect "a debug build in place of the release (signer)" fail "not the release certificate" --

    D=$(setup rebuilt-differs)
    expect "--rebuilt against an APK built from other code" fail "differ from the fresh build" -- --rebuilt "$DEBUG_APK"
    D=$(setup rebuilt-same)
    expect "--rebuilt against the APK itself" pass "are identical to the fresh build" -- --rebuilt "$REL"
fi

echo "$PASS passed, $FAILS failed"
[ $FAILS -eq 0 ]
