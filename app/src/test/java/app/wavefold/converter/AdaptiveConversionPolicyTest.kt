package app.wavefold.converter
import org.junit.Assert.*
import org.junit.Test
class AdaptiveConversionPolicyTest {
    private val mib=1024L*1024
    private val r=AdaptiveConversionPolicy.Resources(8,4*1024*mib,1200*mib,2048*mib,false,false,0)
    private val normal=AdaptiveConversionPolicy.Input(200_000_000,2,44100,25*mib)
    @Test fun scalesFromOneToFour(){
        assertEquals(2,AdaptiveConversionPolicy.workers(r))
        assertEquals(3,AdaptiveConversionPolicy.workers(r.copy(totalRam=6*1024*mib,availableRam=1800*mib)))
        assertEquals(4,AdaptiveConversionPolicy.workers(r.copy(totalRam=8*1024*mib,availableRam=2500*mib)))
        for(x in listOf(r.copy(cores=2),r.copy(availableRam=400*mib),r.copy(lowMemory=true),
            r.copy(powerSave=true),r.copy(thermal=2),r.copy(freeDisk=300*mib)))
            assertEquals(1,AdaptiveConversionPolicy.workers(x))
    }
    @Test fun equalDurationsCanConvertTogetherButInsufficientDiskCannot(){
        val n=AdaptiveConversionPolicy.estimatedScratch(normal)!!
        assertTrue(AdaptiveConversionPolicy.fit(listOf(n,n),r.freeDisk))
        assertFalse(AdaptiveConversionPolicy.fit(listOf(n,n),100*mib))
        assertFalse(AdaptiveConversionPolicy.fit(listOf(n,null),r.freeDisk))
        assertNull(AdaptiveConversionPolicy.estimatedScratch(normal.copy(duration=1_200_000_000)))
    }
}
