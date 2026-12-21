package io.github.daoheyan.btyport.receiver.bluetooth

import io.github.daoheyan.btyport.receiver.state.ReceiverConnectionStatus
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverRecoveryPolicyTest {
    @Test
    fun bluetoothReadyRestartsOnlyTheMatchingNeedsActionState() {
        assertTrue(
            ReceiverRecoveryPolicy.shouldRestart(
                listeningRequested = true,
                status = ReceiverConnectionStatus.NEEDS_BLUETOOTH,
                signal = ReceiverRecoveryPolicy.Signal.BLUETOOTH_READY,
            ),
        )
        assertFalse(
            ReceiverRecoveryPolicy.shouldRestart(
                listeningRequested = true,
                status = ReceiverConnectionStatus.LISTENING,
                signal = ReceiverRecoveryPolicy.Signal.BLUETOOTH_READY,
            ),
        )
    }

    @Test
    fun bondedDeviceRestartsOnlyTheMatchingNeedsActionState() {
        assertTrue(
            ReceiverRecoveryPolicy.shouldRestart(
                listeningRequested = true,
                status = ReceiverConnectionStatus.NEEDS_PAIRED_DEVICE,
                signal = ReceiverRecoveryPolicy.Signal.BONDED_DEVICE_AVAILABLE,
            ),
        )
        assertFalse(
            ReceiverRecoveryPolicy.shouldRestart(
                listeningRequested = true,
                status = ReceiverConnectionStatus.CONNECTED,
                signal = ReceiverRecoveryPolicy.Signal.BONDED_DEVICE_AVAILABLE,
            ),
        )
    }

    @Test
    fun explicitStopSuppressesEveryAutomaticRecoverySignal() {
        ReceiverConnectionStatus.entries.forEach { status ->
            ReceiverRecoveryPolicy.Signal.entries.forEach { signal ->
                assertFalse(
                    ReceiverRecoveryPolicy.shouldRestart(
                        listeningRequested = false,
                        status = status,
                        signal = signal,
                    ),
                )
            }
        }
    }

    @Test
    fun automaticStartStartsNewOrActionRequiredServiceButNotActiveSession() {
        assertTrue(
            ReceiverRecoveryPolicy.shouldStartAutomatically(
                listeningAllowed = true,
                serviceCreated = false,
                status = ReceiverConnectionStatus.LISTENING,
            ),
        )
        listOf(
            ReceiverConnectionStatus.STOPPED,
            ReceiverConnectionStatus.NEEDS_PERMISSION,
            ReceiverConnectionStatus.NEEDS_INPUT_METHOD,
        ).forEach { status ->
            assertTrue(
                ReceiverRecoveryPolicy.shouldStartAutomatically(
                    listeningAllowed = true,
                    serviceCreated = true,
                    status = status,
                ),
            )
        }
        listOf(
            ReceiverConnectionStatus.STARTING,
            ReceiverConnectionStatus.LISTENING,
            ReceiverConnectionStatus.HANDSHAKING,
            ReceiverConnectionStatus.CONNECTED,
            ReceiverConnectionStatus.NEEDS_PAIRED_DEVICE,
        ).forEach { status ->
            assertFalse(
                ReceiverRecoveryPolicy.shouldStartAutomatically(
                    listeningAllowed = true,
                    serviceCreated = true,
                    status = status,
                ),
            )
        }
    }

    @Test
    fun explicitStopSuppressesAutomaticStartForEveryLifecycleState() {
        listOf(false, true).forEach { serviceCreated ->
            ReceiverConnectionStatus.entries.forEach { status ->
                assertFalse(
                    ReceiverRecoveryPolicy.shouldStartAutomatically(
                        listeningAllowed = false,
                        serviceCreated = serviceCreated,
                        status = status,
                    ),
                )
            }
        }
    }
}
