package io.github.daoheyan.btyport.spp

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.SystemClock
import android.util.Log
import io.github.daoheyan.btyport.protocol.SppCapabilities
import io.github.daoheyan.btyport.protocol.SppFrame
import io.github.daoheyan.btyport.protocol.SppFrameType
import io.github.daoheyan.btyport.protocol.SppIncompatiblePeerException
import io.github.daoheyan.btyport.protocol.SppProtocol
import io.github.daoheyan.btyport.protocol.StagedText
import io.github.daoheyan.btyport.state.SppConnectionStatus
import io.github.daoheyan.btyport.state.SppPhase
import io.github.daoheyan.btyport.state.SppSessionId
import io.github.daoheyan.btyport.state.SppStatusEvent
import io.github.daoheyan.btyport.state.SppStatusReason
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.InputStream
import java.io.OutputStream
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.UUID

@SuppressLint("MissingPermission")
object SppController {
    private const val TAG = "SppController"
    // Existing compatibility timings, not measured minimum safe values.
    // Bound the blocking connect attempt; socket cleanup still owns its completion barrier.
    private const val CONNECT_TIMEOUT_MS = 8_000L
    // Temporary HID mouse window when Windows UIPI blocks SendInput over an elevated target.
    private const val POINTER_FALLBACK_WINDOW_MS = 5_000L
    // Check peer liveness between text transactions; active text suppresses missed-pong counting.
    private const val HEARTBEAT_INTERVAL_MS = 3_500L
    private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    private var session: SppSession? = null
    @Volatile
    private var statusListener: ((SppStatusEvent) -> Unit)? = null
    private val mutableConnectionState = MutableStateFlow(SppConnectionStatus())
    val connectionState = mutableConnectionState.asStateFlow()
    private var userDisabledAddress: String? = null

    // State
    // 目標、jobs 與 generation 一律由 connectLock 保護。
    private var lastDevice: BluetoothDevice? = null
    internal val capabilities: SppCapabilities?
        get() = synchronized(connectLock) { session?.capabilities }

    // 防止 connect()/disconnect() 在多執行緒（UI thread / binder thread / coroutine）並發
    // 互踩——race 下會留下兩條 connectionJob 對著不同 socket 在跑。
    private val connectLock = Any()

    // socket.close 可能阻塞；資源雖已從 current session 摘除，後續 disconnect 仍必須等待
    // 先前的 close。計數涵蓋同時存在的舊 session，waiter 只在全部 close 完成後收到結果。
    private var pendingSocketCloses = 0
    // A cancelled worker can still return a socket from blocking creation/connect/stream APIs.
    // Reserve before dispatch, and release only after that worker has registered its late close.
    private var pendingConnections = 0
    private var pendingSocketClosesClean = true
    private val socketCloseWaiters = mutableListOf<(Boolean) -> Unit>()

    // 檢查代次與修改共享狀態必須在同一個 lock 區段；單獨 volatile 檢查仍有競爭窗口。
    private var connectionGeneration: Long = 0

    // StateFlow updates and statusListener callbacks must run after connectLock is released:
    // Main.immediate collectors can re-enter BluetoothController (hidReportSessionLock) inline.
    private data class PendingNotification(
        val state: SppConnectionStatus? = null,
        val event: SppStatusEvent? = null,
    )
    private val pendingNotifications = ArrayDeque<PendingNotification>()
    private val notificationDraining = AtomicBoolean(false)

    // One sender for the process-level controller; replacing a transport must not replace its mutex.
    private val textSender = SppTextSender(object : SppTextSender.SessionAccess {
        override fun beginText(request: SppTextRequest): Boolean =
            beginCommandLocked(request.generation, request.sessionOutbox)
        override fun finishText(request: SppTextRequest) =
            finishCommandLocked(request.generation, request.sessionOutbox)
        override fun fail(request: SppTextRequest, reason: SppStatusReason) {
            handleDisconnect(reason, request.generation)
        }
        override fun beginKeyAction(request: SppKeyActionRequest): Boolean =
            beginCommandLocked(request.generation, request.sessionOutbox)
        override fun finishKeyAction(request: SppKeyActionRequest) =
            finishCommandLocked(request.generation, request.sessionOutbox)
        override fun failKeyAction(request: SppKeyActionRequest, reason: SppStatusReason) {
            handleDisconnect(reason, request.generation)
        }
    })

