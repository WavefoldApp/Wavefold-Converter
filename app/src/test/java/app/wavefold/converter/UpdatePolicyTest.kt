package app.wavefold.converter

import org.junit.Assert.*
import org.junit.Test

class UpdatePolicyTest {
    private val hash = "a".repeat(64)
    private fun candidate(tag:String, pre:Boolean):UpdatePolicy.Candidate = requireNotNull(UpdatePolicy.candidate(tag,pre,
        "Wavefold-Converter-${tag.removePrefix("v")}.apk",
        "https://github.com/WavefoldApp/Wavefold-Converter/releases/download/$tag/Wavefold-Converter-${tag.removePrefix("v")}.apk","sha256:$hash",1024))

    @Test fun versionOrderHandlesTwoAndThreeComponents() {
        assertTrue(UpdatePolicy.parse("0.10-beta.1")!! > UpdatePolicy.parse("0.10-beta")!!)
        assertTrue(UpdatePolicy.parse("0.10")!! > UpdatePolicy.parse("0.10-beta.99")!!)
        assertTrue(UpdatePolicy.parse("0.11-beta")!! > UpdatePolicy.parse("0.10.9")!!)
        assertEquals(UpdatePolicy.parse("0.10"),UpdatePolicy.parse("0.10.0"))
    }
    @Test fun ignoresOldVersionsAndStableChannelExcludesBetas() {
        val beta=candidate("v0.11-beta",true)
        val stable=candidate("v0.10",false)
        assertEquals(stable,UpdatePolicy.newest("0.10-beta",false,listOf(beta,stable)))
        assertEquals(beta,UpdatePolicy.newest("0.10-beta",true,listOf(beta,stable)))
        assertNull(UpdatePolicy.newest("0.11",true,listOf(beta,stable)))
    }
    @Test fun rejectsForeignAssetAndMissingDigest() {
        val tag="v0.10-beta.1";val name="Wavefold-Converter-0.10-beta.1.apk"
        val url="https://github.com/WavefoldApp/Wavefold-Converter/releases/download/$tag/$name"
        assertNull(UpdatePolicy.candidate(tag,true,name,"https://example.com/$name","sha256:$hash",123))
        assertNull(UpdatePolicy.candidate(tag,true,name,url,null,123))
        assertNull(UpdatePolicy.candidate(tag,false,name,url,"sha256:$hash",123))
        assertNull(UpdatePolicy.candidate(tag,true,name,url,"sha256:$hash",UpdatePolicy.MAX_BYTES+1))
        assertNull(UpdatePolicy.candidate(tag,true,"app.apk",url,"sha256:$hash",123))
        assertNotNull(UpdatePolicy.candidate(tag,true,name,url,"sha256:$hash",123))
        assertFalse(UpdatePolicy.allowedDownloadHost("github.com.evil.example"))
        assertTrue(UpdatePolicy.allowedDownloadHost("release-assets.githubusercontent.com"))
    }

    @Test fun popupIsAutomaticOncePerVersionAndExplicitlyReopenable() {
        val a=candidate("v0.10-beta.8",true)
        val b=candidate("v0.10-beta.9",true)
        fun offer(c:UpdatePolicy.Candidate?, enabled:Boolean=true,dismissed:String?=null, requested:String?=null,
                  blocked:Boolean=false,beta:Boolean=true,installed:String="0.10-beta.7") =
            UpdatePolicy.popupOffer(c,installed,beta,enabled,setOfNotNull(dismissed),requested,blocked)
        assertEquals(a,offer(a))
        assertNull(offer(a,dismissed=a.tag))
        assertEquals(a,offer(a,dismissed=a.tag,requested=a.tag))
        assertEquals(b,offer(b,dismissed=a.tag))
        assertNull(offer(a,enabled=false))
        assertNull(offer(a,enabled=false,requested=b.tag))
        assertEquals(a,offer(a,enabled=false,requested=a.tag))
        assertNull(offer(a,requested=a.tag,blocked=true))
        assertNull(offer(a,beta=false))
        assertNull(offer(a,installed="0.10-beta.8"))
        assertNull(offer(null,requested=a.tag))
        assertNull(UpdatePolicy.popupOffer(a,"0.10-beta.7",true,true,setOf(a.tag,b.tag),null,false))
    }

    @Test fun foregroundChecksFreshlyWithoutBusyPollingAndBackgroundRemainsThrottled() {
        val now=1_800_000_000_000L
        fun fetch(attempt:Long,success:Long,retry:Long=0L,force:Boolean=false,foreground:Boolean=true)=
            UpdatePolicy.shouldFetch(now,attempt,success,retry,force,foreground)
        assertTrue(fetch(0L,0L))
        assertFalse(fetch(now-10_000L,now-10_000L))
        assertTrue(fetch(now-60_000L,now-60_000L))
        assertTrue(fetch(now-120_000L,now-120_000L))
        assertFalse(fetch(now-120_000L,now-120_000L,foreground=false))
        assertTrue(fetch(now-UpdatePolicy.BACKGROUND_INTERVAL_MS,now-UpdatePolicy.BACKGROUND_INTERVAL_MS,foreground=false))
        assertTrue(fetch(now-10_000L,now-10_000L,force=true))
        assertFalse(fetch(now-120_000L,0L,retry=now+30_000L,force=true))
        assertTrue(fetch(now-120_000L,0L,retry=now))
        assertTrue(fetch(now+60_000L,now+60_000L))
    }

    @Test fun rateLimitHonorsRetryAfterAndRateResetWithConservativeFallback() {
        val now=1_800_000_000_000L
        assertEquals(now+900_000L,UpdatePolicy.rateLimitRetryAt(now,null,null,null))
        assertEquals(now+120_000L,UpdatePolicy.rateLimitRetryAt(now,"120",null,null))
        assertEquals(now+60_000L,UpdatePolicy.rateLimitRetryAt(now,"1",null,null))
        assertEquals(now+360_000L,UpdatePolicy.rateLimitRetryAt(now,"120","0",(now/1000+360).toString()))
        assertEquals(now+120_000L,UpdatePolicy.rateLimitRetryAt(now,"120","1",(now/1000+360).toString()))
        assertEquals(now+86_400_000L,UpdatePolicy.rateLimitRetryAt(now,"999999999",null,null))
        assertEquals(now+900_000L,UpdatePolicy.rateLimitRetryAt(now,"invalid","0",Long.MAX_VALUE.toString()))
    }
}
