#!/bin/bash
# Installs a new version of the app over an older one, the way a phone receives an update,
# and checks that what the older version kept is still there.
#
#   tools/upgrade-check.sh <older.apk> <newer.apk> <output-dir>
#
# Needs: adb on the PATH, one emulator (or phone) attached that allows `adb root` – the
# test copies a document into the app's own folder – and ANDROID_HOME, for aapt2.
# Both APKs must be signed with the same key; Android refuses the update otherwise.
#
# Steps: uninstall the app; install the older APK; open tools' fixture basic.pdf in it, so
# that it is in the older version's list of recent documents; stop it; install the newer APK
# over it (`adb install -r`, which keeps the app's data); start the app; find basic.pdf in
# the list of recent documents on the start screen; tap it; the document must open.
# Screenshots of the three moments go to <output-dir>. Exit status 0 only if the installed
# version is the newer one, basic.pdf is listed, it opens ("Page 1 of 2") and the app did
# not crash.
set -u
OLD=$1; NEW=$2; OUT=$3
REPO=$(cd "$(dirname "$0")/.." && pwd)
PKG=io.github.legacylive88.simplepdfs
ACT=$PKG/$PKG.MainActivity
AAPT=$(ls -d "${ANDROID_HOME:-/opt/android-sdk}"/build-tools/*/aapt2 2>/dev/null | tail -1)
mkdir -p "$OUT"
FAIL=0
fail() { echo "FAILED: $*"; FAIL=1; }
wait_s() { adb shell "sleep $1" >/dev/null 2>&1; }
screen() { adb shell "uiautomator dump /data/local/tmp/ui.xml >/dev/null 2>&1; cat /data/local/tmp/ui.xml" | sed 's/></>\n</g'; }
texts() { screen | grep -oE 'text="[^"]+"' | head -"${1:-14}" | tr '\n' ' '; echo; }
installed() { adb shell dumpsys package $PKG | grep -oE "versionName=[^ ]+" | head -1 | cut -d= -f2 | tr -d '\r'; }
apk_version() { "$AAPT" dump badging "$1" 2>/dev/null | grep -oE "versionName='[^']+'" | cut -d"'" -f2; }

WANT_OLD=$(apk_version "$OLD"); WANT_NEW=$(apk_version "$NEW")
echo "older APK: $WANT_OLD, newer APK: $WANT_NEW"
adb root >/dev/null 2>&1
for i in $(seq 1 20); do [ "$(adb shell id -u 2>/dev/null | tr -d '\r')" = "0" ] && break; timeout 3 tail -f /dev/null; done
[ "$(adb shell id -u 2>/dev/null | tr -d '\r')" = "0" ] || { echo "adb root is not allowed on this device"; exit 2; }
adb shell am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS >/dev/null 2>&1
adb uninstall $PKG.test >/dev/null 2>&1; adb uninstall $PKG >/dev/null 2>&1

echo "install older: $(adb install "$OLD" 2>&1 | tail -1)"
[ "$(installed)" = "$WANT_OLD" ] || fail "the older version is not installed ($(installed))"
adb push "$REPO/pdfcore/src/test/resources/fixtures/basic.pdf" /data/local/tmp/basic.pdf >/dev/null 2>&1
OWNER=$(adb shell stat -c %u:%g /data/data/$PKG | tr -d '\r')
adb shell "mkdir -p /data/data/$PKG/files/t && cp /data/local/tmp/basic.pdf /data/data/$PKG/files/t/basic.pdf && chown -R $OWNER /data/data/$PKG/files && restorecon -R /data/data/$PKG/files" >/dev/null 2>&1
adb logcat -c
adb shell am start -W -a android.intent.action.VIEW -d "file:///data/data/$PKG/files/t/basic.pdf" -t application/pdf -n $ACT 2>&1 | grep -E "Status|Error"
wait_s 25
adb exec-out screencap -p > "$OUT/up-1-older-open.png"
echo "older version shows: $(texts)"
adb shell am force-stop $PKG
wait_s 2

echo "install newer over it: $(adb install -r "$NEW" 2>&1 | tail -1)"
[ "$(installed)" = "$WANT_NEW" ] || fail "the newer version is not installed ($(installed))"
adb shell am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n $ACT 2>&1 | grep -E "Status|Error"
wait_s 20
adb exec-out screencap -p > "$OUT/up-2-newer-start.png"
echo "newer version, start screen: $(texts 20)"
BOUNDS=$(screen | grep 'text="basic.pdf"' | grep -oE 'bounds="\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]"' | head -1)
echo "basic.pdf in the list at: ${BOUNDS:-nowhere}"
if [ -n "$BOUNDS" ]; then
  set -- $(echo "$BOUNDS" | grep -oE '[0-9]+' | tr '\n' ' ')
  adb shell input tap $(( ($1 + $3) / 2 )) $(( ($2 + $4) / 2 ))
  wait_s 25
  adb exec-out screencap -p > "$OUT/up-3-newer-open.png"
  SHOWN=$(texts 20)
  echo "newer version after the tap: $SHOWN"
  case "$SHOWN" in *'text="Page 1 of 2"'*) ;; *) fail "the document did not open" ;; esac
else
  fail "basic.pdf is not in the list of recent documents"
fi
CRASHES=$(adb logcat -d 2>/dev/null | grep -cE "FATAL EXCEPTION|AndroidRuntime: Process: $PKG")
echo "crashes: $CRASHES"
[ "$CRASHES" = 0 ] || { fail "the app crashed"; adb logcat -d | grep -A8 "FATAL EXCEPTION" | head -20; }
[ $FAIL = 0 ] && echo "upgrade check passed" || echo "upgrade check failed"
exit $FAIL