    private fun beginCommandLocked(generation: Long, outbox: SppOutbox): Boolean = synchronized(connectLock) {
        val active = session?.takeIf { it.ready && it.id.generation == generation && it.outbox === outbox } ?: return false
        active.textInFlight = true
        true
    }

    private fun finishCommandLocked(generation: Long, outbox: SppOutbox) = synchronized(connectLock) {
        session?.takeIf { it.id.generation == generation && it.outbox === outbox }?.textInFlight = false
    }

    private var manualDisconnect = false

    fun connect(device: BluetoothDevice) = connectInternal(device)

    /**
     * Triggered on new Bluetooth (HID / ACL) connection.
     * Activity recreation or repeated ACL events must not override an explicit user off command
     * for the current session.
     */
    fun connectAutomatically(device: BluetoothDevice) {
        connectInternal(device, respectUserDisabled = true)
    }

    fun disconnectByUser(address: String?) {
        disconnectInternal(setUserDisabled = true, disabledAddress = address, onClosed = {})
    }

    private fun connectInternal(device: BluetoothDevice, respectUserDisabled: Boolean = false) {
        val oldSocket = synchronized(connectLock) {
            if (respectUserDisabled && userDisabledAddress == device.address) return
            if (session?.socketConnected == true && lastDevice?.address == device.address) return
            if (lastDevice?.address == device.address && session?.connectionJob?.isActive == true) return
            val switching = session?.socketConnected == true
            val previousSession = currentSessionIdLocked()
            manualDisconnect = false
            userDisabledAddress = null
            val detached = detachLocked()
            if (detached != null) pendingSocketCloses++
            lastDevice = device
            val myGen = connectionGeneration
            lateinit var active: SppSession
            active = SppSession(
                id = SppSessionId(device.address, myGen),
                parentScope = SppScope.scope,
                onOutboxOverflow = {
                    // Dispatch asynchronously so overflow during sendTouch/sendControl cannot
                    // re-enter disconnect/notification delivery while callers hold HID locks.
                    SppScope.scope.launch { handleDisconnect(SppStatusReason.OUTBOX_FULL, myGen) }
                },
                onOutboundProgress = {
                    synchronized(connectLock) {
                        if (session === active) active.markOutboundProgress()
                    }
                },
            )
            session = active
            enqueueStateLocked(SppConnectionStatus(device.address, SppPhase.CONNECTING))
            if (switching && previousSession != null) {
                enqueueEventLocked(previousSession, SppStatusReason.HOST_SWITCH)
            }
            pendingConnections++
            active.connectionJob = active.scope.launch {
                var mySocket: BluetoothSocket? = null
                val startedMs = SystemClock.elapsedRealtime()
                var stage = "create_socket"
                fun trace(next: String) {
                    stage = next
                    Log.d(TAG, "SPP_CONNECT gen=$myGen stage=$stage elapsedMs=${SystemClock.elapsedRealtime() - startedMs}")
                }
                try {
                    trace("create_socket")
                    Log.d(TAG, "正在建立 SPP 連線到：${device.name}")
                    // 保留 secure RFCOMM：沿用既有配對金鑰，與 Helper 的認證要求一致。
                    val s = device.createRfcommSocketToServiceRecord(SPP_UUID)
                    mySocket = s
                    trace("socket_created")
                    val accepted = synchronized(connectLock) {
                        if (session !== active) false
                        else { active.socket = s; true }
                    }
                    if (!accepted) {
                        closeSocket(s)
                        return@launch
                    }
                    trace("connect")
                    connectSocketWithTimeout(s, active)
                    trace("connected")
                    // 取得 streams 也可能阻塞，必須取得後才在 lock 內檢查並發布。
                    val inStream = s.inputStream
                    trace("input_stream")
                    val outStream = s.outputStream
                    trace("output_stream")
                    val published = synchronized(connectLock) {
                        if (session !== active) false
                        else {
                            active.socketConnected = true
                            enqueueStateLocked(SppConnectionStatus(device.address, SppPhase.HANDSHAKING))
                            // HELLO 必須排在已連線通知可能觸發的輸入之前。
                            active.outbox.send(SppFrame(SppFrameType.HELLO, SppProtocol.helloPayload()))
                            startReader(inStream, active)
                            startWriter(outStream, active)
                            active.handshakeJob = active.scope.launch {
                                delay(HANDSHAKE_TIMEOUT_MS)
                                val timedOut = synchronized(connectLock) {
                                    if (session === active && !active.ready && active.socketConnected) {
                                        Log.w(TAG, "SPP 握手逾時，不能宣告文字輸入可用")
                                        true
                                    } else false
                                }
                                if (timedOut) handleDisconnect(SppStatusReason.HANDSHAKE_TIMEOUT, myGen)
                            }
                            Log.d(TAG, "SPP socket 已接通，等待 WELCOME")
                            trace("await_welcome")
                            true
                        }
                    }
                    if (published) drainNotifications() else closeSocket(s)
                } catch (e: CancellationException) {
                    Log.d(TAG, "SPP_CONNECT gen=$myGen cancelledStage=$stage elapsedMs=${SystemClock.elapsedRealtime() - startedMs}")
                    closeSocket(mySocket)
                    throw e
                } catch (e: IOException) {
                    Log.e(TAG, "❌ SPP 連線失敗：gen=$myGen stage=$stage elapsedMs=${SystemClock.elapsedRealtime() - startedMs} ${e.message}")
                    // handleDisconnect 會原子核對代次；過期的錯誤只關自己的 socket。
                    if (!handleDisconnect(SppStatusReason.CONNECT_FAILED, myGen)) closeSocket(mySocket)
                } catch (e: SecurityException) {
                    Log.e(TAG, "SPP Bluetooth 權限失效：${e.message}")
                    if (!handleDisconnect(SppStatusReason.CONNECT_FAILED, myGen)) closeSocket(mySocket)
                }
            }
            active.connectionJob!!.invokeOnCompletion {
                // Also runs when cancellation wins before the coroutine body starts.
                // Dispatch independently so detachLocked's cancel never invokes user callbacks under its lock.
                SppScope.scope.launch { completeSocketWork(connectionFinished = true) }
            }
            detached
        }
        try {
            drainNotifications()
        } finally {
            if (oldSocket != null) closeRegisteredSocket(oldSocket)
        }
    }

