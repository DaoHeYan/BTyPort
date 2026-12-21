package io.github.daoheyan.btyport.connection

import org.junit.Assert.*
import org.junit.Test

class HidControlReportsTest {
    @Test fun onlyDeclaredFeaturesAreReturnedWithValidatedLength() {
        val reports = HidControlReports()
        assertEquals(HidControlReports.Reply.Error(2), reports.get(false, 3, 6, 1))
        assertEquals(HidControlReports.Reply.Error(2), reports.get(true, 3, 99, 1))
        assertEquals(HidControlReports.Reply.Error(3), reports.get(true, 1, 8, 8))
        assertEquals(HidControlReports.Reply.Error(4), reports.get(true, 3, 6, -1))
        assertArrayEquals(byteArrayOf(2), (reports.get(true, 3, 6, 1) as HidControlReports.Reply.Data).bytes)
        assertArrayEquals(byteArrayOf(2), (reports.get(true, 3, 6, 2) as HidControlReports.Reply.Data).bytes)
        assertArrayEquals(byteArrayOf(2), (reports.get(true, 3, 6, 64) as HidControlReports.Reply.Data).bytes)
    }
    @Test fun rejectedWritesPreserveModeAndLedState() {
        val reports = HidControlReports()
        assertEquals(0.toByte(), reports.set(true, 3, 7, byteArrayOf(3)))
        assertEquals(4.toByte(), reports.set(true, 3, 7, byteArrayOf(11)))
        assertEquals(4.toByte(), reports.set(true, 3, 7, byteArrayOf(1, 2)))
        assertEquals(2.toByte(), reports.set(false, 3, 7, byteArrayOf(1)))
        assertEquals(3.toByte(), reports.inputMode)
        assertEquals(0.toByte(), reports.set(false, 2, 8, byteArrayOf(5)))
        assertArrayEquals(byteArrayOf(5), (reports.get(false, 2, 8, 0) as HidControlReports.Reply.Data).bytes)
    }
}
