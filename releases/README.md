# Legacy's Simple PDFs – the APK to install

**[LegacysSimplePDFs-1.2.0.apk](LegacysSimplePDFs-1.2.0.apk)**

| | |
|---|---|
| Version | 1.2.0 (versionCode 4) – what is in it: [README](../README.md#what-it-does) |
| Application ID | `io.github.legacylive88.simplepdfs` |
| Android | 7.0 (API 24) or newer |
| Size | 10,831,414 bytes (10.8 MB) |
| SHA-256 | `bf4b53148ad5af3dcef2c479aa724623bca08154f69fe782eb3617648fae729a` ([.sha256](LegacysSimplePDFs-1.2.0.apk.sha256)) |
| Built from | commit `dcdd9ce` on `main` (the merge of pull request #5), on 14 December 2026, with `./gradlew :app:assembleRelease` – JDK 21.0.13, Gradle 8.14.3, Android Gradle Plugin 8.13.2, build-tools 36.0.0 |
| Signed with | the release key made on 14 December 2026 (APK Signature Scheme v2); certificate SHA-256 `05705547e23e336a0b12a045a3ef6e0b7ccbae734f1317d681a26212dc6cee32` ([release-cert.sha256](release-cert.sha256)) |

## Installing it

1. On the phone, open this folder on GitHub, tap the APK, then **Download** (or "View raw").
2. Open the downloaded file (from the notification or the *Downloads* app).
3. When Android asks, allow installing apps from the app you opened it with, and install.

## If Android will not install it

"App not installed", or "the package conflicts with an existing package", means a copy of the
app signed with another key is already on the phone – the 1.1.0 or 1.2.0 that was handed
over before this APK was kept here. Android only replaces an app with one signed by the same
key, and this APK is signed with a new one ([why](../docs/BUILD_AND_RELEASE.md#which-key-signs-the-app)).

Uninstall the old copy (Settings → Apps → Legacy's Simple PDFs → Uninstall), then install
this one. What is lost is the old copy's list of recent documents; the documents themselves,
and every change saved into them, are files of their own and stay. Every later version will be
signed with the same key as this one and will install over it.

A debug build, if one is installed, is a different app (`….debug`) with the same name; it can
stay beside this one.

## What was run on it

| | Result |
|---|---|
| Engine tests (`:pdfcore:testDebugUnitTest`) | 377 of 377 |
| App tests (`:app:testDebugUnitTest`) | 242 of 242 |
| Lint, both modules | no errors (13 notes that newer library versions exist) |
| [`tools/check-release-apk.sh`](../tools/check-release-apk.sh) `--rebuilt` | passed: the release of 1.2.0, signed with the release key, not debuggable, checksum as recorded, and all 1055 files inside it identical to a build of the same commit made from nothing |
| [`tools/check-release-apk-selftest.sh`](../tools/check-release-apk-selftest.sh) | 14 of 14 – the check fails every wrong APK it is given |
| Cross-check with other PDF software | 356 files checked; fails on 12 lines of tick boxes in the newest PDFium, as it did on GitHub on 10 December – a finding about how a cleared box looks in that renderer, not about this build ([TESTING.md](../docs/TESTING.md#what-renderers-make-of-a-patch)) |
| Device tests | **not run on this APK** – it was built where no emulator can run. Its app and engine code are those of the signed 1.2.0 that passed 45 of 45 on Android 7.0, 14 and 16; it differs from that one in the key it is signed with ([TESTING.md](../docs/TESTING.md#where-the-suite-has-been-run)) |

So install it on a phone and try it before handing it on.

## Checking a copy

On a computer with the Android SDK, from the repository:

```bash
tools/check-release-apk.sh
```

Anywhere else, compare the SHA-256 of the downloaded file with the one above:

```bash
sha256sum LegacysSimplePDFs-1.2.0.apk
```

## How this folder is kept

One APK, the current version's. A new version replaces it; older ones stay in the git
history. How to put a new one here: [BUILD_AND_RELEASE.md → Releasing a version](../docs/BUILD_AND_RELEASE.md#releasing-a-version),
and the reasons: [→ The APK in the repository](../docs/BUILD_AND_RELEASE.md#the-apk-in-the-repository).