    fun disconnect(onClosed: () -> Unit = {}) {
        disconnectWithResult { onClosed() }
    }

    fun disconnectWithResult(onClosed: (Boolean) -> Unit = {}) {
        disconnectInternal(setUserDisabled = false, disabledAddress = null, onClosed = onClosed)
    }

    private fun disconnectInternal(
        setUserDisabled: Boolean,
        disabledAddress: String?,
        onClosed: (Boolean) -> Unit,
    ) {
        val (oldSocket, completeNow) = synchronized(connectLock) {
            val previousSession = currentSessionIdLocked()
            manualDisconnect = true
            userDisabledAddress = if (setUserDisabled) disabledAddress else null
            lastDevice = null
            val hadConnection = session?.let { it.socketConnected || it.socket != null } == true
            val detached = detachLocked()
            enqueueStateLocked(SppConnectionStatus())
            if (hadConnection && previousSession != null) {
                enqueueEventLocked(previousSession, SppStatusReason.DISCONNECT_REQUESTED)
            }
            if (detached != null) pendingSocketCloses++
            val immediate = pendingSocketCloses == 0 && pendingConnections == 0
            if (!immediate) socketCloseWaiters += onClosed
            detached to immediate
        }
        try {
            drainNotifications()
        } finally {
            // 狀態與舊資源已同步摘除；實際 socket.close 可能阻塞，必須在背景完成。
            // 呼叫端若還要斷 HID，透過 callback 保證 RFCOMM 先關閉。
            if (oldSocket != null) closeRegisteredSocket(oldSocket)
        }
        if (completeNow) onClosed(true)
    }

    /** Must hold connectLock. Invalidate first, then detach every resource before any blocking close. */
    private fun detachLocked(): BluetoothSocket? {
        ++connectionGeneration
        val detached = session
        session = null
        detached?.cancel()
        return detached?.socket
    }

