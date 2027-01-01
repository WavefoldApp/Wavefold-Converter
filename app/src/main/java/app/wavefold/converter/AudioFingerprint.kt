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
    const val PREFIX_FRAMES = BLOCK * 2 + MAX_LAG
    data class Signature(val file: File, val channels: Int, val frames: Long)
    private data class Score(val correlation: Double, val gain: Double, val energy: Double)

    fun durationCandidate(a: Long, b: Long, tolerance: Long = DURATION_TOLERANCE_US): Boolean =
        a > 0 && b > 0 && abs(a - b) <= tolerance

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

    /**
     * Necessary, never sufficient condition for the existing full comparison. Every acceptable
     * lag must pass the first two complete verification blocks. A prefix that fails ALL lags
     * cannot match the full recording. Quiet/ambiguous prefixes continue to full decode.
     */
    fun prefixCompatible(a: Signature, b: Signature, checkCancelled: () -> Unit = {}): Boolean {
        if (a.channels != b.channels || a.channels !in 1..2 ||
            minOf(a.frames,b.frames) < PREFIX_FRAMES ||
            minOf(a.file.length(), b.file.length()) < PREFIX_FRAMES * a.channels * 2L) return true
        val channels=a.channels
        val x=RandomAccessFile(a.file,"r").use { read(it,0,PREFIX_FRAMES,channels) }
        val y=RandomAccessFile(b.file,"r").use { read(it,0,PREFIX_FRAMES,channels) }
        // Prefix moments cheaply disqualify incompatible block energies before sample correlation.
        class Moments(val data: ShortArray) {
            private val sums=Array(channels){DoubleArray(PREFIX_FRAMES+1)}
            private val squares=Array(channels){DoubleArray(PREFIX_FRAMES+1)}
            init {
                for(c in 0 until channels) for(i in 0 until PREFIX_FRAMES) {
                    val v=data[i*channels+c].toDouble()
                    sums[c][i+1]=sums[c][i]+v
                    squares[c][i+1]=squares[c][i]+v*v
                }
            }
            fun sum(c:Int,start:Int)=sums[c][start+BLOCK]-sums[c][start]
            fun variance(c:Int,start:Int):Double {
                val s=sum(c,start)
                return (squares[c][start+BLOCK]-squares[c][start]-s*s/BLOCK).coerceAtLeast(0.0)
            }
        }
        val xm=Moments(x); val ym=Moments(y)
        fun canPass(lag:Int):Boolean {
            val from=maxOf(0,-lag)
            for (block in 0..1) for(c in 0 until channels) {
                val ax=from+block*BLOCK
                val by=ax+lag
                val xx=xm.variance(c,ax); val yy=ym.variance(c,by)
                val energy=maxOf(xx,yy)/BLOCK
                if(energy<=1000.01) continue
                if(xx<=0 || yy<=0) return false
                val gain=sqrt(yy/xx)
                // A slightly conservative margin avoids rejecting due to prefix-sum roundoff.
                if(energy>10000.01 && gain !in 0.89999..1.10001) return false
                var xy=0.0
                for(i in 0 until BLOCK) xy+=x[(ax+i)*channels+c].toDouble()*y[(by+i)*channels+c].toDouble()
                xy-=xm.sum(c,ax)*ym.sum(c,by)/BLOCK
                val correlation=xy/sqrt(xx*yy)
                if(energy>10000.01 && correlation<0.97999) return false
                if(energy>1000.01 && correlation<0.89999) return false
            }
            return true
        }
        // Typical aligned copies pass in constant work.
        val fast=listOf(0,100,-100,92,-92)
        if(fast.any(::canPass)) return true
        for(lag in -MAX_LAG..MAX_LAG) {
            if(lag%64==0) checkCancelled()
            if(lag !in fast && canPass(lag)) return true
        }
        return false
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
                val anchors = listOf(0.2,0.5,0.8).map { fraction ->
                    checkCancelled()
                    val start = (overlap*fraction).toLong().coerceIn(MAX_LAG.toLong(), overlap-MAX_LAG-BLOCK)
                    read(ar,start,BLOCK,channels) to read(br,start-MAX_LAG,BLOCK+2*MAX_LAG,channels)
                }
                fun anchorScore(x: ShortArray, y: ShortArray, lag: Int): Double {
                    var best = 0.0
                    for (channel in 0 until channels) {
                        val value = score(x,y,(lag+MAX_LAG)*channels,x.size,channels*4,channel)
                        if (value.energy > 10000 && value.gain in 0.85..1.15)
                            best = maxOf(best,value.correlation)
                    }
                    return best
                }
                fun verifyLag(lag: Int): Boolean {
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

                // Most gapless MP3/FLAC copies are aligned already. Common codec delays and
                // measured edge padding are only fast guesses: ALL original thresholds still
                // apply, and the complete lag search remains available if a guess fails.
                val edge = (b.frames-a.frames).toInt()
                val fastLags = listOf(0, edge, -edge, 100, -100, 92, -92).distinct().filter { it in -MAX_LAG..MAX_LAG }
                for (lag in fastLags) {
                    checkCancelled()
                    if (anchors.count { (x,y) -> anchorScore(x,y,lag) > 0.975 } >= 2 && verifyLag(lag))
                        return true
                }

                val anchorScores = DoubleArray(MAX_LAG*2+1)
                val anchorHits = IntArray(anchorScores.size)
                for ((i,anchor) in anchors.withIndex()) {
                    val (x,y) = anchor
                    for (candidate in -MAX_LAG..MAX_LAG) {
                        if (candidate % 64 == 0) checkCancelled()
                        val best = anchorScore(x,y,candidate)
                        if (best > 0.975) {
                            val idx = candidate+MAX_LAG
                            anchorScores[idx] += best
                            anchorHits[idx]++
                        }
                    }
                    // With just one anchor left, no lag can earn two hits if none has hit yet.
                    if (i == 1 && anchorHits.none { it > 0 }) return false
                }
                val best = anchorScores.indices.maxByOrNull { anchorScores[it] } ?: return false
                if (anchorHits[best] < 2) return false
                return verifyLag(best-MAX_LAG)
            }
        }
    }
}
