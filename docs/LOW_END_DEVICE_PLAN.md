# Low-end Android compatibility work

This branch is an experimental research track for improving ValDroid's startup reliability and measuring whether lower-memory Android devices can run it.

## Baseline

- Upstream: https://github.com/udarmolota/ValDroid
- Fork: https://github.com/knox47100-dotcom/ValDroid
- Starting point: upstream `main` at `ad0da59e8a58412043e9f39283c7a8a8c589a055`
- Upstream release represented by this source tree: 0.2.1
- Device under test: POCO C71, Unisoc T615, 3 GB physical RAM (+ 3 GB memory extension reported by owner)
- Important constraint: memory extension is storage-backed swap/zRAM behavior and must not be counted as 6 GB of physical RAM.

## Goals

1. Make startup failures diagnosable from logs, with a clear distinction between launcher failure, Unity player initialization failure, graphics-driver failure, and low-memory process termination.
2. Measure peak and steady-state memory use before attempting optimizations.
3. Add safe, reversible low-memory profiles only where the code and Unity APIs support them.
4. Improve Mali compatibility without breaking devices that already work.
5. Keep the original engine paths and settings available as fallbacks.

## Known upstream constraints and reported problems

- Upstream README lists Android 11+, ARM64, 8 GB RAM and about 6 GB free storage as minimum requirements. A 3 GB physical-RAM device is therefore outside the supported baseline; successful launch is an experiment, not a promise.
- Upstream describes Valheim as GPU-heavy on the native engine and CPU-heavy on the Box64 engine.
- Upstream reports that the first launch builds shader caches and can take longer.
- Upstream release 0.2.1 pins native-engine-compatible Valheim 1.0.21 because a newer Unity game update could not initialize on that native player.
- Issue #24 reports crashes during some mod installations and mods not appearing in-game: https://github.com/udarmolota/ValDroid/issues/24
- Issue #19 reports keyboard text input failure on an Exynos/Mali device: https://github.com/udarmolota/ValDroid/issues/19
- Issue #11 documents duplicated gamepad input on an earlier build: https://github.com/udarmolota/ValDroid/issues/11

## Initial code observations

- `NativeUnityActivity` already forwards Android low-memory callbacks to Unity using `onTrimMemory(...Critical)`.
- `GameLauncher` already writes a launch configuration and preserves launcher logs across launches. We should extend this diagnostic path rather than add a second logging system.
- `NativeEngine.prepare(...)` builds/extracts native-engine data before starting the Unity activity. This is a key startup and storage-I/O path to profile.
- The Unity player runs in a separate Android process (`:unity`), so diagnostics must capture both launcher and Unity-process failures.

## Evidence from the user's existing Valheim ZIP (2026-12-08)

- Archive: `Download/1DM/Compressed/Valheim-apkvision.zip`; size reported by Termux: 3.8 GB.
- `unzip -t` completed with `No errors detected in compressed data`.
- `steam_appid.txt`: `892970` (Valheim).
- `valheim_Data/globalgamemanagers` begins with `6000.0.75f1`; this is the authoritative Unity player/build version found in the serialized game data.
- `UnityPlayer.so` contains a stray `2018.3.0a1` string, but this is not the game's active Unity version; do not use it for compatibility decisions.
- `valheim_Data/boot.config` build GUID: `35e36612996e42abab39197762489a2d`.
- The upstream `downloads/known_good.json` currently pins Valheim `1.0.21`, Steam build `26249040`, manifest `4702704970510748940`, Unity `6000.0.75f1`. The user's ZIP matches the known-good Unity version, but the game's exact Steam build/version is not yet proven from the extracted strings alone.
- Upstream `SteamDownloadSpike.java` documents that the 2026-11-26 update moved Valheim to Unity `6000.0.85f1`, which fails to initialize with the bundled `6000.0.75f1` native player. This supports version mismatch as a startup cause for newer builds, but does not establish the cause of this user's earlier red-splash crash.
- The 3.8 GB ZIP is a Linux x86_64 game package (contains `valheim.x86_64` and `UnityPlayer.so`), not an Android APK. The separate 9.2 MB file at `Download/Valheim-apkvision.zip` failed ZIP central-directory validation and must not be treated as a valid game archive.

## Test protocol