    private fun handleDisconnect(reason: SppStatusReason, expectedGeneration: Long): Boolean {
        val detached = synchronized(connectLock) {
            if (connectionGeneration != expectedGeneration) return false
            val previousSession = currentSessionIdLocked()
            Log.d(TAG, "SPP 斷線：$reason")
            val oldSocket = detachLocked()
            // 先登記 socket 關閉，後續通知即使失敗也不會遺漏資源。
            if (oldSocket != null) pendingSocketCloses++
            val target = lastDevice
            // Helper 未開啟或中途關閉時不在背景輪詢重連，等下次新藍牙連線建立或使用者手動開啟開關再連。
            enqueueStateLocked(
                if (reason == SppStatusReason.INCOMPATIBLE_PEER) {
                    SppConnectionStatus(target?.address, SppPhase.INCOMPATIBLE)
                } else {
                    SppConnectionStatus(target?.address, SppPhase.FAILED)
                }
            )
            if (previousSession != null) enqueueEventLocked(previousSession, reason)
            oldSocket
        }
        try {
            drainNotifications()
        } finally {
            if (detached != null) closeRegisteredSocket(detached)
        }
        return true
    }

    // 在 connectLock 內排入 FIFO，釋放鎖後依序派發；避免舊斷線晚於新連線，也避免鎖內重入。
    private fun currentSessionIdLocked(): SppSessionId? = session?.id

    private fun enqueueStateLocked(status: SppConnectionStatus) {
        pendingNotifications.addLast(PendingNotification(state = status))
    }

    private fun enqueueEventLocked(session: SppSessionId, reason: SppStatusReason) {
        pendingNotifications.addLast(PendingNotification(event = SppStatusEvent(session, reason)))
    }

    private fun drainNotifications() {
        var firstFailure: Throwable? = null
        while (true) {
            if (!notificationDraining.compareAndSet(false, true)) {
                firstFailure?.let { throw it }
                return
            }
            try {
                while (true) {
                    val next = synchronized(connectLock) { pendingNotifications.pollFirst() } ?: break
                    try {
                        if (next.state != null) mutableConnectionState.value = next.state
                        if (next.event != null) statusListener?.invoke(next.event)
                    } catch (e: CancellationException) {
                        if (firstFailure == null) firstFailure = e else firstFailure.addSuppressed(e)
                    } catch (e: Exception) {
                        Log.e(TAG, "SPP 狀態通知失敗", e)
                    }
                }
            } finally {
                notificationDraining.set(false)
            }
            if (synchronized(connectLock) { pendingNotifications.isEmpty() }) {
                firstFailure?.let { throw it }
                return
            }
        }
    }

    private fun closeSocket(oldSocket: BluetoothSocket?) {
        if (oldSocket == null) return
        synchronized(connectLock) { pendingSocketCloses++ }
        closeRegisteredSocket(oldSocket)
    }

    /** The pending close count must be incremented before calling this helper. */
    private fun closeRegisteredSocket(oldSocket: BluetoothSocket) {
        // 阻塞式 read/connect 不會被 coroutine.cancel 解開，仍須實際 close socket。
        SppScope.scope.launch {
            var succeeded = false
            try {
                oldSocket.close()
                succeeded = true
            } catch (e: IOException) {
                Log.w(TAG, "SPP socket close 失敗: ${e.message}")
            } catch (_: RuntimeException) {
                Log.w(TAG, "SPP socket close 發生非預期例外")
            } finally {
                completeSocketWork(closeSucceeded = succeeded)
            }
        }
    }

