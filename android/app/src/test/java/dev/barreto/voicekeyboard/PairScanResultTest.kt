package dev.barreto.voicekeyboard

import org.junit.Assert.*
import org.junit.Test

class PairScanResultTest {
    @Test fun scanWhileSettingsAreClosedIsDeliveredOnceOnReturn() {
        val result = PairScanResult()
        result.receive("qr-do-mac")
        assertEquals("qr-do-mac", result.pending.value)
        assertEquals("qr-do-mac", result.take())
        assertNull(result.pending.value)
        assertNull(result.take())
    }
}