For each test, record:
- exact APK version and build/commit ID;
- Valheim game build and engine path (Native or Box64);
- Android version, SoC, GPU renderer and physical RAM;
- free internal storage before launch;
- graphics preset, render scale, FPS cap, Vulkan compatibility setting and mods enabled;
- whether the app closes, freezes on the logo, reaches the menu, or enters a world;
- launcher log and Android logcat around the failure;
- memory (PSS/RSS) and temperature at launch, menu, and after 10 minutes where measurable.

Do not delete game data or saves during diagnosis. Export/backup saves before changing engines or game files.

## Planned milestones

### M0 — Reproducible baseline
Collect a clean, trusted build and game version; capture logs from first launch and subsequent launch. Verify the APK signature and avoid modified repacks.

### M1 — Startup diagnosis
Trace the path from instance validation through data archive creation, process launch, Unity initialization, graphics initialization and first scene. Improve error reporting only after identifying the missing diagnostic.

### M2 — Memory profiling
Measure launcher and Unity process memory separately. Identify large allocations, duplicate buffers, archive extraction peaks and caches. Do not lower requirements or claim compatibility without repeatable measurements.

### M3 — Conservative low-memory profile
Prototype reversible settings (resolution/render scale, texture tier, FPS cap, optional background pause) and verify each against memory, stability and thermal behavior. Avoid undocumented system-property tweaks.

### M4 — Mali compatibility
Reproduce driver-specific failures and test the existing Vulkan compatibility policy before changing renderer defaults.

### M5 — Regression testing
Run automated build/tests and maintain a device/result matrix. Keep changes isolated in small commits.

## Safety and scope

This fork does not include Valheim game files. Use a legally obtained game copy and trusted upstream releases. This branch is not yet a compatible replacement APK; it is a development plan until code changes are built and tested on real devices.


## Implemented engineering change — native startup preparation hardening

Commit: `dc78daf8739b53dffeba323d489e8e0d3981f017`

Changes in `NativeEngine.java`:

- Native Unity player assets are now streamed into the stored ZIP in two passes (CRC then write), instead of loading each complete asset into a byte array. This removes a potentially large transient heap allocation during archive preparation.
- The generated data archive is checked for a valid ZIP central directory and the three required Unity entries before it can be mounted.
- A cached archive that fails validation is rebuilt instead of being trusted solely because its timestamp stamp matches.
- New archives are built as temporary files and validated before replacing the previous archive. The previous archive is kept as a backup until the replacement succeeds.
- Missing or empty core Unity data files and unreadable data directories now fail early with an actionable exception instead of silently producing an incomplete archive.
- Mono override extraction is staged in a separate directory and swapped into place only after all files are copied and checked. Failed extraction leaves the previous override directory intact.
- Mono runtime configuration is now required and checked before the native Unity activity is launched; recursive copy failures are no longer silently ignored.
- Mono `etc/` preparation is now transactional too: the complete tree is copied and patched in `etc.tmp`, checked for the required Android library mappings, and only then swapped into place. A failed staging/copy/rewrite preserves the previous live config.
- All three transactional replacements (managed overrides, Unity data archive, and Mono `etc/`) now recover a valid `.bak` if the app/process was interrupted after moving the live directory/archive aside but before installing the staged replacement. This closes a power-loss/process-kill gap in the earlier rollback design.
- Backup cleanup after a successful managed-override or Mono-config swap is best-effort; failure to remove an obsolete backup no longer turns a successful preparation into a launch failure.
- Added JVM tests for Unity SerializedFile target-platform detection: Linux 64-bit little-/big-endian headers, Android headers, old format versions, truncated headers, and non-printable version strings.
- The Android CI workflow now runs `testDebugUnitTest` before assembling the APK on `low-end-device-lab`, syntax-checks the native build shell/Python scripts, and verifies the expected prepared Unity/Party outputs exist before enabling the native Gradle module.
- The launcher records total/available system RAM, Android low-memory state, launcher PSS, and free storage immediately before native preparation begins.
- The separate Unity process records its own PSS, Java heap use/cap, system available RAM, and trim-memory events at player startup and when Android signals memory pressure. This helps identify whether the process is killed under memory pressure rather than failing during an earlier preparation step.

## Build automation for this branch

