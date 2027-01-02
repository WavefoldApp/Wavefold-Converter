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
- Never overwrite an existing file. Occupied destination names are skipped rather than suffixed.
- A queue with embedded cover art, track title, artist, individual progress and a clear distinction between pending, completed and unsuccessful tracks.
- Background conversion starts explicitly from the app and continues when you leave its screen. The foreground service displays progress and a cancel action in its notification when permitted.
- Wavefold-native Foundation UI with floating navigation, animated progress and selectable light/dark/system appearance.
- Shared batch progress keeps the queue and foreground notification in sync.
- Choose a destination folder independently, even before adding tracks; the selected local folder is remembered. Optional Wavefold library destination uses that explicitly selected local folder and organizes output by album artist/album, without overwriting originals.
- Less CPU effort for lossless FLAC compression and direct local document reading when supported, without intentionally reducing the decoded audio quality.

Before encoding, a lazy, batch-scoped index searches the selected destination tree
for the requested output format. Artist and album-artist names (including collaborators),
album, title and filename prioritize likely folders and tracks; duration and channel count
narrow the candidates. Unvisited folders are checked on a miss, including renamed or
moved files anywhere inside the selected tree. Each folder is enumerated once per
batch and its audio information is reused for subsequent tracks. Tracks are compared
by duration, audio packet hash
when already in the target format, and a conservative decoded-audio signature
for different codecs. Strong matches are shown under “Already exists in destination”
with the relative path. Renames and tag changes do not determine a match. The
decoded comparison supports mono/stereo recordings of 5 seconds to 20 minutes;
unreadable or inconclusive comparisons do not establish a duplicate. All analysis
is local and temporary. Occupied target names are blocked before encoding and rechecked at export,
even when the audio comparison is inconclusive. Pending tracks may be removed during
a running batch without stopping the active track. Pause and resume are available
in the app and conversion notification: a pause finishes the current track and
then suspends the queue without publishing incomplete output. With full verification enabled, no existing destination file is
overwritten. Originals are kept by default. For MP3 output, an optional per-batch
confirmation permits permanent deletion of individually selected FLAC originals
only after a full audio match to an existing MP3 and verification that both documents
are unchanged and writable permissions exist. Name-only matches never authorize
deletion; if verification or permission is unavailable, the original is kept.
This does not recover quality lost by MP3 encoding.

**Direct conversion:** disable “Verify duplicates” to skip audio comparisons.
A fresh name-only index lists the selected folder and its subfolders once per
batch, without opening the existing audio. Exact names and numbered copies
prompt before encoding: replace the displayed destination file, keep both
(with a numbered filename), or skip only that track. Replacement is available
only when the provider supports safe renaming and the existing file is unchanged;
the old file is retained as a backup until the new export has been verified.
Original input deletion is disabled in direct mode. This mode cannot identify
a recording whose filename has changed beyond the supported numbered suffix.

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
