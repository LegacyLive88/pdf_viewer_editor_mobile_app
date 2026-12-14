# Building and releasing

## Requirements

- JDK 21
- Android SDK with platform 36 and build-tools 36 (Android Studio installs these; so does the
  first Gradle run when licences are accepted)
- Nothing else: Gradle 8.14.3 comes with the wrapper, and all libraries are downloaded from
  Google's Maven repository and Maven Central.

| Setting | Value |
|---|---|
| Application ID | `io.github.legacylive88.simplepdfs` (debug builds add `.debug`) |
| minSdk / targetSdk / compileSdk | 24 (Android 7.0) / 36 / 36 |
| Android Gradle Plugin / Kotlin | 8.13.2 / 2.2.21 |
| Version | `versionCode` and `versionName` in `app/build.gradle.kts` |

> The application ID is permanent once the app is published anywhere: Android treats a different
> ID as a different app. Change it now if you want another one.

The library versions in `gradle/libs.versions.toml` are the ones the app was tested with.
Lint lists newer ones ("a newer version of … is available"); those notes are expected. Updating
is routine maintenance: change the version, run the test layers in [TESTING.md](TESTING.md).
Android Gradle Plugin 9 needs Gradle 9, so the two move together.

## Build

Debug build (installs next to a release build, signed with the local debug key):

```bash
./gradlew :app:assembleDebug
```

Release build:

```bash
./gradlew :app:assembleRelease
```

The APK is written to `app/build/outputs/apk/release/`. It is signed if a signing key is
configured (next section) and unsigned otherwise.

## Signing

Android only installs an update over an existing app if both are signed with the **same key**.
The release key is therefore the app's identity: keep the keystore file and its password
somewhere safe and backed up. If it is lost, existing users can only get a new version by
uninstalling first.

The key is never committed (`*.jks` and `keystore.properties` are in `.gitignore`).

**On your own machine** – put the keystore in the repository root and create
`keystore.properties` beside it:

```properties
storeFile=simplepdfs-release.jks
storePassword=…
keyAlias=simplepdfs
keyPassword=…
```

**In GitHub Actions** – add four repository secrets
(Settings → Secrets and variables → Actions):

| Secret | Value |
|---|---|
| `SIMPLEPDFS_KEYSTORE_BASE64` | the keystore file, base64-encoded |
| `SIMPLEPDFS_KEYSTORE_PASSWORD` | keystore password |
| `SIMPLEPDFS_KEY_ALIAS` | `simplepdfs` |
| `SIMPLEPDFS_KEY_PASSWORD` | key password |

To produce the base64 text:

```bash
base64 -w0 simplepdfs-release.jks
```

Environment variables of the same names (with `SIMPLEPDFS_KEYSTORE_FILE` pointing at the
keystore) take precedence over `keystore.properties`.

To create a new key:

```bash
keytool -genkeypair -keystore simplepdfs-release.jks -alias simplepdfs -keyalg RSA -keysize 2048 -validity 10950
```

### Which key signs the app

| Key | Certificate SHA-256 | Signed | Where it is |
|---|---|---|---|
| first key | not recorded | the APKs of 1.1.0 and 1.2.0 that were handed over outside the repository | with whoever kept it then; not on GitHub, not available to later builds |
| **release key since 14 December 2026** | `05705547e23e336a0b12a045a3ef6e0b7ccbae734f1317d681a26212dc6cee32` | `releases/LegacysSimplePDFs-1.2.0.apk` and every version after it | handed to the owner on 14 December 2026; not on GitHub |