    private fun completeSocketWork(connectionFinished: Boolean = false, closeSucceeded: Boolean = true) {
        val completion = synchronized(connectLock) {
            if (connectionFinished) pendingConnections--
            else pendingSocketCloses--
            pendingSocketClosesClean = pendingSocketClosesClean && closeSucceeded
            if (pendingSocketCloses != 0 || pendingConnections != 0) null
            else {
                val result = pendingSocketClosesClean
                pendingSocketClosesClean = true
                socketCloseWaiters.toList().also { socketCloseWaiters.clear() } to result
            }
        }
        completion?.let { (waiters, result) ->
            waiters.forEach { callback ->
                try { callback(result) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { Log.e(TAG, "SPP 關閉完成 callback 失敗", e) }
            }
        }
    }

    fun isConnected(): Boolean = synchronized(connectLock) { session?.ready == true }

    internal fun readyCapabilities(expectedAddress: String): SppCapabilities? = synchronized(connectLock) {
        session?.takeIf { it.ready && it.id.address == expectedAddress }?.capabilities
    }

    internal fun captureMediaDestination(expectedAddress: String): SppSessionId? = synchronized(connectLock) {
        session?.takeIf { it.ready && it.id.address == expectedAddress && it.capabilities?.mediaControl == true }?.id
    }

    internal fun sendMediaKey(expectedAddress: String, key: String, expectedSession: SppSessionId? = null): Boolean = synchronized(connectLock) {
        val active = session?.takeIf { it.ready && it.id.address == expectedAddress &&
            it.capabilities?.mediaControl == true && (expectedSession == null || it.id == expectedSession) } ?: return false
        val payload = SppProtocol.mediaKeyControlPayload(key)
        fitsPeerLimit(active, payload.size, "CONTROL") && active.outbox.send(SppFrame(SppFrameType.CONTROL, payload))
    }

    private suspend fun connectSocketWithTimeout(s: BluetoothSocket, active: SppSession) {
        val timeoutJob = active.scope.launch {
            delay(CONNECT_TIMEOUT_MS)
            if (!s.isConnected) {
                Log.w(TAG, "SPP connect 逾時 gen=${active.id.generation}，關閉 socket 以中斷阻塞呼叫")
                // This close can outlive the connect worker and its cancelled session.
                // Keep it in the shared cleanup barrier and propagate close failures.
                closeSocket(s)
            }
        }

        try {
            s.connect()
        } catch (e: IOException) {
            if (!s.isConnected) throw e
        } finally {
            timeoutJob.cancel()
        }
    }

    fun setStatusListener(listener: ((SppStatusEvent) -> Unit)?) {
        statusListener = listener
    }

    // 對端在 WELCOME 宣告了它的 recv 上限——超過就送也是被丟，省下序列化與 channel buffer。
    // toBytes() 內仍有 MAX_PAYLOAD_SIZE 防護作為 last-line defense (例如未握手前的初始化值)。
    private fun fitsPeerLimit(active: SppSession, size: Int, what: String): Boolean {
        if (size <= active.peerMaxRecvBytes) return true
        Log.w(TAG, "$what payload $size byte 超過對端 max recv ${active.peerMaxRecvBytes}，丟棄")
        return false
    }

    /** Capture destination ownership at the synchronous acceptance boundary. */
    internal fun captureTextDestination(expectedAddress: String): SppSessionId? = synchronized(connectLock) {
        session?.takeIf { it.ready && it.id.address == expectedAddress }?.id
    }

    /** Capture destination ownership at the synchronous acceptance boundary. */
    internal fun captureTextRequest(
        text: String,
        expectedAddress: String? = null,
        expectedSession: SppSessionId? = null,
    ): SppTextRequest? = synchronized(connectLock) {
        val active = session ?: return null
        if (!active.ready ||
            (expectedAddress != null && active.id.address != expectedAddress) ||
            (expectedSession != null && active.id != expectedSession)) return null
        val limit = active.peerMaxRecvBytes
        // BEGIN itself needs 16 bytes; a peer advertising less cannot receive text.
        if (limit < 16) return null
        val chunks = try { SppTextChunks.split(text, limit - 8) }
        catch (e: IllegalArgumentException) {
            Log.w(TAG, "TEXT 分段失敗: ${e.message}")
            return null
        }
        if (chunks.sumOf { it.size } > StagedText.MAX_BYTES) {
            Log.w(TAG, "TEXT 超過 staged text 上限")
            return null
        }
        SppTextRequest(active.id.generation, active.outbox, chunks,
            definiteRejection = active.capabilities?.definiteTextRejection == true)
    }

    internal suspend fun sendText(request: SppTextRequest, deadlineMs: Long): SppDeliveryResult =
        textSender.send(request, deadlineMs)

    internal fun captureEditKeyDestination(expectedAddress: String): SppSessionId? = synchronized(connectLock) {
        session?.takeIf { it.ready && it.id.address == expectedAddress && it.capabilities?.editKeys == true }?.id
    }

    internal fun captureKeyActionRequest(expectedSession: SppSessionId, action: Byte, count: Int): SppKeyActionRequest? = synchronized(connectLock) {
        val active = session ?: return null
        if (!active.ready || active.id != expectedSession || active.capabilities?.editKeys != true) return null
        if (!fitsPeerLimit(active, 7, "KEY_ACTION")) return null
        SppKeyActionRequest(
            generation = active.id.generation,
            sessionOutbox = active.outbox,
            action = action,
            count = count,
            definiteRejection = active.capabilities?.definiteTextRejection == true,
        )
    }

    internal suspend fun sendKeyAction(
        request: SppKeyActionRequest,
        deadlineMs: Long = SppTextDeadlines.SHORT_COMMAND_MS,
    ): SppDeliveryResult = textSender.sendKeyAction(request, deadlineMs)

    internal fun isPointerFallbackActive(
        address: String,
        nowMs: Long = SystemClock.elapsedRealtime(),
    ): Boolean = synchronized(connectLock) {
        val active = session ?: return false
        active.ready && active.id.address == address && active.pointerFallbackUntilMs > nowMs
    }

    internal fun captureTouchDestination(expectedAddress: String): SppSessionId? = synchronized(connectLock) {
        session?.takeIf { it.ready && it.id.address == expectedAddress && it.capabilities?.touchInject == true }?.id
    }

    internal fun supportsFineScroll(expectedSession: SppSessionId): Boolean = synchronized(connectLock) {
        session?.takeIf { it.ready && it.id == expectedSession }?.capabilities?.fineScroll == true
    }

    /** Validate the accepted owner and enqueue atomically; never adopt a replacement session. */
    fun sendTouch(payload: ByteArray, expectedSession: SppSessionId): Boolean = synchronized(connectLock) {
        val active = session ?: return false
        if (active.id != expectedSession || !active.ready || active.capabilities?.supportsTouch(payload) != true || !fitsPeerLimit(active, payload.size, "TOUCH")) return false
        val frame = SppFrame(SppFrameType.TOUCH, payload)
        active.outbox.send(frame)
    }

    internal fun sendControl(key: String, value: String): Boolean = synchronized(connectLock) {
        val active = session ?: return false
        if (!active.ready) return false
        val payload = "$key:$value".toByteArray(Charsets.UTF_8)
        if (!fitsPeerLimit(active, payload.size, "CONTROL")) return false
        val frame = SppFrame(SppFrameType.CONTROL, payload)
        active.outbox.send(frame)
    }

    private fun startReader(inStream: InputStream, active: SppSession) {
        active.readerJob = active.scope.launch {
            try {
                while (isActive) {
                    val frame = SppFrame.readFrom(inStream)
                    val shouldDrain = synchronized(connectLock) {
                        if (!isActive || session !== active) return@launch
                        active.markInboundProgress() // 收到任何 frame 都視為對端有回應
                        handleFrame(frame, active)
                    }
                    if (shouldDrain) drainNotifications()
                }
            } catch (e: SppIncompatiblePeerException) {
                if (isActive) {
                    Log.w(TAG, "SPP 對端協定不相容，停止自動重連：${e.message}")
                    handleDisconnect(SppStatusReason.INCOMPATIBLE_PEER, active.id.generation)
                }
            } catch (e: IOException) {
                if (isActive) {
                    Log.e(TAG, "讀取發生錯誤：${e.message}")
                    handleDisconnect(SppStatusReason.READ_FAILED, active.id.generation)
                }
            }
        }
    }

    private fun handleFrame(frame: SppFrame, active: SppSession): Boolean {
        when (frame.type) {
            // Any inbound frame already marked the peer alive.
            SppFrameType.PONG -> Unit
            SppFrameType.PING -> {
                active.outbox.send(SppFrame(SppFrameType.PONG, ByteArray(0)))
            }
            SppFrameType.WELCOME -> {
                // Version/baseline mismatch throws SppIncompatiblePeerException (no retry).
                val welcome = SppProtocol.parseWelcome(frame.payload, SppFrame.MAX_PAYLOAD_SIZE)
                if (active.ready) return false
                active.capabilities = welcome.capabilities
                // 對端宣告值已 cap 在本地 MAX_PAYLOAD_SIZE；0 或過大一律 fallback 本地上限。
                active.peerMaxRecvBytes = welcome.maxRecvBytes
                Log.d(TAG, "握手成功 v${welcome.major}.${welcome.minor}，touch=${welcome.capabilities.touchInject}，" +
                    "對端 max recv = ${welcome.maxRecvBytes} bytes")
                active.handshakeJob?.cancel()
                active.handshakeJob = null
                enqueueStateLocked(SppConnectionStatus(active.id.address, SppPhase.READY))
                active.markInboundProgress()
                startHeartbeat(active)
                Log.d(TAG, "✅ SPP 握手完成 gen=${active.id.generation}，輸入可用")
                enqueueEventLocked(active.id, SppStatusReason.CONNECTED)
                return true
            }
            SppFrameType.TEXT_RESULT -> {
                if (frame.payload.size == 5 && frame.payload[4] == 0.toByte()) {
                    active.pointerFallbackUntilMs = 0L
                }
                active.outbox.onTextResult(frame.payload)
            }
            SppFrameType.KEY_ACTION_RESULT -> {
                if (frame.payload.size == 5 && frame.payload[4] == 0.toByte()) {
                    active.pointerFallbackUntilMs = 0L
                }
                active.outbox.onKeyActionResult(frame.payload)
            }
            SppFrameType.CONTROL -> {
                if (isPointerFallbackHidControl(frame.payload)) {
                    active.pointerFallbackUntilMs = SystemClock.elapsedRealtime() + POINTER_FALLBACK_WINDOW_MS
                }
            }
            else -> {
                Log.w(TAG, "收到未知的 Frame Type: ${frame.type}")
            }
        }
        return false
    }

    internal fun isPointerFallbackHidControl(payload: ByteArray): Boolean =
        SppProtocol.isPointerFallbackHidControl(payload)

    private fun startWriter(outStream: OutputStream, active: SppSession) {
        active.writerJob = active.scope.launch {
            try {
                active.outbox.writeTo(outStream)
            } catch (e: IOException) {
                if (isActive) {
                    Log.e(TAG, "寫入發生錯誤：${e.message}")
                    handleDisconnect(SppStatusReason.WRITE_FAILED, active.id.generation)
                }
            } finally {
                active.outbox.close()
            }
        }
    }

    private fun startHeartbeat(active: SppSession) {
        active.heartbeatJob = active.scope.launch {
            var failCount = 0
            var outboundGraceUsed = 0
            while (isActive) {
                delay(HEARTBEAT_INTERVAL_MS)
                val timedOut = synchronized(connectLock) {
                    if (session !== active) return@launch
                    if (active.textInFlight && active.capabilities?.heartbeatDuringText != true) {
                        failCount = 0
                        outboundGraceUsed = 0
                        active.pongReceived = true
                        active.outboundProgressed = false
                        return@synchronized false
                    }
                    if (active.pongReceived) {
                        failCount = 0
                        outboundGraceUsed = 0
                    } else if (active.outboundProgressed && outboundGraceUsed < MAX_OUTBOUND_HEARTBEAT_GRACE) {
                        outboundGraceUsed++
                        // Outbound progress only pauses failure counting briefly; only inbound frames reset it.
                    } else {
                        failCount++
                    }
                    active.pongReceived = false
                    active.outboundProgressed = false
                    if (failCount >= 3) true
                    else {
                        active.outbox.send(SppFrame(SppFrameType.PING, ByteArray(0)))
                        false
                    }
                }
                if (timedOut) {
                    // 3 missed intervals (10.5s), plus up to 3 more while outbound writes still progress.
                    Log.w(TAG, "Ping 連續 3 次未獲回應（約 10.5–21s），連線可能已死")
                    handleDisconnect(SppStatusReason.HEARTBEAT_TIMEOUT, active.id.generation)
                    break
                }
            }
        }
    }

    private const val HANDSHAKE_TIMEOUT_MS = 5_000L
    private const val MAX_OUTBOUND_HEARTBEAT_GRACE = 3
}
