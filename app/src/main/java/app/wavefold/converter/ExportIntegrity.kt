package app.wavefold.converter

/** Allow ordinary codec padding and bounded duration-estimation error; refuse
 * truncated or unrecognizable output instead of labelling it successfully saved. */
internal object ExportIntegrity {
    fun durationMatches(sourceUs:Long,outputUs:Long):Boolean {
        if(sourceUs<=0 || outputUs<=0)return false
        val tolerance=(sourceUs/100).coerceIn(120_000L,2_000_000L)
        return kotlin.math.abs(sourceUs-outputUs)<=tolerance
    }
}
