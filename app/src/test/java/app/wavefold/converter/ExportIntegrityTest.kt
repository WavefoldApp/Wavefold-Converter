package app.wavefold.converter

import org.junit.Assert.*
import org.junit.Test

class ExportIntegrityTest {
    @Test fun allowsOrdinaryPaddingButRejectsMissingOrTruncatedAudio() {
        assertTrue(ExportIntegrity.durationMatches(180_000_000,179_990_000))
        assertTrue(ExportIntegrity.durationMatches(500_000,550_000))
        assertFalse(ExportIntegrity.durationMatches(180_000_000,160_000_000))
        assertFalse(ExportIntegrity.durationMatches(500_000,100_000))
        assertFalse(ExportIntegrity.durationMatches(0,0))
        assertFalse(ExportIntegrity.durationMatches(-1,100))
        assertFalse(ExportIntegrity.durationMatches(Long.MAX_VALUE,1))
    }
}
