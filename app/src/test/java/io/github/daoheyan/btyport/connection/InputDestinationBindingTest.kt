package io.github.daoheyan.btyport.connection

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.content.ContextWrapper
import android.os.Handler
import io.github.daoheyan.btyport.ProcessLifecycleStateMachine
import io.github.daoheyan.btyport.protocol.SppProtocol
import io.github.daoheyan.btyport.spp.SppDeliveryResult
import io.github.daoheyan.btyport.state.SppSessionId
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** A rebind to the same process-wide ConnectionCommands must still retire earlier destinations. */
class InputDestinationBindingTest {
    private val controller = BluetoothController
    private val hid = BluetoothHidDevice()
    private val host = BluetoothDevice("AA:BB:CC:DD:EE:01")
    private val lifecycle = ProcessLifecycleStateMachine().apply {
        requestRunning()
        markInitialized()
    }
    private val commands = ConnectionCommands(lifecycle)
    private val binding = BtServiceBinding(ContextWrapper(null))

    @Before fun start() {
        Handler.reset()
        controller.setLinkStateForTest(radioReady = true)
        controller.invalidateHidCallbacks()
        controller.configureTouchpadMode(false)
        controller.setLinkStateForTest(hid = hid, host = host, pending = null, last = host.address, autoPair = true)
        controller.binder.markRegistered(false)
    }

    @After fun stop() {
        controller.invalidateHidCallbacks()
        controller.binder.markUnregistered()
        controller.setLinkStateForTest(hid = null, host = null, pending = null, last = null, autoPair = true)
        Handler.reset()
    }

    @Test fun unbindThenRebindToSameCommandsRetiresEarlierDestination() = runBlocking {
        binding.onConnected(commands)
        val firstGeneration = binding.bindingGeneration
        val old = checkNotNull(InputDestination.capture(binding)) { "Fixture link is not ready" }
        assertTrue(old.isCurrent())

        binding.unbind()
        assertFalse(old.isCurrent())
        binding.onConnected(commands)
        assertSame("The Service hands out the same process-wide commands", commands, binding.commands)
        assertTrue(binding.bindingGeneration > firstGeneration)

        assertFalse(old.isCurrent())
        assertFalse(old.sendHidReport(1, byteArrayOf(0)))
        assertEquals(SppDeliveryResult.FAILED, old.sendText("stale"))
        val withSpp = old.copyWithSpp(SppSessionId(host.address, 1))
        assertEquals(SppDeliveryResult.FAILED, withSpp.sendText("stale"))
        assertEquals(SppDeliveryResult.FAILED, withSpp.sendKeyAction(SppProtocol.KEY_ACTION_ENTER, 1))
        assertFalse(withSpp.sendMedia("volume_up"))

        val fresh = checkNotNull(InputDestination.capture(binding))
        assertTrue(fresh.isCurrent())
        assertEquals("Same HID link", old.hid, fresh.hid)
        assertNotEquals("A rebind is a different destination", old, fresh)
    }

    @Test fun serviceDisconnectAlsoRetiresDestination() {
        binding.onConnected(commands)
        val old = checkNotNull(InputDestination.capture(binding))
        binding.onDisconnected()
        binding.onConnected(commands)
        assertFalse(old.isCurrent())
        assertTrue(checkNotNull(InputDestination.capture(binding)).isCurrent())
    }

    @Test fun noBindingMeansNoCapture() {
        assertNull(InputDestination.capture(binding))
        binding.onConnected(null)
        assertNull(InputDestination.capture(binding))
    }

    /** SPP-bound sends need a session; the binding check must fail before any SPP lookup. */
    private fun InputDestination.copyWithSpp(spp: SppSessionId): InputDestination {
        val ctor = InputDestination::class.java.declaredConstructors.single { it.parameterCount == 5 }
        ctor.isAccessible = true
        fun field(name: String) = InputDestination::class.java.getDeclaredField(name).apply { isAccessible = true }.get(this)
        return ctor.newInstance(field("binding"), field("commands"), field("bindingGeneration"), hid, spp) as InputDestination
    }
}
