package app.wavefold.converter

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class VerifiedContentTest {
    private fun hash(bytes:ByteArray)=VerifiedContent.hash(ByteArrayInputStream(bytes),bytes.size.toLong())!!
    @Test fun fullDigestChecksEveryByteOfNewlyExportedFile(){
        val staged=ByteArray(180_000){(it%41).toByte()}
        val copy=staged.copyOf()
        val digest=hash(staged)
        assertEquals(MessageDigest.getInstance("SHA-256").digest(staged).joinToString(""){"%02x".format(it.toInt() and 255)},digest)
        assertEquals(digest,hash(copy))
        copy[copy.lastIndex]=(copy.last()+1).toByte()
        assertNotEquals(digest,hash(copy))
    }
    @Test fun incompleteUnboundedAndNonProgressingStreamsCannotProveMatch(){
        val data=ByteArray(1024)
        assertNull(VerifiedContent.hash(ByteArrayInputStream(data),1023))
        assertNull(VerifiedContent.hash(ByteArrayInputStream(data),1025))
        assertNull(VerifiedContent.hash(ByteArrayInputStream(data),0))
        val stuck=object:InputStream(){override fun read()=0;override fun read(b:ByteArray,off:Int,len:Int)=0}
        assertNull(VerifiedContent.hash(stuck,1024))
    }
    @Test fun hashingIsCooperativelyCancelled(){
        var checks=0
        try {
            VerifiedContent.hash(ByteArrayInputStream(ByteArray(640_000)),640_000){if(++checks==3)throw kotlinx.coroutines.CancellationException()}
            fail("Expected cancellation")
        }catch(_:kotlinx.coroutines.CancellationException){}
        assertEquals(3,checks)
    }
}
