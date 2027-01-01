package app.wavefold.converter

/** Bounded header-only probe for lossless FLAC and indexed MPEG Layer III files.
 * Unknown/ambiguous formats fall back to Android MediaExtractor. Header metadata is
 * never evidence of an audio duplicate and never authorizes deletion. */
internal object FastAudioHeader {
    data class Info(val format: AudioConversionPolicy.Format, val channels: Int, val durationUs: Long)

    fun read(size: Long, readAt: (Long, Int) -> ByteArray?): Info? {
        if (size < 42) return null
        val prefix = readAt(0, 10) ?: return null
        var offset = 0L
        if (prefix.ascii(0, "ID3")) {
            if (prefix.size != 10 || prefix.u(3) !in 2..4 || (6..9).any { prefix.u(it) > 127 }) return null
            val tagSize = (6..9).fold(0L) { acc, pos -> (acc shl 7) or prefix.u(pos).toLong() }
            // ID3v2.4 footer is outside the syncsafe length. Skip large artwork without reading it.
            offset = 10L + tagSize + if (prefix.u(3) == 4 && prefix.u(5) and 0x10 != 0) 10 else 0
        }
        if (offset > size - 42) return null
        val headerBytes = if (offset == 0L && prefix.ascii(0,"fLaC")) 42L else 4096L
        val header = readAt(offset, minOf(headerBytes, size-offset).toInt()) ?: return null
        if (header.ascii(0,"fLaC")) return flac(header)
        return mp3(header, size-offset) { pos,n -> readAt(offset+pos,n) }
    }

    /** Stable lookup hint only: FLAC's decoded PCM MD5 or a hash of the first
     * compressed MP3 audio bytes independent of ID3 tags. It never proves a
     * match and may safely collide (subsequent full verification is mandatory). */
    fun identity(size:Long,readAt:(Long,Int)->ByteArray?):String? {
        if(size<42)return null
        val prefix=readAt(0,10)?:return null
        var offset=0L
        if(prefix.ascii(0,"ID3")){
            if(prefix.size!=10 || prefix.u(3) !in 2..4 || (6..9).any{prefix.u(it)>127})return null
            val tagSize=(6..9).fold(0L){acc,pos->(acc shl 7) or prefix.u(pos).toLong()}
            offset=10L+tagSize+if(prefix.u(3)==4 && prefix.u(5) and 0x10!=0)10 else 0
        }
        if(offset>size-42)return null
        val headerBytes=if(offset==0L && prefix.ascii(0,"fLaC"))42L else 4096L
        val header=readAt(offset,minOf(headerBytes,size-offset).toInt())?:return null
        if(header.ascii(0,"fLaC") && flac(header)!=null) {
            val md5=header.copyOfRange(26,42)
            if(md5.any{it!=0.toByte()})return "flac:"+hex(md5)
        }
        val a=frame(header,0)?:return null
        val b=frame(header,a.size)?:return null
        if(a.rate!=b.rate || a.channels!=b.channels || a.samples!=b.samples)return null
        // Ignore trailing tags by hashing only a bounded prefix of real MPEG frames.
        // Unknown/very short streams provide no receipt hint.
        if(header.size<4096)return null
        return "mp3:"+hex(java.security.MessageDigest.getInstance("SHA-256").digest(header))
    }
    private fun hex(bytes:ByteArray):String=buildString(bytes.size*2){
        val digits="0123456789abcdef"
        for(byte in bytes){val n=byte.toInt() and 255;append(digits[n ushr 4]);append(digits[n and 15])}
    }

    private fun flac(bytes: ByteArray): Info? {
        // STREAMINFO must be the first block and exactly 34 bytes (FLAC spec).
        if (bytes.size < 42 || bytes.u(4) and 0x7f != 0 || bytes.u(5) != 0 ||
            bytes.u(6) != 0 || bytes.u(7) != 34) return null
        val rate = (bytes.u(18) shl 12) or (bytes.u(19) shl 4) or (bytes.u(20) ushr 4)
        val channels = ((bytes.u(20) ushr 1) and 7)+1
        val samples = (22..25).fold((bytes.u(21) and 0x0f).toLong()) { acc, n ->
            (acc shl 8) or bytes.u(n).toLong()
        }
        if (rate !in 1..655350 || samples <= 0L) return null
        return Info(AudioConversionPolicy.Format.FLAC, channels, samples*1_000_000L/rate)
    }

