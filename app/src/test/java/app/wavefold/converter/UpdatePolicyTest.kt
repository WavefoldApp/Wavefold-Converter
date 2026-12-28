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
}
