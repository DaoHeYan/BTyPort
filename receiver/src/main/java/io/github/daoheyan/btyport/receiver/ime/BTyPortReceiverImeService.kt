package io.github.daoheyan.btyport.receiver.ime

import android.app.KeyguardManager
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Build
import android.os.Looper
import android.os.PowerManager
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import io.github.daoheyan.btyport.protocol.SppProtocol
import io.github.daoheyan.btyport.receiver.R
import io.github.daoheyan.btyport.receiver.ReceiverLocales
import io.github.daoheyan.btyport.receiver.bluetooth.SppReceiverService
import io.github.daoheyan.btyport.receiver.state.EditorAvailability
import io.github.daoheyan.btyport.receiver.state.ReceiverConnectionStatus
import io.github.daoheyan.btyport.receiver.state.ReceiverStateStore
import io.github.daoheyan.btyport.receiver.state.ReceiverUiState
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Status-only IME endpoint for remote SPP text.
 *
 * The input view only reports connection state and has no touch keys. Delivery is
 * authorized by the editor epoch, InputConnection, screen/keyguard state, and policy.
 */
class BTyPortReceiverImeService : InputMethodService(), ImeEditorBridge.Endpoint {
    private val editorEpoch = AtomicLong(0L)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var keyguardManager: KeyguardManager
    private lateinit var powerManager: PowerManager
    private var activeEditorInfo: EditorInfo? = null
    private var inputBound = false
    private var inputStarted = false
    private var connectionStatusView: TextView? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        keyguardManager = getSystemService(KeyguardManager::class.java)
        powerManager = getSystemService(PowerManager::class.java)
        ImeEditorBridge.attach(this)
        serviceScope.launch {
            ReceiverStateStore.state.collectLatest(::renderConnectionStatus)
        }
        SppReceiverService.startAutomaticallyIfConfigured(this)
    }

    override fun onCreateInputView(): View {
        val parent = window?.window?.decorView as? ViewGroup
        val view = layoutInflater.inflate(R.layout.ime_receiver_status, parent, false)
        connectionStatusView = view.findViewById(R.id.ime_connection_status)
        renderConnectionStatus(ReceiverStateStore.state.value)
        return view
    }

    override fun onEvaluateInputViewShown(): Boolean {
        super.onEvaluateInputViewShown()
        return (activeEditorInfo ?: currentInputEditorInfo)?.let(EditorPolicy::isSupported) == true
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onBindInput() {
        super.onBindInput()
        advanceEpoch()
        inputBound = true
        inputStarted = false
        activeEditorInfo = null
        refreshEditorAvailability()
        SppReceiverService.startAutomaticallyIfConfigured(this)
    }

    override fun onUnbindInput() {
        advanceEpoch()
        inputBound = false
        inputStarted = false
        activeEditorInfo = null
        refreshEditorAvailability()
        super.onUnbindInput()
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        advanceEpoch()
        inputStarted = true
        activeEditorInfo = attribute
        refreshEditorAvailability()
        SppReceiverService.startAutomaticallyIfConfigured(this)
        if (attribute != null && EditorPolicy.isSupported(attribute)) {
            requestStatusView()
        } else if (isInputViewShown) {
            requestHideSelf(0)
        }
    }

    override fun onFinishInput() {
        advanceEpoch()
        inputStarted = false
        activeEditorInfo = null
        refreshEditorAvailability()
        super.onFinishInput()
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        advanceEpoch()
        inputBound = false
        inputStarted = false
        activeEditorInfo = null
        ReceiverStateStore.updateEditor(EditorAvailability.NONE)
        ImeEditorBridge.detach(this)
        connectionStatusView = null
        serviceScope.cancel()
        SppReceiverService.stopIfInputMethodLost(this)
        super.onDestroy()
    }

    override fun currentEpoch(): Long = editorEpoch.get()

    override fun invalidateEpoch(expectedEpoch: Long) {
        val next = nextEpoch(expectedEpoch)
        if (editorEpoch.compareAndSet(expectedEpoch, next)) {
            mainHandler.post(::refreshEditorAvailability)
        }
    }

    override fun deliverOnMain(
        text: String,
        expectedEpoch: Long,
        attempt: DeliveryAttempt,
    ): DeliveryResult = deliverAuthorized(expectedEpoch, attempt, { editorInfo ->
        if (EditorPolicy.allowsText(editorInfo, text)) null else DeliveryResult.NEWLINE_NOT_ALLOWED
    }) { _, connection ->
        deliverText(connection, text)
    }

    override fun deliverEditOnMain(
        action: Byte,
        count: Int,
        expectedEpoch: Long,
        attempt: DeliveryAttempt,
    ): DeliveryResult = deliverAuthorized(expectedEpoch, attempt) { editorInfo, connection ->
        when (action) {
            SppProtocol.KEY_ACTION_BACKSPACE -> deliverBackspace(connection, count)
            SppProtocol.KEY_ACTION_ENTER -> deliverEnterKey(editorInfo, connection, count)
            else -> DeliveryResult.UNSUPPORTED_EDITOR
        }
    }

    private fun deliverEnterKey(
        editorInfo: EditorInfo,
        connection: InputConnection,
        count: Int,
    ): DeliveryResult {
        val imeAction = EditorPolicy.defaultEnterAction(editorInfo)
        repeat(count) {
            val handled = if (imeAction != null) {
                connection.performEditorAction(imeAction)
            } else {
                connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)) &&
                    connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
            }
            if (!handled) return DeliveryResult.INPUT_CONNECTION_REJECTED
        }
        return DeliveryResult.ACCEPTED
    }

    private inline fun deliverAuthorized(
        expectedEpoch: Long,
        attempt: DeliveryAttempt,
        editorCheck: (EditorInfo) -> DeliveryResult? = { null },
        apply: (EditorInfo, InputConnection) -> DeliveryResult,
    ): DeliveryResult {
        check(Looper.myLooper() == Looper.getMainLooper())

        if (attempt.isCancelled) return DeliveryResult.DELIVERY_TIMEOUT
        if (expectedEpoch != editorEpoch.get()) return DeliveryResult.STALE_EDITOR

        if (!hasActiveFrameworkInput()) {
            ReceiverStateStore.updateEditor(EditorAvailability.NONE)
            return DeliveryResult.NO_ACTIVE_EDITOR
        }
        val editorInfo = activeEditorInfo ?: run {
            ReceiverStateStore.updateEditor(EditorAvailability.NONE)
            return DeliveryResult.NO_ACTIVE_EDITOR
        }
        if (!powerManager.isInteractive) {
            ReceiverStateStore.updateEditor(EditorAvailability.NONE)
            return DeliveryResult.DEVICE_NOT_INTERACTIVE
        }
        if (isKeyguardBlockingInput()) {
            ReceiverStateStore.updateEditor(EditorAvailability.NONE)
            return DeliveryResult.DEVICE_LOCKED
        }
        if (!EditorPolicy.isSupported(editorInfo)) {
            ReceiverStateStore.updateEditor(EditorAvailability.NONE)
            return DeliveryResult.UNSUPPORTED_EDITOR
        }
        if (EditorPolicy.isSensitive(editorInfo)) {
            ReceiverStateStore.updateEditor(EditorAvailability.SENSITIVE)
            return DeliveryResult.SENSITIVE_FIELD
        }
        editorCheck(editorInfo)?.let { return it }

        val connection = currentInputConnection ?: run {
            ReceiverStateStore.updateEditor(EditorAvailability.NONE)
            return DeliveryResult.INPUT_CONNECTION_UNAVAILABLE
        }

        // Recheck immediately before the one irreversible operation. A focus change,
        // endpoint replacement, or bridge timeout must invalidate queued work first.
        if (expectedEpoch != editorEpoch.get()) return DeliveryResult.STALE_EDITOR
        if (!hasActiveFrameworkInput()) return DeliveryResult.NO_ACTIVE_EDITOR
        if (!powerManager.isInteractive) return DeliveryResult.DEVICE_NOT_INTERACTIVE
        if (isKeyguardBlockingInput()) return DeliveryResult.DEVICE_LOCKED
        if (!attempt.claimCommit()) return DeliveryResult.DELIVERY_TIMEOUT

        return try {
            apply(editorInfo, connection)
        } catch (_: RuntimeException) {
            DeliveryResult.INPUT_CONNECTION_REJECTED
        }
    }

    private fun refreshEditorAvailability() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(::refreshEditorAvailability)
            return
        }

        val editorInfo = activeEditorInfo
        val availability = when {
            !hasActiveFrameworkInput() -> EditorAvailability.NONE
            editorInfo == null -> EditorAvailability.NONE
            !powerManager.isInteractive -> EditorAvailability.NONE
            isKeyguardBlockingInput() -> EditorAvailability.NONE
            currentInputConnection == null -> EditorAvailability.NONE
            !EditorPolicy.isSupported(editorInfo) -> EditorAvailability.NONE
            EditorPolicy.isSensitive(editorInfo) -> EditorAvailability.SENSITIVE
            else -> EditorAvailability.READY
        }
        ReceiverStateStore.updateEditor(availability)
    }

    private fun hasActiveFrameworkInput(): Boolean =
        inputBound && inputStarted && getCurrentInputStarted()

    private fun isKeyguardBlockingInput(): Boolean =
        keyguardManager.isKeyguardLocked || keyguardManager.isDeviceLocked

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        renderConnectionStatus(ReceiverStateStore.state.value)
    }

    private fun renderConnectionStatus(state: ReceiverUiState) {
        val localized = ReceiverLocales.localizedContext(this)
        connectionStatusView?.text = when (state.connectionStatus) {
            ReceiverConnectionStatus.CONNECTED -> localized.getString(
                R.string.ime_panel_connected,
                state.peerLabel.orEmpty(),
            )
            ReceiverConnectionStatus.LISTENING -> localized.getString(R.string.ime_panel_waiting)
            ReceiverConnectionStatus.STARTING,
            ReceiverConnectionStatus.HANDSHAKING,
            -> localized.getString(R.string.ime_panel_starting)
            else -> localized.getString(R.string.ime_panel_needs_action)
        }
    }

    @Suppress("DEPRECATION")
    private fun requestStatusView() {
        mainHandler.post {
            val info = activeEditorInfo
            if (!inputStarted || info == null || !EditorPolicy.isSupported(info)) return@post
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                requestShowSelf(InputMethodManager.SHOW_IMPLICIT)
            } else {
                val token = window?.window?.attributes?.token ?: return@post
                getSystemService(InputMethodManager::class.java).showSoftInputFromInputMethod(
                    token,
                    InputMethodManager.SHOW_IMPLICIT,
                )
            }
        }
    }

    private fun advanceEpoch(): Long = editorEpoch.updateAndGet(::nextEpoch)

    private fun nextEpoch(current: Long): Long =
        if (current == Long.MAX_VALUE) 0L else current + 1L

    companion object {
        @Volatile private var activeInstance: BTyPortReceiverImeService? = null
        internal const val MAX_COMMIT_CHUNK_UTF16 = 32_768

        internal fun splitTextChunks(
            text: String,
            maxChunkUtf16: Int = MAX_COMMIT_CHUNK_UTF16,
        ): List<String> {
            require(maxChunkUtf16 > 0) { "maxChunkUtf16 must be positive" }
            if (text.length <= maxChunkUtf16) return listOf(text)
            val chunks = ArrayList<String>((text.length + maxChunkUtf16 - 1) / maxChunkUtf16)
            var offset = 0
            while (offset < text.length) {
                var end = minOf(offset + maxChunkUtf16, text.length)
                if (end < text.length && Character.isHighSurrogate(text[end - 1])) {
                    end -= 1
                }
                if (end == offset) {
                    end = minOf(offset + 1, text.length)
                }
                chunks.add(text.substring(offset, end))
                offset = end
            }
            return chunks
        }

        internal fun deliverText(connection: InputConnection, text: String): DeliveryResult {
            val chunks = splitTextChunks(text)
            if (chunks.size == 1) {
                return if (connection.commitText(chunks[0], 1)) DeliveryResult.ACCEPTED
                else DeliveryResult.INPUT_CONNECTION_REJECTED
            }
            connection.beginBatchEdit()
            try {
                for (chunk in chunks) {
                    if (!connection.commitText(chunk, 1)) {
                        return DeliveryResult.INPUT_CONNECTION_REJECTED
                    }
                }
                return DeliveryResult.ACCEPTED
            } finally {
                connection.endBatchEdit()
            }
        }

        internal fun deliverBackspace(connection: InputConnection, count: Int): DeliveryResult {
            var remaining = count
            val selected = connection.getSelectedText(0)
            if (!selected.isNullOrEmpty()) {
                if (!connection.commitText("", 1)) return DeliveryResult.INPUT_CONNECTION_REJECTED
                remaining -= 1
            }
            if (remaining <= 0) return DeliveryResult.ACCEPTED
            return if (connection.deleteSurroundingTextInCodePoints(remaining, 0)) DeliveryResult.ACCEPTED
            else DeliveryResult.INPUT_CONNECTION_REJECTED
        }

        fun refreshLocale() {
            val ime = activeInstance ?: return
            ime.mainHandler.post { ime.renderConnectionStatus(ReceiverStateStore.state.value) }
        }
    }
}
