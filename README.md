<div align="center">
<img src="artwork/launcher-icon.png" width="80" alt="Wavefold Converter">
<h1>Wavefold Converter</h1>
<p>Convert your audio on your device.</p>
</div>

[English](README.md) · [Português (Brasil)](docs/pt-BR/README.md)

A standalone Android audio converter from WavefoldApp. No music service, account,
network access, or broad storage permission is needed.

## v0.10-beta (development)
- Select several MP3 or FLAC documents and choose an on-device output folder.
- Convert MP3 to 24-bit FLAC or FLAC to MP3 (up to 320 kbps).
- Preserve supported tags and embedded artwork; verify the result before export.
- Never overwrite the source. Unique destination names and individual results.
- A queue with embedded cover art, track title, artist, individual progress and a clear distinction between pending, completed and unsuccessful tracks.
- Background conversion starts explicitly from the app and continues when you leave its screen. The foreground service displays progress and a cancel action in its notification when permitted.
- Improved light/dark contrast, responsive text and a rounded interface.
- Less CPU effort for lossless FLAC compression and direct local document reading when supported, without intentionally reducing the decoded audio quality.

MP3 is lossy. Converting MP3 to FLAC cannot restore discarded audio information.
Multichannel audio cannot be silently downmixed to MP3. Format-specific or
proprietary metadata may not transfer. Running conversions are service-owned rather than tied to the Activity, but force-stop, an OS termination, device restart or Android's foreground service time limits can interrupt a batch; automatic recovery after process death is not guaranteed. Completed files remain. Actual Android conversion, notification behavior and document providers still require testing on physical devices.

## Development
JDK 21, Android SDK 37, Gradle wrapper. Run:

```sh
./gradlew :app:testDebugUnitTest :app:testReleaseUnitTest :app:lintDebug :app:lintRelease :app:assembleDebug :app:assembleRelease
python3 -m unittest discover -s .github/scripts -p 'test_*.py'
python3 native/converter/test-fixtures.py
```

The native converter is FFmpeg 8.0.4 + LAME 3.100, built for arm64-v8a,
armeabi-v7a, and x86_64. See [reproducible build instructions](native/converter/README.md)
and the bundled native license notices. It reuses Wavefold's converter and metadata
code with GPLv3 licensing; the Wavefold player is separately maintained.
No music is included; tests use synthetic silence and generated artwork.

Development belongs in `dev`; stable releases are reviewed in `main`. See [CI, Dependabot and release setup](docs/en/RELEASES.md).
