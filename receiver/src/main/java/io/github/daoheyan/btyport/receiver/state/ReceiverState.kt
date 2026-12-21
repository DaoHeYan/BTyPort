package io.github.daoheyan.btyport.receiver.state

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class ReceiverConnectionStatus {
    STOPPED,
    STARTING,
    NEEDS_PERMISSION,
    NEEDS_BLUETOOTH,
    NEEDS_PAIRED_DEVICE,
    NEEDS_INPUT_METHOD,
    BLUETOOTH_UNAVAILABLE,
    LISTENING,
    HANDSHAKING,
    CONNECTED,
    ERROR,
}

enum class EditorAvailability {
    NONE,
    READY,
    SENSITIVE,
}

data class ReceiverUiState(
    val connectionStatus: ReceiverConnectionStatus = ReceiverConnectionStatus.STOPPED,
    val peerLabel: String? = null,
    val editorAvailability: EditorAvailability = EditorAvailability.NONE,
)

object ReceiverStateStore {
    private val mutableState = MutableStateFlow(ReceiverUiState())
    val state = mutableState.asStateFlow()

    fun updateConnection(status: ReceiverConnectionStatus, peerLabel: String? = null) {
        mutableState.update { it.copy(connectionStatus = status, peerLabel = peerLabel) }
    }

    fun updateEditor(availability: EditorAvailability) {
        mutableState.update { it.copy(editorAvailability = availability) }
    }
}
