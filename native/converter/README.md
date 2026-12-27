# Wavefold offline audio converter

The separate converter is built from [FFmpeg 8.0.4](https://ffmpeg.org/download.html#release_8.0) and [LAME 3.100](https://lame.sourceforge.io/). Source archive URLs, exact SHA-256 hashes, configure options, and Android NDK cross-build commands are in [build.sh](build.sh). FFmpeg is configured for GPLv3, consistent with Wavefold's GPLv3; LAME's upstream Library GPL license text is included in the [bundled notices](../../app/src/main/assets/wavefold-native-licenses). zlib uses the Android system library.

The three PIE executables are packaged as native payloads named `libwavefoldconvert.so` for ARM64, ARMv7 and x86_64. They are executed directly from the package-manager-owned native library directory, not from a writable/extracted app-data file. Native library extraction is enabled in Gradle so the path exists. No shell command, network protocol or online service is used. Existing decoder libraries remain unchanged.

## Build

On a Linux build machine with Android NDK 27.0.12077973, JDK 21, make, curl and a C compiler:

```sh
ANDROID_NDK="$ANDROID_HOME/ndk/27.0.12077973" bash native/converter/build.sh
```

The converter's release archives are pinned and verified before building. No copyrighted music is used in tests: the fixture script generates silent audio and a tiny synthetic cover.

## Behavior

* Local MP3/FLAC input only. A song or an entire local album, EP or single can be converted from its actions menu. Mixed collections skip tracks already in the target format and report unsupported inputs.
* MP3 uses LAME at the highest appropriate standard bitrate (up to 320 kbps; 160 kbps for lower MPEG-2 sampling rates). MP3 is lossy; multichannel FLAC is refused rather than silently downmixed.
* MP3 to FLAC stores the decoded audio in 24-bit FLAC without another lossy compression pass. It does not restore information lost in the original MP3. No artificial sample-rate increase is requested.
* FFmpeg maps compatible tags and copies embedded cover packets. The app checks standard embedded tags and the primary cover before exporting; files that cannot retain those are reported, not silently saved. Container-specific or proprietary metadata cannot always be represented in another format. Originals are never changed.
* One track at a time, bounded working storage, optional cancellation, and unique destination names via the Android system folder picker. Completed files remain; incomplete output is cleaned up where the storage provider allows it.

The host codec fixtures verify transcoding, sample rates, embedded cover bytes and multiple metadata fields. Real Android device execution and provider behavior must separately be validated; cross-compilation alone does not prove them.
