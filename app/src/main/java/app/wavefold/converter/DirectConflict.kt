package app.wavefold.converter

/** Direct mode compares names only. A name match never proves an audio match. */
internal object DirectNames {
    private val copySuffix = Regex(""" \((?:[2-9]|[1-9][0-9]+)\)$""")
    fun key(name:String)=LibraryPathPolicy.key(name)
    fun family(name:String):String {
        val normalized=key(name)
        return normalized.substringBeforeLast('.').replace(copySuffix,"")+"."+normalized.substringAfterLast('.')
    }
    fun copyName(name:String, number:Int):String {
        require(number>=2)
        val stem=name.substringBeforeLast('.').replace(copySuffix,"")
        return "$stem ($number).${name.substringAfterLast('.')}"
    }
}

internal enum class ConflictChoice { REPLACE, KEEP_BOTH, SKIP }
internal data class DirectConflict(val track:Track,val path:String,val canReplace:Boolean)
