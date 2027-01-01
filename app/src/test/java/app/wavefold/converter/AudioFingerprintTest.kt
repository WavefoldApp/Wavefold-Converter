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

    @Test fun prefixRejectsAnUnrelatedRecordingBeforeFullDecode() {
        val other=ShortArray(signal.size) { i -> (5000*sin(i*0.8)).toInt().toShort() }
        val a=fixture(signal); val b=fixture(other.copyOf(AudioFingerprint.PREFIX_FRAMES))
        try { assertFalse(AudioFingerprint.prefixCompatible(a,b)) } finally { a.file.delete(); b.file.delete() }
    }
    @Test fun prefixNeverRejectsValidPositiveLagsOrNegativeLags() {
        for(lag in listOf(-900,-307,-100,-1,0,1,100,307,900)){
            val lead=maxOf(0,lag)
            val trim=maxOf(0,-lag)
            val shifted=ShortArray(signal.size-trim+lead){ i -> if(i<lead)0 else signal[i-lead+trim] }
            val a=fixture(signal); val b=fixture(shifted)
            val partial=fixture(shifted.copyOf(AudioFingerprint.PREFIX_FRAMES))
            try {
                assertTrue("Prefix rejected offset $lag",AudioFingerprint.prefixCompatible(a,partial))
                assertTrue("Full match failed offset $lag",AudioFingerprint.matches(a,b))
            } finally { a.file.delete(); b.file.delete(); partial.file.delete() }
        }
    }
    @Test fun preparedPrefixReusesSourceAndPreservesGateDecisions() {
        // Exact sampled Cauchy bound is only an early rejection. Compare against
        // a deliberately dense reference for high/low energy, quiet sections,
        // unusual lag, and both channels; no song contents used.
        fun dense(x:ShortArray,y:ShortArray,channels:Int):Boolean {
            fun canPass(lag:Int):Boolean {
                for(block in 0..1)for(c in 0 until channels) {
                    val start=maxOf(0,-lag)+block*AudioFingerprint.RATE
                    var sx=0.0;var sy=0.0;var xx=0.0;var yy=0.0;var xy=0.0
                    for(i in 0 until AudioFingerprint.RATE){
                        val a=x[(start+i)*channels+c].toDouble()
                        val b=y[(start+i+lag)*channels+c].toDouble()
                        sx+=a;sy+=b;xx+=a*a;yy+=b*b;xy+=a*b
                    }
                    val count=AudioFingerprint.RATE
                    xx=(xx-sx*sx/count).coerceAtLeast(0.0);yy=(yy-sy*sy/count).coerceAtLeast(0.0)
                    val energy=maxOf(xx,yy)/count
                    if(energy<=1000.01)continue
                    if(xx<=0 || yy<=0)return false
                    if(energy>10000.01 && kotlin.math.sqrt(yy/xx) !in 0.89999..1.10001)return false
                    val corr=(xy-sx*sy/count)/kotlin.math.sqrt(xx*yy)
                    val threshold = if (energy > 10000.01) 0.97999 else 0.89999
                    if (corr < threshold) return false
                }
                return true
            }
            return listOf(0,100,-100,92,-92).any(::canPass) ||
                (-1000..1000).any(::canPass)
        }
        val n=AudioFingerprint.PREFIX_FRAMES
        val random=Random(7128)
        for(channels in 1..2) {
            val x=ShortArray(n*channels){i->(signal[i/channels]*(if(i%channels==0)1.0 else 0.82)).toInt().toShort()}
            val prepared=AudioFingerprint.PreparedPrefix(AudioFingerprint.Prefix(channels,x))
            val cases=listOf(
                x.copyOf(),
                ShortArray(x.size){i->if(i<channels*713)0 else x[i-channels*713]},
                ShortArray(x.size){i->(x[i]*0.905+random.nextInt(-3,4)).toInt().toShort()},
                ShortArray(x.size){random.nextInt(-9000,9001).toShort()},
                ShortArray(x.size){i->if(i/(channels*AudioFingerprint.RATE)==0)0 else x[i]},
                ShortArray(x.size){i->if(channels==2 && i%2==1)random.nextInt(-9000,9001).toShort() else x[i]},
            )
            for(y in cases) assertEquals(dense(x,y,channels),AudioFingerprint.prefixCompatible(prepared,AudioFingerprint.Prefix(channels,y)))
        }
    }

    @Test fun quietPrefixAllowsFurtherVerification() {
        val a=fixture(ShortArray(signal.size))
        val b=fixture(ShortArray(AudioFingerprint.PREFIX_FRAMES))
        try { assertTrue(AudioFingerprint.prefixCompatible(a,b)) } finally { a.file.delete(); b.file.delete() }
    }

    @Test fun matchingIntroIsNotProofOfDuplicate() {
        val altered=signal.copyOf()
        for(i in 7*4000 until altered.size) altered[i]=(5000*sin(i*0.5)).toInt().toShort()
        val a=fixture(signal); val b=fixture(altered); val partial=fixture(altered.copyOf(AudioFingerprint.PREFIX_FRAMES))
        try {
            assertTrue(AudioFingerprint.prefixCompatible(a,partial))
            assertFalse(AudioFingerprint.matches(a,b))
        } finally { a.file.delete(); b.file.delete(); partial.file.delete() }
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
