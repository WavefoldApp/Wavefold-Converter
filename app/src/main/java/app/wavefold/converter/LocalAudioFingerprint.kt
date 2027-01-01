package app.wavefold.converter

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.File
import java.io.ByteArrayOutputStream
import java.nio.ByteOrder
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

/** Decode locally through Android, with bounded temporary storage and no write access to the source. */
internal object LocalAudioFingerprint {
    data class Info(val format: AudioConversionPolicy.Format, val channels: Int, val durationUs: Long)
    /** Read only bounded header ranges through a seekable local descriptor. */
    private fun <T> header(context:Context,uri:Uri,block:(Long,(Long,Int)->ByteArray?)->T?):T? = runCatching {
        val descriptor=context.contentResolver.openFileDescriptor(uri,"r")?:return@runCatching null
        android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
            val size=descriptor.statSize
            if(size<=0L)return@use null
            val channel=stream.channel
            block(size){offset,count->
                if(offset<0 || count<0 || offset>size-count)null else {
                    val buffer=ByteBuffer.allocate(count)
                    var position=offset
                    while(buffer.hasRemaining()){
                        val n=channel.read(buffer,position)
                        if(n<=0)break
                        position+=n
                    }
                    if(buffer.hasRemaining())null else buffer.array()
                }
            }
        }
    }.getOrNull()

    /** Use a short positional header read where sufficient, falling back on ambiguous files. */
    fun quickInfo(context:Context,uri:Uri):Info? =
        header(context,uri,FastAudioHeader::read)?.let{Info(it.format,it.channels,it.durationUs)}?:info(context,uri)
    fun identity(context:Context,uri:Uri):String?=header(context,uri,FastAudioHeader::identity)

    fun info(context: Context, uri: Uri): Info? {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(context,uri,null)
            val f = (0 until ex.trackCount).map(ex::getTrackFormat).firstOrNull {
                AudioConversionPolicy.fromMime(it.getString(MediaFormat.KEY_MIME)) != null
            } ?: return null
            Info(AudioConversionPolicy.fromMime(f.getString(MediaFormat.KEY_MIME))!!,
                f.getInteger(MediaFormat.KEY_CHANNEL_COUNT), f.getLong(MediaFormat.KEY_DURATION))
        } catch (_: Exception) { null } finally { ex.release() }
    }

    /** Container-independent hash of compressed audio packets; tags and embedded images are excluded. */
    suspend fun packetHash(context: Context, uri: Uri): ByteArray? {
        val ctx = coroutineContext
        val ex = MediaExtractor()
        try {
            ex.setDataSource(context,uri,null)
            val track = (0 until ex.trackCount).firstOrNull {
                AudioConversionPolicy.fromMime(ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)) != null
            } ?: return null
            ex.selectTrack(track)
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteBuffer.allocate(1024*1024)
            var packets = 0L
            while (true) {
                ctx.ensureActive()
                buffer.clear()
                val size = ex.readSampleData(buffer,0)
                if (size < 0) break
                check(size in 1..buffer.capacity())
                buffer.position(0); buffer.limit(size)
                digest.update(buffer)
                packets++
                if (!ex.advance()) break
            }
            return if (packets > 0) digest.digest() else null
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { return null }
        finally { ex.release() }
    }

    private data class Decoded(val channels:Int,val frames:Long)

    suspend fun decode(context:Context,uri:Uri,output:File,
                       comparePrefix:AudioFingerprint.Signature?=null):AudioFingerprint.Signature? =
        decodePcm(context,uri,output,comparePrefix,null)?.let { AudioFingerprint.Signature(output,it.channels,it.frames) }

    /** Short rejection evidence lives in memory only; no flash write or temp-file reread.
     * Full positive verification still decodes the entire recording into bounded scratch PCM. */
    suspend fun prefix(context:Context,uri:Uri):AudioFingerprint.Prefix? {
        val memory=ByteArrayOutputStream(AudioFingerprint.PREFIX_FRAMES*4)
        val decoded=decodePcm(context,uri,null,null,memory)?:return null
        val count=AudioFingerprint.PREFIX_FRAMES*decoded.channels
        if(decoded.frames<AudioFingerprint.PREFIX_FRAMES || memory.size()<count*2)return null
        val samples=ShortArray(count)
        ByteBuffer.wrap(memory.toByteArray()).asShortBuffer().get(samples)
        return AudioFingerprint.Prefix(decoded.channels,samples)
    }

    private suspend fun decodePcm(context: Context, uri: Uri, output: File?,
                                comparePrefix: AudioFingerprint.Signature?, memory:ByteArrayOutputStream?): Decoded? {
        val prefixOnly=memory!=null
        val ctx = coroutineContext
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        var success = false
        try {
            ex.setDataSource(context,uri,null)
            val track = (0 until ex.trackCount).firstOrNull {
                AudioConversionPolicy.fromMime(ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)) != null
            } ?: return null
            ex.selectTrack(track)
            val format = ex.getTrackFormat(track)
            val duration = format.getLong(MediaFormat.KEY_DURATION)
            if (duration !in 5_000_000L..AudioFingerprint.MAX_SECONDS*1_000_000L) return null
            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            if (channels !in 1..2) return null
            val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = decoder
            decoder.configure(format,null,null,0)
            decoder.start()
            var fed = false; var done = false
            var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            var phase = 0; var count = 0; var frames = 0L
            val sums = DoubleArray(channels)
            val bufInfo = MediaCodec.BufferInfo()
            var lastActivity = System.nanoTime()
            (memory ?: requireNotNull(output).outputStream().buffered(64*1024)).use { out ->
                val pcm = ByteArray(64 * 1024)
                var written = 0
                var prefixChecked = comparePrefix == null
                while (!done) {
                    ctx.ensureActive()
                    check(System.nanoTime()-lastActivity < 30_000_000_000L)
                    if (!fed) {
                        val i = decoder.dequeueInputBuffer(5000)
                        if (i >= 0) {
                            val buffer = decoder.getInputBuffer(i) ?: error("No input buffer")
                            buffer.clear()
                            val size = ex.readSampleData(buffer,0)
                            if (size < 0) {
                                decoder.queueInputBuffer(i,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                fed = true
                            } else {
                                decoder.queueInputBuffer(i,0,size,ex.sampleTime,0)
                                ex.advance()
                            }
                            lastActivity = System.nanoTime()
                        }
                    }
                    val index = decoder.dequeueOutputBuffer(bufInfo,5000)
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val f = decoder.outputFormat
                        val nextRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        check(f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == channels)
                        check(frames == 0L || nextRate == rate)
                        rate = nextRate
                        encoding = if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                    } else if (index >= 0) {
                        try {
                            val raw = decoder.getOutputBuffer(index)
                            if (bufInfo.size > 0 && raw != null && bufInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                raw.order(ByteOrder.LITTLE_ENDIAN)
                                raw.position(bufInfo.offset); raw.limit(bufInfo.offset+bufInfo.size)
                                val bytes = when (encoding) {
                                    AudioFormat.ENCODING_PCM_16BIT -> 2
                                    AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
                                    AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                                    else -> error("Unsupported PCM")
                                }
                                check(rate >= AudioFingerprint.RATE && raw.remaining() % (bytes*channels) == 0)
                                while (raw.remaining() >= bytes*channels) {
                                    for (c in 0 until channels) {
                                        sums[c] += when (encoding) {
                                            AudioFormat.ENCODING_PCM_FLOAT -> raw.float.toDouble()*32768
                                            AudioFormat.ENCODING_PCM_32BIT -> raw.int/65536.0
                                            AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                                                val lo = raw.get().toInt() and 255
                                                val mi = raw.get().toInt() and 255
                                                val hi = raw.get().toInt()
                                                ((hi shl 16) or (mi shl 8) or lo)/256.0
                                            }
                                            else -> raw.short.toDouble()
                                        }
                                    }
                                    count++
                                    phase += AudioFingerprint.RATE
                                    if (phase >= rate) {
                                        phase -= rate
                                        for (c in 0 until channels) {
                                            val sample = (sums[c]/count).toInt().coerceIn(-32768,32767)
                                            pcm[written++] = (sample shr 8).toByte()
                                            pcm[written++] = sample.toByte()
                                            if (written == pcm.size) { out.write(pcm); written = 0 }
                                            sums[c] = 0.0
                                        }
                                        count = 0; frames++
                                        check(frames <= AudioFingerprint.RATE*AudioFingerprint.MAX_SECONDS.toLong())
                                    }
                                }
                            }
                            done = bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        } finally { decoder.releaseOutputBuffer(index,false) }
                        lastActivity = System.nanoTime()
                    }
                    if (prefixOnly && frames >= AudioFingerprint.PREFIX_FRAMES) {
                        if (written>0) out.write(pcm,0,written)
                        out.flush()
                        success=true
                        return Decoded(channels,frames)
                    }
                    if (!prefixChecked && frames >= AudioFingerprint.PREFIX_FRAMES) {
                        // Compare exactly the PCM that the full verifier would use. Continue
                        // the same decoder if plausible, otherwise stop after ~2.25 seconds.
                        if (written > 0) { out.write(pcm,0,written); written = 0 }
                        out.flush()
                        val partial=AudioFingerprint.Signature(requireNotNull(output),channels,frames)
                        if (!AudioFingerprint.prefixCompatible(requireNotNull(comparePrefix),partial) { ctx.ensureActive() })
                            return null
                        prefixChecked = true
                    }
                }
                if (written > 0) out.write(pcm, 0, written)
            }
            check(frames >= AudioFingerprint.RATE*5L)
            check(AudioFingerprint.durationCandidate(duration, frames*1_000_000L/AudioFingerprint.RATE))
            success = true
            return Decoded(channels,frames)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { return null }
        finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            ex.release()
            if (!success) output?.delete()
        }
    }
}
