package io.github.daoheyan.btyport.hid

import io.github.daoheyan.btyport.input.InputRoutes

class RoutingMouseSink(
    private val hidMouse: MouseSink,
    private val sppMouse: MouseSink,
    private val order: (MouseSink) -> MouseSink = { it },
    private val readRoutes: (() -> InputRoutes)? = null,
    private val route: () -> InputRoutes.Pointer = { InputRoutes.Pointer.UNAVAILABLE },
) : MouseSink {
    // A gesture owns its transport until release; WELCOME can enable SPP mid-drag.
    private var dragSink: MouseSink? = null
    private var pinchSink: MouseSink? = null
    private var generation = 0L

    private fun currentRoutes(): InputRoutes = readRoutes?.invoke() ?: run {
        val pointer = route()
        InputRoutes(
            pointer = pointer,
            media = InputRoutes.Media.UNAVAILABLE,
            hidPtpDescriptor = pointer == InputRoutes.Pointer.HID_PTP,
            scroll = pointer,
            pinch = pointer,
        )
    }

    private fun sinkFor(pointerRoute: InputRoutes.Pointer): MouseSink? = when (pointerRoute) {
        InputRoutes.Pointer.HID_MOUSE -> hidMouse
        InputRoutes.Pointer.SPP_MOUSE -> sppMouse
        else -> null
    }

    private fun currentSink(): MouseSink? = sinkFor(currentRoutes().pointer)
    private fun currentScrollSink(): MouseSink? = sinkFor(currentRoutes().scroll)
    private fun currentPinchSink(): MouseSink? = sinkFor(currentRoutes().pinch)

    private object Unavailable : MouseSink {
        override fun isCurrent() = false
        override fun update(dx: Int, dy: Int, left: Boolean, right: Boolean, wheel: Int, hWheel: Int) { }
        override fun click(left: Boolean) { }
    }

    override fun captureSession(): MouseSink = captureMouse(checkRoute = true)

    private inner class RoutedSession(
        private val acceptedGeneration: Long,
        private val selected: MouseSink,
        private val captured: MouseSink,
        private val selectedScroll: MouseSink?,
        private val capturedScroll: MouseSink?,
        private val selectedPinch: MouseSink?,
        private val capturedPinch: MouseSink?,
        private val checkRoute: Boolean,
    ) : MouseSink {
        private var pinchActive = false

        override fun captureSession(): MouseSink = this
        override fun isCurrent(): Boolean =
            generation == acceptedGeneration && (!checkRoute || currentSink() === selected) && captured.isCurrent()
        private fun isScrollCurrent(): Boolean =
            capturedScroll != null &&
                generation == acceptedGeneration &&
                (!checkRoute || currentScrollSink() === selectedScroll) &&
                capturedScroll.isCurrent()
        private fun isPinchCurrent(): Boolean =
            capturedPinch != null &&
                generation == acceptedGeneration &&
                (!checkRoute || currentPinchSink() === selectedPinch) &&
                capturedPinch.isCurrent()
        override suspend fun awaitIdle() = captured.awaitIdle()
        override suspend fun awaitRelease() = captured.awaitRelease()
        override fun releaseSession() {
            captured.releaseSession()
            if (pinchActive && capturedPinch !== captured) {
                pinchActive = false
                capturedPinch?.pinchEnd()
            }
        }
        override fun update(dx: Int, dy: Int, left: Boolean, right: Boolean, wheel: Int, hWheel: Int) {
            if (!isCurrent()) return
            captured.update(dx, dy, left, right, wheel, hWheel)
        }
        override fun scrollFine(vDelta: Int, hDelta: Int) {
            if (!isScrollCurrent()) return
            capturedScroll?.scrollFine(vDelta, hDelta)
        }
        override fun click(left: Boolean) {
            if (!isCurrent()) return
            captured.click(left)
        }
        override fun pinchBegin(x0: Int, y0: Int, x1: Int, y1: Int) {
            if (!isPinchCurrent()) return
            pinchActive = true
            capturedPinch?.pinchBegin(x0, y0, x1, y1)
        }
        override fun pinchUpdate(x0: Int, y0: Int, x1: Int, y1: Int) {
            if (!isPinchCurrent()) return
            capturedPinch?.pinchUpdate(x0, y0, x1, y1)
        }
        override fun pinchEnd() {
            pinchActive = false
            capturedPinch?.pinchEnd()
        }
    }

    private fun captureMouse(checkRoute: Boolean): MouseSink {
        val acceptedGeneration = generation
        val routesSnapshot = currentRoutes()
        val selected = sinkFor(routesSnapshot.pointer) ?: return Unavailable
        val captured = selected.captureSession()
        val selectedScroll = sinkFor(routesSnapshot.scroll)
        val capturedScroll = when {
            selectedScroll === selected -> captured
            selectedScroll != null -> selectedScroll.captureSession()
            else -> null
        }
        val selectedPinch = sinkFor(routesSnapshot.pinch)
        val capturedPinch = when {
            selectedPinch === selected -> captured
            selectedPinch === selectedScroll -> capturedScroll
            selectedPinch != null -> selectedPinch.captureSession()
            else -> null
        }
        return order(
            RoutedSession(
                acceptedGeneration = acceptedGeneration,
                selected = selected,
                captured = captured,
                selectedScroll = selectedScroll,
                capturedScroll = capturedScroll,
                selectedPinch = selectedPinch,
                capturedPinch = capturedPinch,
                checkRoute = checkRoute,
            )
        )
    }

    private fun captureScroll(checkRoute: Boolean): MouseSink {
        val acceptedGeneration = generation
        val selected = sinkFor(currentRoutes().scroll) ?: return Unavailable
        val captured = selected.captureSession()
        return order(
            RoutedSession(
                acceptedGeneration = acceptedGeneration,
                selected = selected,
                captured = captured,
                selectedScroll = selected,
                capturedScroll = captured,
                selectedPinch = null,
                capturedPinch = null,
                checkRoute = checkRoute,
            )
        )
    }

    /** Sender cleanup releases buttons separately; never forward old pinch-end to a new route. */
    fun reset() {
        generation++
        dragSink = null
        pinchSink = null
    }

    override fun update(dx: Int, dy: Int, left: Boolean, right: Boolean, wheel: Int, hWheel: Int) {
        val sink = dragSink ?: captureMouse(checkRoute = false)
        if ((left || right) && dragSink == null) {
            dragSink = sink
        }
        sink.update(dx, dy, left, right, wheel, hWheel)
        if (!left && !right) dragSink = null
    }

    override fun scrollFine(vDelta: Int, hDelta: Int) {
        captureScroll(checkRoute = false).scrollFine(vDelta, hDelta)
    }

    override fun click(left: Boolean) {
        (dragSink ?: captureSession()).click(left)
    }

    override fun pinchBegin(x0: Int, y0: Int, x1: Int, y1: Int) {
        pinchSink?.pinchEnd()
        pinchSink = null
        val sink = currentPinchSink() ?: return
        pinchSink = sink
        sink.pinchBegin(x0, y0, x1, y1)
    }

    override fun pinchUpdate(x0: Int, y0: Int, x1: Int, y1: Int) {
        pinchSink?.pinchUpdate(x0, y0, x1, y1)
    }

    override fun pinchEnd() {
        pinchSink?.pinchEnd()
        pinchSink = null
    }
}
