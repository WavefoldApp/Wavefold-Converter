package app.wavefold.converter

/** Compact pre-create identity snapshot: collisions reject safely; no false negatives.
 * One million children require ~8 MiB of primitive storage, not a million String objects. */
internal class DocumentIdGuard {
    private var ids=LongArray(64)
    private var count=0
    private var sorted=false
    fun add(id:String) {
        check(!sorted)
        if(count==ids.size) ids=ids.copyOf((ids.size*2).coerceAtMost(MAX))
        check(count<ids.size) { "Destination folder has too many entries" }
        ids[count++]=hash(id)
    }
    fun contains(id:String):Boolean {
        if(!sorted) { java.util.Arrays.sort(ids,0,count); sorted=true }
        return java.util.Arrays.binarySearch(ids,0,count,hash(id))>=0
    }
    private fun hash(value:String):Long {
        var h=-3750763034362895579L
        for(ch in value) h=(h xor ch.code.toLong())*1099511628211L
        return h
    }
    companion object { private const val MAX=1_200_000 }
}
