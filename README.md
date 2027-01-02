<div align="center">
<img src="artwork/launcher-icon.png" width="80" alt="Wavefold Converter">
<h1>Wavefold Converter</h1>
<p>Convert your audio on your device.</p>
</div>

[English](README.md) · [Português (Brasil)](docs/pt-BR/README.md)

A standalone Android audio converter from WavefoldApp. No music service, account,
or broad storage permission is needed. Conversion is fully offline. Optional update checks use the official GitHub repository only.

## Development features
- Select several MP3 or FLAC documents and choose an on-device output folder.
- Convert MP3 to 24-bit FLAC or FLAC to MP3 (up to 320 kbps).
- Preserve supported tags and embedded artwork; verify the result before export.
- Never overwrite an existing file. The optional name-only skip prevents duplicates by filename; otherwise the local provider can choose a numbered filename.
- A queue with embedded cover art, track title, artist, individual progress and a clear distinction between pending, completed and unsuccessful tracks.
- Background conversion starts explicitly from the app and continues when you leave its screen. The foreground service displays progress and a cancel action in its notification when permitted.
- Wavefold-native Foundation UI with floating navigation, animated progress and selectable light/dark/system appearance.
- Shared batch progress keeps the queue and foreground notification in sync.
- Choose a destination folder independently, even before adding tracks; the selected local folder is remembered. Optional Wavefold library destination uses that explicitly selected local folder and organizes output by album artist/album, without overwriting originals.
- Less CPU effort for lossless FLAC compression and direct local document reading when supported, without intentionally reducing the decoded audio quality.

By default, conversion starts directly without scanning or comparing the destination library.
An indexed, batch-local SQLite work queue claims bounded groups of files.
One to four private encoder processes are selected according to CPU, RAM,
temperature, power-saving mode and free scratch space. Exports are serialized
and the Android local document provider chooses an available filename if occupied.
The optional “Skip existing files” switch builds a fresh SQLite index of filenames
in the selected folder and subfolders. Exact names and numbered copies are skipped
automatically before encoding when possible. Names are not audio identities; different
recordings with the same name can also be skipped. The initial directory walk takes
time on large libraries.
No existing file is overwritten. Pause completes all already claimed conversions
before suspending; waiting files can still be removed. Unconverted results can
be collapsed or removed from the queue individually or as a group after the batch.
The same section distinguishes an occupied name, same input format, and failures.
Deleting unconverted originals is a separate manual action with a permanent-deletion
warning: no successful output is assumed.

Original files are kept by default. An explicit, per-batch FLAC cleanup option
removes a selected original only after its new MP3 has been written, validated,
and compared byte-for-byte against the staged MP3. A manual cleanup action is
also available individually or in bulk for successfully converted tracks in the current queue. Source
and output must still have reliable unchanged stamps and writable permissions;
otherwise the original is kept. No pre-existing recording triggers automatic deletion.
This permanently removes lossless audio; MP3 is lossy.

MP3 is lossy. Converting MP3 to FLAC cannot restore discarded audio information.
Multichannel audio cannot be silently downmixed to MP3. Format-specific or
proprietary metadata may not transfer. Running conversions are service-owned rather than tied to the Activity, but force-stop, an OS termination, device restart or Android's foreground service time limits can interrupt a batch; automatic recovery after process death is not guaranteed. Completed files remain. Actual Android conversion, notification behavior and document providers still require testing on physical devices.

The dedicated Settings → About screen shows the installed version and project link. Settings → Updates checks GitHub for new compatible releases, can notify once per version, and downloads only after you tap Download. The app verifies SHA-256, package name, version code and the Converter signing certificate before opening Android’s installer. You can disable automatic checks or include beta releases. No audio is uploaded.

## Development
JDK 21, Android SDK 37, Gradle wrapper. Run:

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:lintRelease :app:assembleDebug :app:assembleRelease
python3 -m unittest discover -s .github/scripts -p 'test_*.py'
python3 native/converter/test-fixtures.py
```

The native converter is FFmpeg 8.0.4 + LAME 3.100, built for arm64-v8a,
armeabi-v7a, and x86_64. See [reproducible build instructions](native/converter/README.md)
and the bundled native license notices. It reuses Wavefold's converter and metadata
code with GPLv3 licensing; the Wavefold player is separately maintained.
No music is included; tests use synthetic silence and generated artwork.

Development belongs in `dev`; stable releases are reviewed in `main`. See [CI, Dependabot and release setup](docs/en/RELEASES.md).
