package app.wavefold.converter

import org.junit.Assert.*
import org.junit.Test

class AdaptiveConversionPolicyTest {
    private val mib=1024L*1024
    private val resources=AdaptiveConversionPolicy.Resources(8,4*1024*mib,1200*mib,2048*mib,false,false,0)
    private val a=AdaptiveConversionPolicy.Input(200_000_000,2,44100,25*mib,true,"a")
    @Test fun parallelOnlyWhenCpuMemoryDiskBatteryTemperatureAllow(){
        assertEquals(2,AdaptiveConversionPolicy.workers(resources))
        for(r in listOf(resources.copy(cores=4),resources.copy(availableRam=400*mib),resources.copy(lowMemory=true),
            resources.copy(powerSave=true),resources.copy(thermal=2),resources.copy(freeDisk=300*mib)))
            assertEquals(1,AdaptiveConversionPolicy.workers(r))
    }
    @Test fun neverOverlapPossibleDuplicateOrUnstableInput(){
        assertTrue(AdaptiveConversionPolicy.independent(a,a.copy(duration=220_000_000,key="b"),resources.freeDisk))
        assertFalse(AdaptiveConversionPolicy.independent(a,a.copy(duration=203_000_000,key="b"),resources.freeDisk))
        assertFalse(AdaptiveConversionPolicy.independent(a,a.copy(duration=220_000_000),resources.freeDisk))
        assertFalse(AdaptiveConversionPolicy.independent(a,a.copy(duration=220_000_000,key="b",stable=false),resources.freeDisk))
        assertFalse(AdaptiveConversionPolicy.independent(a,a.copy(duration=220_000_000,key="b"),100*mib))
        assertFalse(AdaptiveConversionPolicy.independent(a,a.copy(duration=1_200_000_000,key="b"),resources.freeDisk))
    }
}
