package app.wavefold.converter

/** Bound native encoders by CPU, available RAM, thermal state and scratch space. */
internal object AdaptiveConversionPolicy {
    private const val MIB=1024L*1024
    data class Resources(val cores:Int,val totalRam:Long,val availableRam:Long,val freeDisk:Long,
                         val lowMemory:Boolean,val powerSave:Boolean,val thermal:Int)
    data class Input(val duration:Long,val channels:Int,val sampleRate:Int,val bytes:Long)
    fun workers(r:Resources):Int=when {
        r.lowMemory || r.powerSave || r.thermal>=2 || r.cores<4 || r.availableRam<512*MIB || r.freeDisk<512*MIB -> 1
        r.cores>=8 && r.totalRam>=8*1024*MIB && r.availableRam>=2048*MIB && r.freeDisk>=2048*MIB -> 4
        r.cores>=6 && r.totalRam>=6*1024*MIB && r.availableRam>=1536*MIB && r.freeDisk>=1024*MIB -> 3
        r.totalRam>=3*1024*MIB && r.availableRam>=768*MIB -> 2
        else -> 1
    }
    fun estimatedScratch(i:Input):Long?{
        if(i.duration !in 1L..600_000_000L || i.bytes !in 1L..256*MIB ||
            i.channels !in 1..2 || i.sampleRate !in 1..192000)return null
        return i.bytes+(i.duration/1_000_000L+1)*i.sampleRate*i.channels*4L+16*MIB
    }
    fun fit(sizes:List<Long?>,freeDisk:Long)=sizes.isNotEmpty() &&
        sizes.all{it!=null} && freeDisk>=sizes.filterNotNull().sum()+128*MIB
}
