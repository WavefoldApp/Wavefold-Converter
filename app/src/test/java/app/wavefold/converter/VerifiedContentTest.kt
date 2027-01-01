package app.wavefold.converter

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class VerifiedContentTest {
    private fun hash(bytes:ByteArray)=VerifiedContent.hash(ByteArrayInputStream(bytes),bytes.size.toLong())!!
    @Test fun fullDigestChecksEveryByteAndRejectsChangedOrMissingInputs(){
        val source=ByteArray(240_000){(it%251).toByte()}
        val destination=ByteArray(180_000){(it%41).toByte()}
        val proof=VerifiedContent.Proof(hash(source),hash(destination))
        assertEquals(MessageDigest.getInstance("SHA-256").digest(source).joinToString(""){"%02x".format(it.toInt() and 255)},proof.source)
        assertTrue(VerifiedContent.matches(proof,hash(source),hash(destination)))
        source[source.lastIndex]=(source.last()+1).toByte()
        assertFalse(VerifiedContent.matches(proof,hash(source),hash(destination)))
        source[source.lastIndex]=(source.last()-1).toByte()
        destination[destination.lastIndex]=(destination.last()+1).toByte()
        assertFalse(VerifiedContent.matches(proof,hash(source),hash(destination)))
        assertFalse(VerifiedContent.matches(proof,hash(source),null))
        assertFalse(VerifiedContent.matches(VerifiedContent.Proof("bad",proof.destination),"bad",proof.destination))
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
