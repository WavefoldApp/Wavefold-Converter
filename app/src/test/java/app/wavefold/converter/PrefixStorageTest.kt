package app.wavefold.converter

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class PrefixStorageTest {
    @Test fun allSamplesAndChannelsSurviveWithoutQuantization() {
        for(channels in 1..2) {
            val samples=ShortArray(AudioFingerprint.PREFIX_FRAMES*channels){Random(it).nextInt(-32768,32768).toShort()}
            val prefix=AudioFingerprint.Prefix(channels,samples)
            val bytes=PrefixStorage.encode(prefix)!!
            val decoded=PrefixStorage.decode(PrefixStorage.VERSION,channels,bytes)!!
            assertArrayEquals(samples,decoded.samples)
            assertEquals(PrefixStorage.key(AudioFingerprint.PreparedPrefix(prefix)),PrefixStorage.key(AudioFingerprint.PreparedPrefix(decoded)))
        }
    }
    @Test fun invalidOrTruncatedPayloadFallsBackToDecode() {
        val prefix=AudioFingerprint.Prefix(2,ShortArray(AudioFingerprint.PREFIX_FRAMES*2){it.toShort()})
        val bytes=PrefixStorage.encode(prefix)!!
        assertNull(PrefixStorage.decode(999,2,bytes))
        assertNull(PrefixStorage.decode(1,3,bytes))
        assertNull(PrefixStorage.decode(1,2,bytes.copyOf(bytes.size-3)))
        assertNull(PrefixStorage.decode(1,1,bytes))
        assertNull(PrefixStorage.decode(1,2,bytes+byteArrayOf(3)))
        bytes[bytes.lastIndex]=(bytes.last().toInt() xor 0x01).toByte()
        assertNull(PrefixStorage.decode(1,2,bytes))
    }
    @Test fun preciseSourceHashChangesWithOneSampleOrChannelLayout() {
        val a=AudioFingerprint.Prefix(1,ShortArray(AudioFingerprint.PREFIX_FRAMES))
        val b=AudioFingerprint.Prefix(1,a.samples.copyOf().apply{this[7]=1})
        assertNotEquals(PrefixStorage.key(AudioFingerprint.PreparedPrefix(a)),PrefixStorage.key(AudioFingerprint.PreparedPrefix(b)))
        assertNotEquals(PrefixStorage.key(AudioFingerprint.PreparedPrefix(a)),PrefixStorage.key(AudioFingerprint.PreparedPrefix(AudioFingerprint.Prefix(2,ShortArray(AudioFingerprint.PREFIX_FRAMES*2)))))
    }
}
