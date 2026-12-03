package com.geniex.demo

import org.junit.Assert.*
import org.junit.Test

class DownloadMeterTest {
    @Test fun unknownTotalNeverShowsZeroPercent() {
        val m = DownloadMeter()
        m.update(0, null, 0)
        val s = m.update(2000000, null, 1000)
        assertNull(s.percent)
        assertTrue(s.text.contains("2.0 MB (total unknown)"))
        assertTrue(s.text.contains("2.0 MB/s"))
        assertTrue(s.text.contains("ETA unavailable"))
    }

    @Test fun knownTotalShowsFractionAndEta() {
        val m = DownloadMeter()
        m.update(0, 10000000, 0)
        val s = m.update(2000000, 10000000, 1000)
        assertEquals(20, s.percent)
        assertTrue(s.text.contains("20.0%"))
        assertTrue(s.text.contains("0m 4s remaining"))
    }

    @Test fun changingOrInvalidCountersDoNotFakeProgress() {
        val m = DownloadMeter()
        m.update(5000000, 10000000, 1000)
        val s = m.update(1000000, 500000, 2000)
        assertNull(s.percent)
        assertTrue(s.text.contains("measuring"))
    }
}