**Decision (14 December 2026):** the first key was not available when 1.2.0 was to be built
into the repository – it had never been put into the GitHub secrets (CI's APKs were all
unsigned) – so a new key was made, at the owner's choice, in place of a debug build or an
unsigned APK. What that costs: a phone that has a 1.1.0 or 1.2.0 signed with the first key
cannot take the new APK as an update. Android refuses it ("App not installed", or "package
conflicts with an existing package"); the old one has to be uninstalled first, and with it
goes its list of recent documents (the documents themselves are files of their own and stay).
From this APK on, every version must be signed with the new key, or the same thing happens
again. `releases/release-cert.sha256` holds its certificate, and
`tools/check-release-apk.sh` fails for an APK signed with anything else.

Keep the keystore file and `keystore.properties` (which holds its password) together, in a
password manager or another backed-up place outside the repository. To let CI sign, put them
into the four secrets above.

## Continuous integration

`.github/workflows/android.yml` is written to be sparing with Actions minutes:

| Job | Runs | Does |
|---|---|---|
| `test` | push to `main`, tags `v*`, manual | JVM tests, lint (both modules), cross-validation of written PDFs |
| `build` | after `test` | release APK as a build artifact; attached to a GitHub release for tags |
| `device-test` | tags `v*`, or manual with the box ticked | the on-device suite in two emulators: Android 7.0 (the oldest supported) and Android 14 |

Pull requests are **not** built automatically; the workflow file says how to switch that on.

State of the workflow: `test` and `build` ran on GitHub and passed from the merge of pull
request #1 up to version 1.1 (pull request #3). **The two runs since – the merges of pull
requests #4 and #5 – failed in `test`, at the cross-check**, so `build` did not run and CI has
no APK of 1.2.0. They failed for two different reasons:

- *#4:* the engine tests were taken from Gradle's build cache (`:pdfcore:testDebugUnitTest
  FROM-CACHE` – the engine had not changed), so they did not run, wrote none of the files the
  cross-check reads (`pdfcore/build/test-artifacts` is not an output Gradle caches), and the
  script stopped with "No artifacts found". A fault of the workflow, not of the app.
- *#5 (version 1.2.0):* the measurement of covered tick boxes in PDFium – 58 % of a box's
  line left beside the patch where 75 % is asked – which is the figure TESTING.md (3.
  Cross-check → What renderers make of a patch) gives for a patch written as a plain
  rectangle, and the way it foresaw that check would fail: with a newer PDFium, which an
  unpinned `pip install pypdfium2` brings. How it stands with the PDFium of today is in
  TESTING.md under the same heading.

Neither is about the build itself; the APK in `releases/` was built locally (next
section). `device-test` has not been run on GitHub yet – the same suite was run by hand on
emulators instead (see [TESTING.md](TESTING.md)) – so expect to give it a first manual run
(Actions → Android → Run workflow, box ticked) before relying on it for a tag. Runs cost
Actions minutes; when the account has none left, nothing runs, and the APK is built locally.

Lint is part of the `test` job and fails it on errors:

```bash
./gradlew :pdfcore:lintDebug :app:lintDebug
```

It is expected to report no errors and only the "newer version available" notes.

## Releasing a version

1. Raise `versionCode` (must increase with every release) and `versionName` in
   `app/build.gradle.kts`.
2. Run the tests (see [TESTING.md](TESTING.md)). With the signing key on your machine and a
   phone or emulator attached, the device suite can be run against the release build itself:

   ```bash
   ./gradlew -PtestRelease :app:connectedReleaseAndroidTest
   ```

3. Check that the new APK installs over the previous release and keeps what it kept – the
   list of recent documents – on an emulator that allows `adb root` (it exits with 0 only
   if the document is still listed and opens, and the app did not crash):

   ```bash
   tools/upgrade-check.sh dist/LegacysSimplePDFs-1.1.0.apk dist/LegacysSimplePDFs-1.2.0.apk build/upgrade-check
   ```

   The previous release is the one in `releases/` before it is replaced (step 4), or can be
   taken from the commit that added it, for example:

   ```bash
   mkdir -p dist && git show <commit>:releases/LegacysSimplePDFs-1.2.0.apk > dist/LegacysSimplePDFs-1.2.0.apk
   ```

   Both must be signed with the same key. 1.2.0 in `releases/` is the first signed with the
   current key; it cannot be installed over the 1.1.0 or 1.2.0 of the first key (Signing →
   Which key signs the app), so the first upgrade to check is the one to the next version.

4. Put the signed APK into `releases/` in place of the previous one, record its checksum, and
   check it (next section):

   ```bash
   git rm -q releases/LegacysSimplePDFs-*.apk releases/LegacysSimplePDFs-*.apk.sha256
   ```

   ```bash
   cp app/build/outputs/apk/release/app-release.apk releases/LegacysSimplePDFs-1.3.0.apk
   ```

   ```bash
   (cd releases && sha256sum LegacysSimplePDFs-1.3.0.apk > LegacysSimplePDFs-1.3.0.apk.sha256)
   ```

   ```bash
   tools/check-release-apk.sh --rebuilt app/build/outputs/apk/release/app-release.apk
   ```

   Then bring `releases/README.md` up to date (version, commit, size, checksum, what was run).

5. Tag and push:

   ```bash
   git tag v1.2.0
   ```

   ```bash
   git push origin v1.2.0
   ```

   CI runs the tests (including the device suite, on an emulator), builds the APK – signed if
   the four secrets are set – and attaches it to a GitHub release. Without CI, build locally
   with `./gradlew :app:assembleRelease`.

## The APK in the repository

`releases/` holds the APK of the current version, ready to install: open the file on GitHub
on the phone and tap *Download* (or "View raw"). Beside it are its SHA-256 checksum, the
fingerprint of the certificate it must be signed with (`release-cert.sha256`) and a
`README.md` that says what it was built from and what was run on it.

Decisions and assumptions:

- **In the repository, because asked for.** Until 14 December 2026 built APKs were handed over
  outside the repository (`dist/`, ignored by git) and attached to GitHub releases by CI. The
  owner asked for the APK in the repository, where it can be downloaded without CI – which
  matters when the account has no Actions minutes left. `dist/` stays ignored: it is where
  local copies of older releases go for `tools/upgrade-check.sh`.
- **One APK in the tree, the current one.** A new version replaces the previous APK (Releasing
  a version, step 4), so there is never a question which file to download. The older ones stay
  in git history, which is where they would be in any case: deleting a file from the tree does
  not make a clone smaller. Each release adds about 11 MB to the history for good. If that
  ever matters more than having the APK beside the sources, GitHub releases (which do not need
  Actions minutes to create by hand) are the alternative.
- **Only release-signed APKs.** A debug build installs as a different app
  (`io.github.legacylive88.simplepdfs.debug`) and is debuggable; an unsigned one cannot be
  installed at all. `tools/check-release-apk.sh` refuses both.
- **The APK is what the sources build.** It is built with `./gradlew :app:assembleRelease`
  from a commit of `main` and signed by the build (Signing), not changed afterwards.
  `check-release-apk.sh --rebuilt` compares every file inside it with a fresh build of the
  current sources; with shrinking off and the same toolchain they come out identical. The
  commit an APK was built from is recorded inside it
  (`META-INF/version-control-info.textproto`) and in `releases/README.md`.

What `tools/check-release-apk.sh` checks is listed at the top of the script and in
[TESTING.md](TESTING.md) (5. The APK in the repository).

## Installing the APK on a phone

Copy the APK to the phone (or download it there – from `releases/` on GitHub), tap it, and
allow "install unknown apps" for the app you opened it from when Android asks. To put it on a
connected phone from a computer:

```bash
adb install -r releases/LegacysSimplePDFs-1.2.0.apk
```

If Android says "App not installed" or that the package conflicts with an existing one, a copy
signed with another key is installed – the first key's 1.1.0 or 1.2.0 (Signing → Which key
signs the app). Uninstall it and install again; its list of recent documents is lost, the
documents are not.

## Size and minification

The release APK is about 10.8 MB (version 1.2.0; 1.1.0 was 10.7 MB, 1.0.1 10.5 MB). Roughly: 4.6 MB code
(the PDF library, AndroidX, Material, Kotlin), 2.8 MB fonts that are written into edited
PDFs, 1.6 MB character maps and font metrics of the PDF library, 1.5 MB resources.

**Code shrinking (R8) is switched off** (`isMinifyEnabled = false` in `app/build.gradle.kts`).
With it on the APK would be about a third smaller (measured for version 1.0.1: 7.0 MB instead
of 10.5 MB), but the on-device test suite cannot run
against the release build: the tests share library code with the app (Kotlin, AndroidX), and
R8 removes or renames what the app itself does not use, so the tests crash on start with
`NoSuchMethodError`. A release that no device test can exercise was judged a bad trade for
3.5 MB. Unshrunk, the release build is the same code as the debug build, signed with the
release key, and the whole device suite runs against the very APK that ships:

```bash
./gradlew -PtestRelease :app:connectedReleaseAndroidTest
```

To switch shrinking on later: set `isMinifyEnabled` and `isShrinkResources` to `true`; the
rules the app itself needs are already in `app/proguard-rules.pro` and
`pdfcore/consumer-rules.pro`. Then either add keep rules for everything the device tests use
from the libraries, or accept that the shrunk APK is checked by hand – and check it by hand,
on a phone, before every release.

**Bouncy Castle is left out** (`pdfcore/build.gradle.kts`). The PDF library declares this
large cryptography library (2 MB in the unshrunk APK) as a dependency, but only two of its
classes use it, both for PDFs encrypted for the holder of a certificate. Such files cannot be
opened by this app in any case, because Android's renderer cannot decrypt them. Password-
encrypted files use Android's own cryptography. If certificate encryption is ever to be
supported, remove the exclusion and add Bouncy Castle's licence to the notices.

## Third-party components

| Component | Licence | Used for |
|---|---|---|
| PdfBox-Android 2.0.27.0 | Apache 2.0 | reading and writing PDF structure |
| Liberation Fonts 2.1.5 | SIL Open Font License 1.1 | text written into PDFs |
| DejaVu Sans 2.37 | Bitstream Vera / public domain | fallback for symbols |
| AndroidX, Material Components, Kotlin, kotlinx.coroutines | Apache 2.0 | app framework |

All of these allow free and commercial distribution. What they ask for is that their licence
texts travel with the app, which they do: **About → Open-source licences** shows them.

| File | Contents |
|---|---|
| `app/src/main/assets/licenses/THIRD_PARTY_NOTICES.txt` | notices and licences of the libraries |
| `pdfcore/src/main/assets/fonts/LICENSE.txt` | licences of the bundled fonts |

**When a library is added, removed or updated**, bring `THIRD_PARTY_NOTICES.txt` up to date
(the library's `LICENSE` and `NOTICE` files are inside its jar under `META-INF/`).
`OpenSourceNoticesTest` fails if a library in the version catalog has no entry.
