package app.wavefold.converter

import org.junit.Assert.*
import org.junit.Test

class FastAudioHeaderTest {
    private fun parse(data:ByteArray)=FastAudioHeader.read(data.size.toLong()){at,n ->
        if(at<0 || at+n>data.size)null else data.copyOfRange(at.toInt(),at.toInt()+n)
    }
    private fun ByteArray.text(at:Int,s:String) { s.toByteArray().copyInto(this,at) }
    private fun ByteArray.u32(at:Int,x:Long){ for(i in 0..3)this[at+i]=(x ushr (24-8*i)).toByte() }
    private fun mp3(frames:Int=100, durationBytes:Int=41700):ByteArray {
        val bytes=ByteArray(durationBytes)
        val frame=byteArrayOf(0xff.toByte(),0xfb.toByte(),0x90.toByte(),0x00)
        frame.copyInto(bytes,0)
        frame.copyInto(bytes,417)
        bytes.text(36,"Info")
        bytes.u32(40,3)
        bytes.u32(44,frames.toLong())
        bytes.u32(48,durationBytes.toLong())
        return bytes
    }
    private fun identity(data:ByteArray)=FastAudioHeader.identity(data.size.toLong()){at,n->
        if(at<0 || at+n>data.size)null else data.copyOfRange(at.toInt(),at.toInt()+n)
    }
    @Test fun mp3ReceiptHintIgnoresId3AndChangesWithAudioPrefix() {
        val data=mp3().apply{this[3000]=17}
        val tag=ByteArray(20).apply{text(0,"ID3");this[3]=4;this[9]=10}
        val key=identity(data)
        assertNotNull(key)
        assertEquals(key,identity(tag+data))
        assertNotEquals(key,identity(data.copyOf().apply{this[3000]=18}))
        assertNull(identity(data.copyOf(1000)))
    }
    @Test fun flacReceiptUsesDecodedStreamInfoMd5NotMetadata() {
        val data=ByteArray(100).apply {
            text(0,"fLaC");this[7]=34
            val rate=48000;val samples=48000L*10
            this[18]=(rate ushr 12).toByte();this[19]=(rate ushr 4).toByte()
            this[20]=(((rate and 15) shl 4) or 2 or 1).toByte()
            this[21]=((samples ushr 32) and 15).toByte();u32(22,samples)
            for(i in 26..41)this[i]=i.toByte()
        }
        val key=identity(data)
        assertNotNull(key)
        assertEquals(key,identity(data.copyOf().apply{this[53]=99}))
        assertNotEquals(key,identity(data.copyOf().apply{this[26]=99}))
        assertNull(identity(data.copyOf().apply{fill(0,26,42)}))
    }
    @Test fun indexedMp3HeaderProvidesDurationWithoutDecoding() {
        val info=parse(mp3())!!
        assertEquals(AudioConversionPolicy.Format.MP3,info.format)
        assertEquals(2,info.channels)
        assertEquals(100L*1152*1_000_000/44100,info.durationUs)
    }
    @Test fun invalidOrUnindexedMp3FallsBackRatherThanGuessing() {
        assertNull(parse(mp3().apply { text(36,"Junk") }))
        assertNull(parse(mp3().apply { u32(48,200L) }))
        assertNull(parse(mp3().copyOf(41000)))
        assertNull(parse(mp3().apply { this[417]=0 }))
        assertNull(parse(mp3().apply { u32(40,1) }))
    }
    @Test fun acceptsClassicTrailingTagOnlyWhenConsistent() {
        val file=mp3()+ByteArray(128).apply { text(0,"TAG") }
        assertNotNull(parse(file))
        assertNull(parse(file.apply{this[this.size-128]=0}))
    }
    @Test fun largeId3ArtworkIsSkippedWithoutReadingIt() {
        val coverSize=8*1024*1024
        val tag=ByteArray(10).apply {
            text(0,"ID3"); this[3]=4
            for(i in 0..3) this[6+i]=((coverSize ushr (21-7*i)) and 127).toByte()
        }
        val audio=mp3()
        var transferred=0
        val fullSize=10L+coverSize+audio.size
        val info=FastAudioHeader.read(fullSize){pos,n ->
            transferred+=n
            when(pos){
                0L -> tag.copyOfRange(0,n)
                10L+coverSize -> audio.copyOfRange(0,n)
                else -> null
            }
        }
        assertNotNull(info)
        assertEquals(4106,transferred)
    }
    @Test fun flacUsesStreamInfoSampleCount() {
        val file=ByteArray(50).apply {
            text(0,"fLaC"); this[7]=34
            val rate=48000; val samples=48000L*123
            this[18]=(rate ushr 12).toByte()
            this[19]=(rate ushr 4).toByte()
            this[20]=(((rate and 15) shl 4) or 2 or 1).toByte()
            this[21]=((samples ushr 32) and 15).toByte()
            u32(22,samples)
        }
        val info=parse(file)!!
        assertEquals(AudioConversionPolicy.Format.FLAC,info.format)
        assertEquals(2,info.channels)
        assertEquals(123_000_000L,info.durationUs)
        assertNull(parse(file.apply{u32(22,0)}))
    }
}
