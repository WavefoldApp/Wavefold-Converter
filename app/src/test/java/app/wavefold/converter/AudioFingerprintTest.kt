package app.wavefold.converter

import java.io.DataOutputStream
import java.io.File
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class AudioFingerprintTest {
    private fun fixture(samples: ShortArray, channels: Int = 1): AudioFingerprint.Signature {
        val file = File.createTempFile("wavefold-test-", ".pcm")
        file.deleteOnExit()
        DataOutputStream(file.outputStream().buffered()).use { out -> samples.forEach { out.writeShort(it.toInt()) } }
        return AudioFingerprint.Signature(file, channels, samples.size.toLong()/channels)
    }

    // Synthetic, nonmusical changing signals; no downloaded tracks.
    private val signal = ShortArray(4000*12) { i ->
        (8000*sin(i*0.042 + i.toDouble()*i*0.00000031) +
         3500*sin(i*0.173) + 2000*sin(i*0.361)).toInt().toShort()
    }

    @Test fun sameRecordingAfterRenameAndNoiseAndEncoderDelay() {
        val random = Random(8)
        val shifted = ShortArray(signal.size+120) { i ->
            if(i < 120) 0 else (signal[i-120]+random.nextInt(-50,51)).toShort()
        }
        val a=fixture(signal); val b=fixture(shifted)
        try { assertTrue(AudioFingerprint.matches(a,b)) } finally { a.file.delete(); b.file.delete() }
    }

    @Test fun alignedCopySkipsExhaustiveAnchorSearchButStillChecksEveryBlock() {
        val a = fixture(signal)
        val b = fixture(signal)
        var checkpoints = 0
        try {
            assertTrue(AudioFingerprint.matches(a, b) { checkpoints++ })
            assertTrue("Aligned copy should avoid exhaustive lag scan: $checkpoints", checkpoints in 12..30)
        } finally { a.file.delete(); b.file.delete() }
    }

    @Test fun unusualDelayStillUsesFullSearch() {
        val shifted = ShortArray(signal.size + 514) { i -> if (i < 307 || i >= signal.size + 307) 0 else signal[i-307] }
        val a = fixture(signal)
        val b = fixture(shifted)
        try { assertTrue(AudioFingerprint.matches(a,b)) } finally { a.file.delete(); b.file.delete() }
    }

    @Test fun rejectsDifferentRecordingEvenWithSameDurationAndIntro() {
        val altered = signal.copyOf()
        for(i in 7*4000 until altered.size) altered[i] = (5000*sin(i*0.5)).toInt().toShort()
        val a=fixture(signal); val b=fixture(altered)
        try { assertFalse(AudioFingerprint.matches(a,b)) } finally { a.file.delete(); b.file.delete() }
    }

    @Test fun rejectsSilenceAndTruncatedOutputs() {
        val a=fixture(ShortArray(signal.size)); val b=fixture(ShortArray(signal.size))
        val c=fixture(signal); val d=fixture(signal.copyOf(signal.size-4000))
        try {
            assertFalse(AudioFingerprint.matches(a,b))
            assertFalse(AudioFingerprint.matches(c,d))
            assertTrue(AudioFingerprint.durationCandidate(10_000_000,10_100_000))
            assertFalse(AudioFingerprint.durationCandidate(10_000_000,12_100_000))
        } finally { listOf(a,b,c,d).forEach { it.file.delete() } }
    }
    @Test fun rejectsStereoWithDifferentRightChannel() {
        val left=signal
        val first=ShortArray(left.size*2) { left[it/2] }
        val second=ShortArray(first.size) { i -> if(i%2==0) left[i/2] else (7000*sin(i*0.3)).toInt().toShort() }
        val a=fixture(first,2); val b=fixture(second,2)
        try { assertFalse(AudioFingerprint.matches(a,b)) } finally { a.file.delete(); b.file.delete() }
    }
}
