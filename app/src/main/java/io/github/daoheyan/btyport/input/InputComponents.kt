package io.github.daoheyan.btyport.input

import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import io.github.daoheyan.btyport.connection.BtServiceBinding
import io.github.daoheyan.btyport.connection.InputDestination
import io.github.daoheyan.btyport.connection.SppNeed
import io.github.daoheyan.btyport.connection.attemptHidCleanup
import io.github.daoheyan.btyport.databinding.ActivityMainBinding
import io.github.daoheyan.btyport.hid.ConnectionHidReportSink
import io.github.daoheyan.btyport.hid.HidConsumerSender
import io.github.daoheyan.btyport.hid.HidKeyboardSender
import io.github.daoheyan.btyport.hid.HidMouseSender
import io.github.daoheyan.btyport.hid.HidScope
import io.github.daoheyan.btyport.hid.HidTouchpadSender
import io.github.daoheyan.btyport.hid.RoutingMouseSink
import io.github.daoheyan.btyport.spp.SppMouseSink
import io.github.daoheyan.btyport.spp.SppScope

/**
 * The input senders, pointer routing and IME bridge of one MainActivity. The Activity only
 * binds views to these and forwards lifecycle; replacing the UI does not touch input logic.
 *
 * Every sender uses a process-scoped scope (HidScope.scope / SppScope.scope), never the
 * lifecycleScope: Activity death must not cancel an in-flight release or flush (see HidScope).
 * With no bound Service, the sinks are no-ops.
 */
class InputComponents(
    activity: AppCompatActivity,
    binding: ActivityMainBinding,
    private val serviceBinding: BtServiceBinding,
    mode: () -> InputMode,
) {
    private val reportSink = ConnectionHidReportSink(serviceBinding)
    val consumer = HidConsumerSender(scope = HidScope.scope, sink = reportSink)
    private val mouse = HidMouseSender(scope = HidScope.scope, sink = reportSink)
    val touchpad = HidTouchpadSender(scope = HidScope.scope, sink = reportSink)
    val keyboard = HidKeyboardSender(
        scope = HidScope.scope,
        sink = reportSink,
        mode = mode,
        captureSppFallback = {
            val destination = InputDestination.capture(serviceBinding, SppNeed.TEXT)
            val send: suspend (String) -> io.github.daoheyan.btyport.spp.SppDeliveryResult = { text ->
                destination?.sendText(text) ?: io.github.daoheyan.btyport.spp.SppDeliveryResult.FAILED
            }
            send
        },
        captureSppEditKey = {
            InputDestination.capture(serviceBinding, SppNeed.EDIT_KEYS)?.let { destination ->
                val send: suspend (Byte, Int) -> io.github.daoheyan.btyport.spp.SppDeliveryResult =
                    { action, count -> destination.sendKeyAction(action, count) }
                send
            }
        },
    )
    val textInput = TextInputBridge(
        activity = activity,
        binding = binding,
        hidKeyboard = keyboard,
        captureTextOwner = { InputDestination.capture(serviceBinding, SppNeed.TEXT) },
    )
    private val sppMouse = SppMouseSink(serviceBinding, SppScope.scope)
    val routingMouse = RoutingMouseSink(
        hidMouse = mouse,
        sppMouse = sppMouse,
        readRoutes = ::routes,
        order = { sink -> textInput.orderPointer(sink) },
    )

    fun routes(): InputRoutes = serviceBinding.commands?.inputRoutes() ?: InputRoutes.UNAVAILABLE

    /** Sends now through the current routes; false lets the caller fall back to HID. */
    fun sendMedia(key: String): Boolean =
        routes().media == InputRoutes.Media.SPP_CONTROL && serviceBinding.commands?.sppSendMediaKey(key) == true

    /** Binds a media key to the SPP session accepted now, for an ordered later send. */
    fun captureMedia(key: String): (() -> Boolean)? =
        InputDestination.capture(serviceBinding, SppNeed.MEDIA)?.let { destination -> { destination.sendMedia(key) } }

    /**
     * Best-effort immediate all-up for every sender, without the send mutex (the link may be
     * gone). A failed sender must not skip the others; returning only means a local attempt.
     */
    fun resetImmediately() {
        attemptHidCleanup(listOf(
            "consumer" to { consumer.resetImmediately(); true },
            "mouse" to { mouse.resetImmediately(); true },
            "touchpad" to { touchpad.resetImmediately(); true },
            "keyboard" to { keyboard.resetImmediately(); true },
            "sppMouse" to { sppMouse.resetImmediately(); true },
        )) { name, e -> Log.w("BT_Input", "$name reset 權限失效", e) }
    }
}
