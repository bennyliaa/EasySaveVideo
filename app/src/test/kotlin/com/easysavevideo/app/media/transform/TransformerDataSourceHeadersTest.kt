package com.easysavevideo.app.media.transform

import org.junit.Assert.*
import org.junit.Test

class TransformerDataSourceHeadersTest {
    @Test fun onlyNoHeadersOrTheExactProgressiveIcyHeaderAreAccepted() {
        assertTrue(TransformerDataSource.progressiveHeadersOnly(emptyMap()))
        assertTrue(TransformerDataSource.progressiveHeadersOnly(mapOf("Icy-MetaData" to "1")))
        for (headers in listOf(mapOf("Icy-MetaData" to "0"), mapOf("icy-metadata" to "1"),
                mapOf("Authorization" to "x"), mapOf("Icy-MetaData" to "1", "Range" to "bytes=0-")))
            assertFalse(headers.toString(), TransformerDataSource.progressiveHeadersOnly(headers))
    }
}
