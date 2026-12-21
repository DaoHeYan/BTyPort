package io.github.daoheyan.btyport.hid

import io.github.daoheyan.btyport.spp.SppMouseSink
import io.github.daoheyan.btyport.state.SppSessionId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RoutingMouseSinkTest {
    @Test fun nativePtpAndUnavailableNeverEmitRelativeMouseReports() {
        for (route in listOf(io.github.daoheyan.btyport.input.InputRoutes.Pointer.HID_PTP,
            io.github.daoheyan.btyport.input.InputRoutes.Pointer.UNAVAILABLE)) {
            val hid = RecordingMouse(); val spp = RecordingMouse()
            val router = RoutingMouseSink(hid, spp) { route }
            assertFalse(router.captureSession().isCurrent())
            router.update(10, 10, true, false, 0)
            router.click(true); router.pinchBegin(0, 0, 100, 100)
            assertTrue(hid.buttons.isEmpty()); assertTrue(spp.buttons.isEmpty())
            assertTrue(hid.pinch.isEmpty()); assertTrue(spp.pinch.isEmpty())
        }
    }

    @Test fun oldReleaseKeepsOriginalOwnerAfterRouteChange() {
        var route = io.github.daoheyan.btyport.input.InputRoutes.Pointer.HID_MOUSE
        val hid = RecordingMouse(); val spp = RecordingMouse()
        val router = RoutingMouseSink(hid, spp, route = { route })
        val gesture = router.captureSession()
        gesture.update(1, 1, false, false, 0)
        gesture.update(1, 1, true, false, 0)
        gesture.update(1, 1, true, false, 0)
        route = io.github.daoheyan.btyport.input.InputRoutes.Pointer.SPP_MOUSE
        assertFalse(gesture.isCurrent())
        gesture.update(1, 1, true, false, 0)
        gesture.releaseSession()
        assertEquals(false to false, hid.buttons.last())
        assertTrue(spp.buttons.isEmpty())
    }

    private class RecordingMouse : MouseSink {
        val buttons = mutableListOf<Pair<Boolean, Boolean>>()
        val clicks = mutableListOf<Boolean>()
        val scrolls = mutableListOf<Pair<Int, Int>>()
        val pinch = mutableListOf<String>()
        override fun update(dx: Int, dy: Int, left: Boolean, right: Boolean, wheel: Int, hWheel: Int) {
            buttons += left to right
        }
        override fun scrollFine(vDelta: Int, hDelta: Int) { scrolls += vDelta to hDelta }
        override fun click(left: Boolean) { clicks += left }
        override fun pinchBegin(x0: Int, y0: Int, x1: Int, y1: Int) { pinch += "begin" }
        override fun pinchUpdate(x0: Int, y0: Int, x1: Int, y1: Int) { pinch += "update" }
        override fun pinchEnd() { pinch += "end" }
    }

    @Test fun welcomeDuringHidDragStillReleasesHid() = runBlocking {
        var useSpp = false
        val hid = RecordingMouse()
        val sppPackets = mutableListOf<ByteArray>()
        val spp = SppMouseSink(this, { SppSessionId("A", 1) }) { _, packet -> sppPackets += packet; true }
        val router = RoutingMouseSink(hid, spp) { if (useSpp) io.github.daoheyan.btyport.input.InputRoutes.Pointer.SPP_MOUSE else io.github.daoheyan.btyport.input.InputRoutes.Pointer.HID_MOUSE }
        router.update(0, 0, true, false, 0)
        useSpp = true
        router.update(0, 0, false, false, 0)
        assertEquals(listOf(true to false, false to false), hid.buttons)
        assertTrue(sppPackets.isEmpty())
    }

    @Test fun dragKeepsOwnerUntilBothButtonsAreUpInEitherDirection() {
        for (initialSpp in listOf(false, true)) {
            var useSpp = initialSpp
            val hid = RecordingMouse()
            val spp = RecordingMouse()
            val owner = if (initialSpp) spp else hid
            val next = if (initialSpp) hid else spp
            val router = RoutingMouseSink(hid, spp) { if (useSpp) io.github.daoheyan.btyport.input.InputRoutes.Pointer.SPP_MOUSE else io.github.daoheyan.btyport.input.InputRoutes.Pointer.HID_MOUSE }
            router.update(0, 0, true, true, 0)
            useSpp = !initialSpp
            router.update(1, 2, false, true, 0)
            router.update(0, 0, false, false, 0)
            assertEquals(listOf(true to true, false to true, false to false), owner.buttons)
            assertTrue(next.buttons.isEmpty())
            router.update(1, 2, true, false, 0)
            router.update(0, 0, false, false, 0)
            assertEquals(listOf(true to false, false to false), next.buttons)
        }
    }

    @Test fun pinchUpdatesAndEndStayWithOwnerAndNextPinchUsesNewRoute() {
        for (initialSpp in listOf(false, true)) {
            var useSpp = initialSpp
            val hid = RecordingMouse()
            val spp = RecordingMouse()
            val owner = if (initialSpp) spp else hid
            val next = if (initialSpp) hid else spp
            val router = RoutingMouseSink(hid, spp) { if (useSpp) io.github.daoheyan.btyport.input.InputRoutes.Pointer.SPP_MOUSE else io.github.daoheyan.btyport.input.InputRoutes.Pointer.HID_MOUSE }
            router.pinchBegin(0, 0, 100, 100)
            useSpp = !initialSpp
            router.pinchUpdate(1, 1, 99, 99)
            router.pinchEnd()
            assertEquals(listOf("begin", "update", "end"), owner.pinch)
            assertTrue(next.pinch.isEmpty())
            router.pinchBegin(0, 0, 100, 100)
            router.pinchEnd()
            assertEquals(listOf("begin", "end"), next.pinch)
        }
    }

    @Test fun hybridRoutingSplitsPointerToHidAndScrollPinchToSpp() {
        var routes = io.github.daoheyan.btyport.input.InputRoutes(
            pointer = io.github.daoheyan.btyport.input.InputRoutes.Pointer.HID_MOUSE,
            media = io.github.daoheyan.btyport.input.InputRoutes.Media.SPP_CONTROL,
            hidPtpDescriptor = false,
            scroll = io.github.daoheyan.btyport.input.InputRoutes.Pointer.SPP_MOUSE,
            pinch = io.github.daoheyan.btyport.input.InputRoutes.Pointer.SPP_MOUSE,
        )
        val hid = RecordingMouse()
        val spp = RecordingMouse()
        val router = RoutingMouseSink(hid, spp, readRoutes = { routes })

        // Direct calls: drag on HID must not hijack scrollFine away from SPP.
        router.update(1, 2, true, false, 0)
        router.scrollFine(30, -15)
        router.click(true)
        router.pinchBegin(0, 0, 100, 100)
        router.pinchEnd()
        router.update(0, 0, false, false, 0)
        assertEquals(listOf(true to false, false to false), hid.buttons)
        assertEquals(listOf(true), hid.clicks)
        assertTrue(hid.scrolls.isEmpty())
        assertTrue(hid.pinch.isEmpty())
        assertTrue(spp.buttons.isEmpty())
        assertEquals(listOf(30 to -15), spp.scrolls)
        assertEquals(listOf("begin", "end"), spp.pinch)

        // Captured gesture: route fallback stops scroll/pinch updates while keeping HID drag alive,
        // and releaseSession/pinchEnd still release the original pinch owner.
        val gesture = router.captureSession()
        gesture.update(1, 0, true, false, 0)
        gesture.pinchBegin(0, 0, 100, 100)
        routes = routes.copy(
            scroll = io.github.daoheyan.btyport.input.InputRoutes.Pointer.HID_MOUSE,
            pinch = io.github.daoheyan.btyport.input.InputRoutes.Pointer.UNAVAILABLE,
        )
        assertTrue(gesture.isCurrent())
        gesture.scrollFine(60, 0)
        gesture.pinchUpdate(10, 10, 90, 90)
        assertEquals(listOf(30 to -15), spp.scrolls)
        assertEquals(listOf("begin", "end", "begin"), spp.pinch)
        assertTrue(hid.scrolls.isEmpty())
        gesture.releaseSession()
        assertEquals(listOf("begin", "end", "begin", "end"), spp.pinch)
        assertEquals(false to false, hid.buttons.last())

        // Without SPP scroll/pinch, scrollFine falls back to HID and pinch is ignored.
        val hidPinchBeforeFallback = hid.pinch.toList()
        router.reset()
        router.scrollFine(120, 0)
        router.pinchBegin(0, 0, 100, 100)
        assertEquals(listOf(120 to 0), hid.scrolls)
        assertEquals(hidPinchBeforeFallback, hid.pinch)
        assertFalse("begin" in hid.pinch)
        assertEquals(listOf(30 to -15), spp.scrolls)
    }

    @Test fun hybridResetBlocksOldScrollAndPinchUpdatesButAllowsPinchEnd() {
        val routes = io.github.daoheyan.btyport.input.InputRoutes(
            pointer = io.github.daoheyan.btyport.input.InputRoutes.Pointer.HID_MOUSE,
            media = io.github.daoheyan.btyport.input.InputRoutes.Media.SPP_CONTROL,
            hidPtpDescriptor = false,
            scroll = io.github.daoheyan.btyport.input.InputRoutes.Pointer.SPP_MOUSE,
            pinch = io.github.daoheyan.btyport.input.InputRoutes.Pointer.SPP_MOUSE,
        )
        val hid = RecordingMouse()
        val spp = RecordingMouse()
        val router = RoutingMouseSink(hid, spp, readRoutes = { routes })
        val gesture = router.captureSession()
        gesture.pinchBegin(0, 0, 100, 100)
        router.reset()
        assertFalse(gesture.isCurrent())
        gesture.scrollFine(40, 0)
        gesture.pinchUpdate(1, 2, 3, 4)
        gesture.pinchEnd()
        assertTrue(spp.scrolls.isEmpty())
        assertEquals(listOf("begin", "end"), spp.pinch)
    }
}
