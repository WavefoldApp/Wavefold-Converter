package app.wavefold.converter

import org.junit.Assert.*
import org.junit.Test

class ValidationCacheTest {
    @Test fun byteBudgetAndExactKeysAreEnforced() {
        val cache=ValidationCache<String,ByteArray>(12){it.size}
        cache.put("Aa",ByteArray(5));cache.put("BB",ByteArray(5)) // equal String hash codes
        assertNotNull(cache["Aa"]);assertNotNull(cache["BB"])
        cache["Aa"]
        cache.put("Third",ByteArray(6))
        assertNull(cache["BB"]);assertNotNull(cache["Aa"])
        assertEquals(11,cache.used)
        cache.put("Too large",ByteArray(13))
        assertNull(cache["Too large"]);assertEquals(11,cache.used)
        cache.remove("Aa")
        assertEquals(6,cache.used)
    }
}
