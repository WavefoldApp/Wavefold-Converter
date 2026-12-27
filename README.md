<div align="center">
<img src="artwork/launcher-icon.png" width="80" alt="Wavefold Converter">
<h1>Wavefold Converter</h1>
<p>Convert your audio on your device.</p>
</div>

[English](README.md) · [Português (Brasil)](docs/pt-BR/README.md)

A standalone Android audio converter from WavefoldApp. No music service, account,
network access, or broad storage permission is needed.

## Preview 1
- Select several MP3 or FLAC documents and choose an on-device output folder.
- Convert MP3 to 24-bit FLAC or FLAC to MP3 (up to 320 kbps).
- Preserve supported tags and embedded artwork; verify the result before export.
- Never overwrite the source. Unique destination names, per-file results, progress and cancellation.
- A light/dark rounded interface inspired by the Wavefold player.

MP3 is lossy. Converting MP3 to FLAC cannot restore discarded audio information.
Multichannel audio cannot be silently downmixed to MP3. Format-specific or
proprietary metadata may not transfer. Conversion continues through configuration
changes, but this preview does not guarantee background execution after process death.
Actual Android device conversion and document-provider behavior require testing.

## Development
JDK 21, Android SDK 37, Gradle wrapper. Run:

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
python3 native/converter/test-fixtures.py
```

The native converter is FFmpeg 8.0.4 + LAME 3.100, built for arm64-v8a,
armeabi-v7a, and x86_64. See [reproducible build instructions](native/converter/README.md)
and the bundled native license notices. It reuses Wavefold's converter and metadata
code with GPLv3 licensing; the Wavefold player is separately maintained.
No music is included; tests use synthetic silence and generated artwork.

Development belongs in `dev`; stable releases are reviewed in `main`.