Commit: `e8f0ec81416f55a62708dccfa8e6015bfc43c9ba`

- The existing Android APK workflow now runs on pushes to and pull requests targeting `low-end-device-lab`, rather than silently ignoring this development branch.
- Pushes compile the lightweight launcher by default. A manual Actions run can also check `build_native_engine` to prepare and compile the experimental Unity-native module; setting the repository variable `NATIVE_ENGINE=true` enables it on pushes too.
- The first push workflow run has not appeared in the GitHub Actions query yet. Build status is therefore pending, not passed.

### Validation status

- Source-level checks confirmed the intended streaming, cache validation, staged extraction, and backup paths are present on this branch.
- No GitHub Actions workflow ran for this commit; the repository returned no push workflow runs.
- This environment has not run the Android Gradle build or device tests. The change is committed but is **not yet build-verified or runtime-verified**.
- This work reduces avoidable preparation-time memory spikes and prevents several incomplete/corrupt preparation states. It does not prove that Unity itself can run within 3 GB physical RAM, nor does it claim to fix a later native/GPU crash.

## Follow-up engineering pass — recovery, diagnostics and regression tests

Latest changes on this branch:

- Interrupted replacement recovery was added for `Managed/`, `data.zip`, and Mono `etc/`: if the process dies after moving the old live copy to `.bak`, the next launch restores the previous valid copy rather than deleting the only remaining copy.
- Obsolete backup cleanup after successful managed-override and Mono-config replacement is now best-effort, so a cleanup failure does not turn a completed preparation into a failed launch.
- Added JVM tests for the Unity SerializedFile target-platform header parser, covering both byte orders, Android-vs-Linux targets, old format versions, truncation, and invalid version bytes.
- Added launcher-side resource snapshots before preparation (physical/available RAM, low-memory flag, launcher PSS, and free game storage).
- Added Unity-process snapshots at player startup and Android memory-trim callbacks (process PSS, Java heap use/cap, system available RAM, and trim level).
- Native preparation now logs the start, completion duration, output size, and exact failing stage for Managed overrides, the Unity data archive, and Mono config. This gives a useful last-success marker when startup exits before the player window appears.
- The Unity activity logs before player construction, after the Unity player is constructed, and after its view is attached, including process PSS snapshots. A Java-side construction exception is recorded before it is rethrown.
- The SerializedFile header parser now rejects null/oversized input buffers and invalid endian markers rather than interpreting malformed headers as big-endian. Three regression cases were added. ZIP archive validation now streams the required Unity metadata entries and checks their actual byte counts and CRC32 values; a regression test corrupts a stored entry and verifies rejection. The suite now has ten JVM tests.
- Manual GitHub Actions dispatch now exposes a `build_native_engine` boolean (default on). Selecting it downloads the Unity Android Support package and PlayFab Party archive, prepares `unity/prepared`, runs JVM tests, and builds the APK with the native Unity player included. Ordinary pushes still use the lightweight launcher-only build unless the repository variable `NATIVE_ENGINE=true` is configured.
- Release signing no longer makes the entire workflow fail when signing secrets are absent: it emits a warning and uploads the release APK unsigned. Debug APK upload remains available.

### How to request a native-engine CI build

1. Open the repository's Actions tab and select **Build ValDroid APK**.
2. Choose **Run workflow** on branch `low-end-device-lab`.
3. Leave `build_native_engine` checked and start the run. The workflow downloads the Unity/Party build inputs on GitHub's runner; it does not consume the phone's data plan.
4. Download the `valdroid-debug-0.2.1` artifact after the build succeeds (the APK inside is named `valdroid-debug-0.2.1-native.apk`). The release artifact may be unsigned if repository signing secrets are not configured.

The Actions query currently returns no runs for this branch. The workflow changes are committed, but a native APK is not available until a run completes successfully.

The branch was 23 commits ahead of its upstream base and 0 behind at the last comparison before this documentation refresh. The source checks above confirm these code and workflow changes are present. GitHub Actions has not yet returned a workflow run for the recent commits, so the JVM tests and APK build remain unverified until CI reports a result. No test has been run on the POCO C71. These diagnostics are intended to make that device test informative; they do not lower Unity's RAM requirement or guarantee a successful launch.
