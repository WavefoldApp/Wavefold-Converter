package app.wavefold.converter

/** Bounded per-batch rejection cache. Eviction means rechecking, never trusting
 * a hash collision or a stale/missing file stamp as proof of equality. */
internal class ValidationCache<K,V>(private val limit:Int,private val weight:(V)->Int) {
    private val values=LinkedHashMap<K,V>(16,0.75f,true)
    var used=0
        private set
    operator fun get(key:K):V? = values[key]
    fun put(key:K,value:V) {
        val size=weight(value)
        if(size !in 1..limit)return
        values.remove(key)?.let{used-=weight(it)}
        while(used+size>limit && values.isNotEmpty()){
            val iterator=values.entries.iterator()
            val removed=iterator.next()
            used-=weight(removed.value)
            iterator.remove()
        }
        values[key]=value
        used+=size
    }
    fun remove(key:K){values.remove(key)?.let{used-=weight(it)}}
}
