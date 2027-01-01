package app.wavefold.converter

/** Pure policy; remote metadata is untrusted until screened and the APK verified. */
internal object UpdatePolicy {
    const val REPOSITORY = "WavefoldApp/Wavefold-Converter"
    const val API = "https://api.github.com/repos/$REPOSITORY/releases?per_page=30"
    const val CERT = "19b6db597696f93298e42a5be85e5aa03af0c401bab6eb05285830c5613271d0"
    const val MAX_BYTES = 128L * 1024 * 1024
    const val FOREGROUND_INTERVAL_MS = 2L * 60 * 1000
    const val BACKGROUND_INTERVAL_MS = 30L * 60 * 1000
    private const val RESUME_THROTTLE_MS = 60L * 1000

    /** A foreground visit can check after one minute; the visible timer checks every two.
     * Background jobs use the longer interval and all triggers respect server backoff. */
    fun shouldFetch(now:Long,lastAttempt:Long,lastSuccess:Long,retryAt:Long,force:Boolean,foreground:Boolean):Boolean {
        if (retryAt > now) return false
        if (force) return true
        if (lastAttempt > 0 && now-lastAttempt in 0 until RESUME_THROTTLE_MS) return false
        return foreground || lastSuccess <= 0 || now-lastSuccess !in 0 until BACKGROUND_INTERVAL_MS
    }

    fun rateLimitRetryAt(now:Long,retryAfter:String?,remaining:String?,resetEpoch:String?):Long {
        val seconds=retryAfter?.toLongOrNull()?.coerceIn(60L,86_400L)
        val reset=if(remaining=="0") resetEpoch?.toLongOrNull()?.takeIf { it in 1..(Long.MAX_VALUE / 1000L) }
            ?.times(1000L)?.minus(now)?.coerceIn(60_000L,86_400_000L) else null
        val wait=maxOf(seconds?.times(1000L) ?: 0L,reset ?: 0L)
        return now+(wait.takeIf { it>0L } ?: 15L*60*1000)
    }

    /** An explicit request may reopen a previously dismissed offer, never a different tag. */
    fun popupOffer(offer:Candidate?,installed:String,beta:Boolean,enabled:Boolean,
                   dismissed:Set<String>,requested:String?,blocked:Boolean):Candidate? {
        if(blocked || offer==null || newest(installed,beta,listOf(offer))==null) return null
        return offer.takeIf { requested==it.tag || enabled && it.tag !in dismissed }
    }
    private val pattern = Regex("""v?(0|[1-9]\d{0,5})\.(0|[1-9]\d{0,5})(?:\.(0|[1-9]\d{0,5}))?(?:-(beta|preview)(?:\.([1-9]\d{0,5}))?)?""")
    data class Version(val major:Int, val minor:Int, val patch:Int, val phase:Int, val sequence:Int): Comparable<Version> {
        override fun compareTo(other: Version): Int =
            compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch }, { it.phase }, { it.sequence })
        val prerelease get() = phase < 2
    }
    data class Candidate(val tag:String, val prerelease:Boolean, val url:String, val sha256:String, val bytes:Long) {
        val version get() = parse(tag)
    }
    fun parse(text:String): Version? {
        val m=pattern.matchEntire(text) ?: return null
        val phase=when(m.groupValues[4]) {"preview"->0; "beta"->1; else->2}
        return Version(m.groupValues[1].toInt(),m.groupValues[2].toInt(),m.groupValues[3].toIntOrNull()?:0,phase,m.groupValues[5].toIntOrNull()?:0)
    }
    fun candidate(tag:String, prerelease:Boolean, assetName:String, url:String, digest:String?, bytes:Long): Candidate? {
        val v=parse(tag) ?: return null
        if (!tag.startsWith("v") || v.prerelease != prerelease || bytes !in 1..MAX_BYTES) return null
        val expected="Wavefold-Converter-${tag.removePrefix("v")}.apk"
        if (assetName!=expected || url!="https://github.com/$REPOSITORY/releases/download/$tag/$expected") return null
        val sha=digest?.removePrefix("sha256:") ?: return null
        if (!sha.matches(Regex("[a-fA-F0-9]{64}"))) return null
        return Candidate(tag,prerelease,url,sha.lowercase(),bytes)
    }
    fun newest(installed:String, includeBeta:Boolean, releases:List<Candidate>): Candidate? {
        val current=parse(installed)?:return null
        return releases.filter { (includeBeta || !it.prerelease) && (it.version?.compareTo(current)?:0)>0 }
            .maxByOrNull { requireNotNull(it.version) }
    }
    fun allowedDownloadHost(host:String?):Boolean = host in setOf("github.com","release-assets.githubusercontent.com","objects.githubusercontent.com")
}
