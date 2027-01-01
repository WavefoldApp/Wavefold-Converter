package app.wavefold.converter

import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Match decoded recordings, independent of tags, filenames and containers.
 * The temporary signature is low-pass PCM, not a cryptographic proof of lossless equivalence.
 * Require dense agreement throughout the recording, not a matching intro or title.
 */
internal object AudioFingerprint {
    const val RATE = 4000
    const val MAX_SECONDS = 1200
    const val DURATION_TOLERANCE_US = 2_000_000L
    private const val MAX_LAG = RATE / 4
    private const val BLOCK = RATE
    data class Signature(val file: File, val channels: Int, val frames: Long)
    private data class Score(val correlation: Double, val gain: Double, val energy: Double)

    fun durationCandidate(a: Long, b: Long): Boolean =
        a > 0 && b > 0 && abs(a - b) <= DURATION_TOLERANCE_US

    private fun score(a: ShortArray, b: ShortArray, offset: Int, count: Int, stride: Int = 1, channel: Int = 0): Score {
        var xy = 0.0; var xx = 0.0; var yy = 0.0
        var sx = 0.0; var sy = 0.0; var n = 0
        for (i in channel until count step stride) {
            val x = a[i].toDouble(); val y = b[i + offset].toDouble()
            xy += x*y; xx += x*x; yy += y*y; sx += x; sy += y; n++
        }
        xx -= sx*sx/n; yy -= sy*sy/n; xy -= sx*sy/n
        if (xx <= 0 || yy <= 0) return Score(0.0, 0.0, maxOf(xx, yy)/n)
        return Score((xy/sqrt(xx*yy)).coerceIn(-1.0,1.0), sqrt(yy/xx), maxOf(xx, yy)/n)
    }

    private fun read(reader: RandomAccessFile, frame: Long, count: Int, channels: Int): ShortArray {
        reader.seek(frame * channels * 2)
        val bytes = ByteArray(count * channels * 2)
        reader.readFully(bytes)
        val shorts = ShortArray(count * channels)
        java.nio.ByteBuffer.wrap(bytes).asShortBuffer().get(shorts)
        return shorts
    }

    fun matches(a: Signature, b: Signature, checkCancelled: () -> Unit = {}): Boolean {
        if (a.channels != b.channels || a.channels !in 1..2 ||
            minOf(a.frames,b.frames) < RATE * 5L || maxOf(a.frames,b.frames) > RATE * MAX_SECONDS.toLong() ||
            abs(a.frames-b.frames) > MAX_LAG ||
            a.file.length() != a.frames*a.channels*2 || b.file.length() != b.frames*b.channels*2) return false
        val channels = a.channels
        RandomAccessFile(a.file,"r").use { ar ->
            RandomAccessFile(b.file,"r").use { br ->
                // Find an audible anchor well inside the track. Search in both directions for
                // encoder delay/padding, with a deliberately small, fixed bound.
                val overlap = minOf(a.frames,b.frames)
                val anchorScores = DoubleArray(MAX_LAG*2+1)
                val anchorHits = IntArray(anchorScores.size)
                for (fraction in listOf(0.2,0.5,0.8)) {
                    checkCancelled()
                    val start = (overlap*fraction).toLong().coerceIn(MAX_LAG.toLong(), overlap-MAX_LAG-BLOCK)
                    val x = read(ar,start,BLOCK,channels)
                    val y = read(br,start-MAX_LAG,BLOCK+2*MAX_LAG,channels)
                    for (candidate in -MAX_LAG..MAX_LAG) {
                        if (candidate % 64 == 0) checkCancelled()
                        // Agreement in several separated windows avoids a false peak in a
                        // rhythmic or periodic intro. Prefer at least one audible channel.
                        var best = 0.0
                        for (channel in 0 until channels) {
                            val value = score(x,y,(candidate+MAX_LAG)*channels,x.size,channels*4,channel)
                            if (value.energy > 10000 && value.gain in 0.85..1.15)
                                best = maxOf(best,value.correlation)
                        }
                        if (best > 0.975) {
                            val idx = candidate+MAX_LAG
                            anchorScores[idx] += best
                            anchorHits[idx]++
                        }
                    }
                }
                val best = anchorScores.indices.maxByOrNull { anchorScores[it] } ?: return false
                if (anchorHits[best] < 2) return false
                val lag = best-MAX_LAG
                val from = maxOf(0L,-lag.toLong())
                val end = minOf(a.frames,b.frames-lag)
                // Unmatched audio may only be tiny codec edge padding.
                if (a.frames-(end-from) > MAX_LAG || b.frames-(end-from) > MAX_LAG) return false
                var position = from
                var audible = 0
                var total = 0
                var correlation = 0.0
                while (position < end) {
                    checkCancelled()
                    val count = minOf(BLOCK.toLong(),end-position).toInt()
                    val x = read(ar,position,count,channels)
                    val y = read(br,position+lag,count,channels)
                    for (channel in 0 until channels) {
                        val s = score(x,y,0,x.size,channels,channel)
                        if (s.energy > 10000) {
                            if (s.correlation < 0.98 || s.gain !in 0.90..1.10) return false
                            audible++; correlation += s.correlation
                        } else if (s.energy > 1000 && s.correlation < 0.90) return false
                        total++
                    }
                    position += count
                }
                return audible >= 4 && audible * 2 >= total && correlation / audible >= 0.995
            }
        }
    }
}