    private data class Frame(val rate: Int, val channels: Int, val samples: Int, val size: Int, val side: Int, val crc: Int)
    private fun frame(bytes: ByteArray, at: Int): Frame? {
        if (at < 0 || at+4 > bytes.size) return null
        val b0=bytes.u(at); val b1=bytes.u(at+1); val b2=bytes.u(at+2); val b3=bytes.u(at+3)
        if (b0 != 0xff || b1 and 0xe0 != 0xe0 || (b1 ushr 1) and 3 != 1) return null
        val version=(b1 ushr 3) and 3
        if (version==1) return null
        val rates=intArrayOf(44100,48000,32000)
        val ri=(b2 ushr 2) and 3
        val bi=b2 ushr 4
        if (ri==3 || bi !in 1..14) return null
        val rate=rates[ri]/when(version){3->1;2->2;else->4}
        val bitrate=(if(version==3) HIGH else LOW)[bi]*1000
        val mono=b3 ushr 6==3
        val samples=if(version==3)1152 else 576
        val length=(if(version==3)144 else 72)*bitrate/rate + ((b2 ushr 1) and 1)
        val side=if(version==3){if(mono)17 else 32}else{if(mono)9 else 17}
        return Frame(rate,if(mono)1 else 2,samples,length,side,if(b1 and 1==0)2 else 0)
    }

    private fun mp3(bytes: ByteArray, available: Long, readAt: (Long,Int)->ByteArray?): Info? {
        // No arbitrary sync hunt: ambiguous junk/tag layouts use the established extractor.
        val first=frame(bytes,0) ?: return null
        val next=frame(bytes,first.size) ?: return null
        if(first.rate!=next.rate || first.channels!=next.channels || first.samples!=next.samples) return null
        val xing=4+first.crc+first.side
        val frames: Long
        val audioBytes: Long
        if(bytes.ascii(xing,"Xing") || bytes.ascii(xing,"Info")) {
            val flags=bytes.uint(xing+4) ?: return null
            // Require both frame count and total audio size; stale/truncated headers fall back.
            if(flags and 3L != 3L) return null
            frames=bytes.uint(xing+8) ?: return null
            audioBytes=bytes.uint(xing+12) ?: return null
        } else if(bytes.ascii(36,"VBRI")) {
            audioBytes=bytes.uint(46) ?: return null
            frames=bytes.uint(50) ?: return null
        } else return null
        if(frames < 2 || audioBytes < first.size+next.size || audioBytes > available) return null
        val trailing=available-audioBytes
        // Accept an optional classic ID3v1 tag. Other trailing metadata is ambiguous.
        if(trailing!=0L && !(trailing==128L && readAt(audioBytes,3)?.ascii(0,"TAG")==true)) return null
        val duration=frames*first.samples*1_000_000L/first.rate
        if(duration<=0) return null
        return Info(AudioConversionPolicy.Format.MP3,first.channels,duration)
    }

    private fun ByteArray.u(i:Int)=this[i].toInt() and 255
    private fun ByteArray.ascii(i:Int,s:String)=i>=0 && i+s.length<=size && s.indices.all { u(i+it)==s[it].code }
    private fun ByteArray.uint(i:Int):Long?=if(i<0 || i+4>size)null else
        (i until i+4).fold(0L){a,n->(a shl 8) or u(n).toLong()}
    private val HIGH=intArrayOf(0,32,40,48,56,64,80,96,112,128,160,192,224,256,320)
    private val LOW=intArrayOf(0,8,16,24,32,40,48,56,64,80,96,112,128,144,160)
}
