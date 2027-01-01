package app.wavefold.converter

/** At most two independent encoder processes. Keep low-memory, hot, slow or
 * storage-constrained devices on one worker; never overlap candidate duplicates. */
internal object AdaptiveConversionPolicy {
    private const val MIB = 1024L * 1024
    data class Resources(val cores:Int,val totalRam:Long,val availableRam:Long,val freeDisk:Long,
                         val lowMemory:Boolean,val powerSave:Boolean,val thermal:Int)
    data class Input(val duration:Long,val channels:Int,val sampleRate:Int,val bytes:Long,
                     val stable:Boolean,val key:String?)
    fun workers(r:Resources):Int =
        if(r.cores>=6 && r.totalRam>=3L*1024*MIB && r.availableRam>=768*MIB &&
            r.freeDisk>=512*MIB && !r.lowMemory && !r.powerSave && r.thermal<2)2 else 1
    fun estimatedScratch(i:Input):Long? {
        if(i.duration !in 1L..600_000_000L || i.bytes !in 1L..128*MIB ||
            i.channels !in 1..2 || i.sampleRate !in 1..192000)return null
        // Source fallback plus worst-case uncompressed PCM, metadata and safety margin.
        return i.bytes + (i.duration/1_000_000L+1)*i.sampleRate*i.channels*4L+16*MIB
    }
    fun independent(a:Input,b:Input,freeDisk:Long):Boolean {
        if(!a.stable || !b.stable || (a.key!=null && a.key==b.key))return false
        if(a.channels==b.channels && AudioFingerprint.durationCandidate(a.duration,b.duration,5_000_000L))return false
        val x=estimatedScratch(a)?:return false
        val y=estimatedScratch(b)?:return false
        return freeDisk>=x+y+128*MIB
    }
}
