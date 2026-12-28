package app.wavefold.converter

import app.wavefold.converter.AudioConversionPolicy
import app.wavefold.converter.AudioConversionPolicy.Format
import org.junit.Assert.*
import org.junit.Test

class AudioConversionPolicyTest {
    @Test fun localOnlyAndFormatDetection() {
        assertTrue(AudioConversionPolicy.localUri("content://media/1"))
        assertTrue(AudioConversionPolicy.localUri("file:///music/test.mp3"))
        assertFalse(AudioConversionPolicy.localUri("https://example.invalid/song.mp3"))
        assertEquals(Format.MP3, AudioConversionPolicy.fromMime("audio/mpeg"))
        assertEquals(Format.FLAC, AudioConversionPolicy.fromMime("audio/flac"))
        assertNull(AudioConversionPolicy.fromMime("audio/aac"))
    }

    @Test fun uniqueNamesDontOverwriteAnyExistingFile() {
        assertEquals("Track (3).flac", AudioConversionPolicy.fileName("Track.mp3", Format.FLAC,
            setOf("track.flac", "Track (2).flac")))
        val clean = AudioConversionPolicy.fileName("../a:b.mp3", Format.FLAC, emptySet())
        assertFalse(clean.contains("/"))
        assertFalse(clean.contains(":"))
    }

    @Test fun batchNamesReuseOneNormalizedIndex() {
        val names = (1..10_000).mapTo(HashSet()) { "song-$it.flac" }
        val raw = "Song-5000.mp3"
        val first = AudioConversionPolicy.fileNameFromNormalizedNames(raw, Format.FLAC, names)
        assertEquals("Song-5000 (2).flac", first)
        names.add(first.lowercase())
        assertEquals("Song-5000 (3).flac",
            AudioConversionPolicy.fileNameFromNormalizedNames(raw, Format.FLAC, names))
    }

    @Test fun argumentsUseHighQualityAndCopyMetadataWithoutShell() {
        val argv = AudioConversionPolicy.arguments("/codec", "/input with spaces; a.flac",
            "/temp/audio.mp3", Format.FLAC, Format.MP3)
        assertEquals("libmp3lame", argv[argv.indexOf("-c:a") + 1])
        assertEquals("320k", argv[argv.indexOf("-b:a") + 1])
        assertEquals("0", argv[argv.indexOf("-compression_level") + 1])
        assertEquals("1", argv[argv.indexOf("-filter_threads") + 1])
        assertEquals("0.15", argv[argv.indexOf("-stats_period") + 1])
        assertTrue(argv.contains("/input with spaces; a.flac"))
        assertEquals("copy", argv[argv.indexOf("-c:v") + 1])
        assertEquals("0", argv[argv.indexOf("-map_metadata") + 1])
        val lowRate = AudioConversionPolicy.arguments("/codec", "/in", "/out", Format.FLAC, Format.MP3, 22050)
        assertEquals("160k", lowRate[lowRate.indexOf("-b:a") + 1])
        val flac = AudioConversionPolicy.arguments("/codec", "/in", "/out", Format.MP3, Format.FLAC)
        assertEquals("24", flac[flac.indexOf("-bits_per_raw_sample") + 1])
        assertEquals("3", flac[flac.indexOf("-compression_level") + 1])
        assertEquals("s32", flac[flac.indexOf("-sample_fmt") + 1])
        assertFalse(flac.contains("-ar"))
        assertThrows(IllegalArgumentException::class.java) {
            AudioConversionPolicy.arguments("/codec", "/in", "/out", Format.MP3, Format.MP3)
        }
    }
}
