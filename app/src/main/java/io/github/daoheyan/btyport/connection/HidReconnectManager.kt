package io.github.daoheyan.btyport.connection

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothProfile
import android.os.SystemClock
import android.util.Log
import io.github.daoheyan.btyport.AppLocales
import io.github.daoheyan.btyport.R
import io.github.daoheyan.btyport.connection.HidReconnectSchedule.Work
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Connection recovery policy; [HidReconnectSchedule] owns its single coroutine deadline.
 * ACL readiness, polling, watchdog and backoff may overlap, so they retain separate typed work.
 * WAITING/RUNNING tickets and result publication share recoveryOwners; platform queries do not.
 * 連線「韌性」相關政策集中在這裡：
 *  - [triggerHidConnectWhenReady]: ACL 廣播觸發後，等 HID app registerApp 完成再 connect。
 *  - [pollHidStateAndSync]: HID 連線狀態 callback 偶爾會漏，主動輪詢補救。
 *  - [startStateWatchdog]/[cancelStateWatchdog]: STATE_CONNECTING/DISCONNECTING 卡住的 30 秒看門狗。
 *  - [autoConnectIfPossible]: 還原上次連線的目標裝置（HID app 就緒、藍牙 ON、Service 重啟等時機）。
 *  - [scheduleAutoReconnectAfterDisconnect]: 意外斷線後以逐步拉長、次數無上限的 backoff 持續重試。
 *
 * 透過建構函式取得 [BluetoothController] 參考，因為要讀的 facade 狀態太多
 * （hidProxy / hostDevice / pendingConnectAddress / lastConnectedAddress / autoPairFlag /
 * isHidAppRegistered 等），逐項拉成 callback interface 會
 * 比直接 reach into facade 更繁瑣且更難讀。寫入一律走 controller 的具名 transition。
 */
@SuppressLint("MissingPermission")
internal class HidReconnectManager(
    private val controller: BluetoothController,
    private val deviceForAddress: (String) -> BluetoothDevice? = { controller.btAdapter?.getRemoteDevice(it) },
) {

    private val recoveryOwners = SessionOwner(controller.effects, controller.hidStateLock)
    private val timers = HidReconnectSchedule(
        // Queue even an already-due timer; inline dispatch could query Binder while
        // the controller transition that rescheduled it still holds the owner lock.
        CoroutineScope(SupervisorJob() + Dispatchers.Main),
        recoveryOwners,
        SystemClock::uptimeMillis,
    )
    private var activePollAddress: String? = null
    private var autoReconnectAttempts: Int = 0
    // ACL 已連上但 HID 一直卡 connecting（常見於電腦端 remove+重新配對後第一次連線）時，
    // 自動 reRegister 重廣播 SDP 救援。每次連線 session 最多救一次、連上即清零，避免迴圈。
    private var aclStallReregisterDone = false

    /** JVM monitors are reentrant; nested timer cancellation uses the same owner lock. */
    private fun updateRecovery(action: () -> Unit) = recoveryOwners.runCurrent(action)

    // 等 HID app 註冊好再 connect；最多等 5 秒，每 250ms 重試
    fun triggerHidConnectWhenReady(address: String, attemptsLeft: Int = ACL_READY_ATTEMPTS) {
        triggerHidConnectWhenReady(address, attemptsLeft, recoveryOwners.current())
    }

    private fun expectedOperation(address: String): Boolean =
        (controller.pendingConnectAddress ?: controller.hostDevice?.address ?: controller.lastConnectedAddress) == address

    private fun expectedRecovery(address: String): Boolean = controller.autoPairFlag && expectedOperation(address)

    private fun triggerHidConnectWhenReady(address: String, attemptsLeft: Int, owner: Long) {
        recoveryOwners.runIfCurrent(owner) {
            if (!expectedRecovery(address)) return@runIfCurrent
            timers.cancel(Work.ACL_READY)
            if (controller.isReadyForConnect) {
                // Automatic readiness is not a manual fresh attempt: retain PTP/backoff
                // counters and the sibling poll, and use the same guarded connect path.
                autoConnectIfPossible(address, owner)
                return@runIfCurrent
            }
            if (attemptsLeft <= 0) {
                Log.w(TAG, "HID app 註冊等待超時，放棄 ACL 自動連線: $address")
                return@runIfCurrent
            }
            timers.schedule(Work.ACL_READY, ACL_READY_POLL_MS) { ticket ->
                timers.runIfCurrent(ticket) {
                    triggerHidConnectWhenReady(address, attemptsLeft - 1, owner)
                }
            }
        }
    }

    fun pollHidStateAndSync(device: BluetoothDevice, attemptsLeft: Int = HID_STATE_POLL_ATTEMPTS) {
        pollHidStateAndSync(device, attemptsLeft, recoveryOwners.current())
    }

    private fun pollHidStateAndSync(device: BluetoothDevice, attemptsLeft: Int, owner: Long) {
        recoveryOwners.runIfCurrent(owner) {
            if (!expectedRecovery(device.address)) {
                if (activePollAddress == device.address) activePollAddress = null
                return@runIfCurrent
            }
            // 防重入：同一裝置短時間內 ACL 觸發兩次只跑一個輪詢
            if (attemptsLeft == HID_STATE_POLL_ATTEMPTS) {
                if (activePollAddress == device.address) return@runIfCurrent
                timers.cancel(Work.HID_POLL)
                activePollAddress = device.address
            }
            if (attemptsLeft <= 0) {
                if (activePollAddress == device.address) activePollAddress = null
                timers.cancel(Work.HID_POLL)
                // ACL 連上、輪詢 5 秒 HID 仍沒連上 → 自動 reRegister 一次；
                // onAppStatusChanged(true) 會再觸發 autoConnectIfPossible 重連。
                val notConnected = controller.hostDevice?.address != device.address
                if (notConnected && controller.autoPairFlag) {
                    if (!aclStallReregisterDone) {
                        aclStallReregisterDone = true
                        Log.w(TAG, "ACL 已連但 HID 5s 未連上，reRegister 重廣播 SDP 後自動重連: ${device.address}")
                        controller.reRegisterHidApp()
                    }
                    // 累計失敗不代表描述符或主機 SDP 已被拒絕。
                    controller.notePtpAclStall()
                }
                return@runIfCurrent
            }
            timers.schedule(Work.HID_POLL, HID_STATE_POLL_MS) { ticket ->
                // Query outside the owner lock so cancellation need not wait for Binder.
                val hid = controller.hidProxy
                val state = if (hid != null) {
                    queryState(hid, device, -1)
                } else -1
                recoveryOwners.runIfCurrent(owner) pollResult@{
                    if (!expectedRecovery(device.address) || !timers.isCurrent(ticket) ||
                        controller.hidProxy !== hid) {
                        if (timers.isCurrent(ticket) && activePollAddress == device.address) {
                            activePollAddress = null
                        }
                        return@pollResult
                    }
                    timers.cancel(Work.HID_POLL)
                    if (hid != null && state == BluetoothProfile.STATE_CONNECTED) {
                        if (controller.hostDevice?.address != device.address) {
                            Log.d(TAG, "輪詢偵測到 HID 已連線但 listener 未觸發，手動同步: ${device.address}")
                        }
                        if (controller.acceptHidConnection(device, hid)) {
                            cancelStateWatchdog()
                            onConnected()
                        }
                        if (activePollAddress == device.address) activePollAddress = null
                    } else {
                        pollHidStateAndSync(device, attemptsLeft - 1, owner)
                    }
                }
            }
        }
    }

    fun startStateWatchdog(address: String, state: Int) {
        val owner = recoveryOwners.current()
        recoveryOwners.runIfCurrent(owner) {
            if (!expectedOperation(address)) return@runIfCurrent
            timers.schedule(Work.STATE_WATCHDOG, STUCK_STATE_TIMEOUT_MS) { ticket ->
                val hid = controller.hidProxy
                val device = remoteDevice(address)
                val currentState = if (hid != null && device != null) {
                    queryState(hid, device, state)
                } else state
                recoveryOwners.runIfCurrent(owner) watchdogResult@{
                    if (!expectedOperation(address) || !timers.isCurrent(ticket) ||
                        controller.hidProxy !== hid) return@watchdogResult
                    if (hid != null && device != null && currentState == BluetoothProfile.STATE_CONNECTED) {
                        if (controller.acceptHidConnection(device, hid)) {
                            cancelStateWatchdog()
                            onConnected()
                        }
                    } else if (hid != null && device != null && currentState == BluetoothProfile.STATE_DISCONNECTED) {
                        Log.w(TAG, "狀態看門狗偵測到 HID 已斷開但遺失 callback，同步斷線收尾: $address")
                        controller.onPlatformDisconnected(device, this)
                    } else if (currentState == BluetoothProfile.STATE_CONNECTING ||
                        currentState == BluetoothProfile.STATE_DISCONNECTING) {
                        Log.w(TAG, "藍牙連線狀態卡住: $address state=$currentState")
                        controller.abandonStuckConnection()
                        cancelReconnect()
                        controller.appContext?.let { ctx ->
                            val action = AppLocales.getString(
                                ctx,
                                if (currentState == BluetoothProfile.STATE_CONNECTING) R.string.state_connecting
                                else R.string.state_disconnecting
                            )
                            controller.fireProblem(AppLocales.getString(ctx, R.string.msg_bt_stuck, action))
                        }
                    }
                }
            }
        }
    }

    fun cancelStateWatchdog() {
        updateRecovery {
            timers.cancel(Work.STATE_WATCHDOG)
        }
    }

    /** 取消擱置中的 backoff auto-reconnect。STATE_CONNECTED 路徑與手動 connect() 都該呼叫一次。 */
    fun cancelReconnect() {
        updateRecovery {
            timers.cancel(Work.AUTO_RECONNECT)
        }
    }

    /** 成功或手動開始連線時清重試額度；保留 ACL 狀態備援，只取消 backoff。 */
    fun onConnected() {
        updateRecovery {
            autoReconnectAttempts = 0
            aclStallReregisterDone = false
            cancelReconnect()
        }
    }

    /** 藍牙重新開啟視為清白狀態，重連計數歸零。 */
    fun resetAttempts() {
        updateRecovery { autoReconnectAttempts = 0 }
    }

    /**
     * STATE_DISCONNECTED 後排程自動重連，backoff 拉長但無上限。
     * 由 BluetoothController.onPlatformDisconnected 在 disconnected 且 autoPair 仍開時呼叫。
     *
     * 對齊 SPP 的「無限重試」策略 — 使用者帶手機離開 PC 範圍超過幾分鐘（午餐 / 會議）回來時
     * 應該能自動接回去，不該強迫手動重選。autoPairFlag 由使用者手動斷線 / 切裝置時關掉，
     * 真的不想再連的話那邊會把循環停掉，這裡不需要靠次數上限提早收手。
     *
     * Backoff: 3s / 3s / 3s / 10s / 30s / 60s∞
     * — 前 3 次快試覆蓋瞬時干擾，之後逐步拉長，第 6 次起固定每分鐘一次以免空轉耗電。
     */
    fun scheduleAutoReconnectAfterDisconnect() {
        val owner = recoveryOwners.current()
        val address = controller.pendingConnectAddress ?: controller.lastConnectedAddress ?: return
        recoveryOwners.runIfCurrent(owner) {
            if (!expectedRecovery(address)) return@runIfCurrent
            autoReconnectAttempts++
            val delayMs = when (autoReconnectAttempts) {
                1, 2, 3 -> FAST_RECONNECT_MS
                4 -> MEDIUM_RECONNECT_MS
                5 -> SLOW_RECONNECT_MS
                else -> MAX_RECONNECT_MS
            }
            Log.d(TAG, "偵測到意外斷開，${delayMs}ms 後嘗試自動重連 (第 $autoReconnectAttempts 次)...")
            timers.schedule(Work.AUTO_RECONNECT, delayMs) { ticket ->
                autoConnectIfPossible(address, owner, ticket)
            }
        }
    }

    fun autoConnectIfPossible() {
        val owner = recoveryOwners.current()
        val address = controller.pendingConnectAddress ?: controller.lastConnectedAddress ?: return
        autoConnectIfPossible(address, owner)
    }

    private fun autoConnectIfPossible(addr: String, owner: Long, scheduled: HidReconnectSchedule.Ticket? = null) {
        var hid: BluetoothHidDevice? = null
        recoveryOwners.runIfCurrent(owner) snapshot@{
            if (!expectedRecovery(addr) || !controller.isReadyForConnect ||
                (scheduled != null && !timers.isCurrent(scheduled))) return@snapshot
            hid = controller.hidProxy
        }
        val queriedProxy = hid ?: return
        try {
            // Binder queries cannot block cancellation; validate the result before applying it.
            val device = remoteDevice(addr) ?: return
            val state = queryState(queriedProxy, device, BluetoothProfile.STATE_DISCONNECTED)
            recoveryOwners.runIfCurrent(owner) autoConnectResult@{
                if (!expectedRecovery(addr) || !controller.isReadyForConnect ||
                    controller.hidProxy !== queriedProxy ||
                    (scheduled != null && !timers.isCurrent(scheduled))) return@autoConnectResult
                if (scheduled != null) timers.cancel(Work.AUTO_RECONNECT)
                when (state) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        // 冷啟動時系統可能仍連線，補回目前 owner 的 host 與 listener。
                        if (controller.hostDevice?.address != device.address) {
                            Log.d(TAG, "HID 已在連線狀態，同步 hostDevice 並觸發 listener: $addr")
                        }
                        if (controller.acceptHidConnection(device, queriedProxy)) {
                            cancelStateWatchdog()
                            onConnected()
                        }
                    }
                    BluetoothProfile.STATE_CONNECTING -> {
                        Log.d(TAG, "HID 正在連線中，等候 onConnectionStateChanged: $addr")
                    }
                    else -> {
                        // 維持 DISCONNECTING 的 OEM 重連救援行為。
                        Log.d(TAG, "嘗試自動重連至上次裝置: ${device.name ?: addr} (state=$state)")
                        controller.markPendingConnect(addr)
                        val accepted = attemptHidConnect(
                            connect = {
                                startStateWatchdog(addr, BluetoothProfile.STATE_CONNECTING)
                                queriedProxy.connect(device).also {
                                    if (!it) Log.w(TAG, "HID 自動 connect 同步回 false: $addr")
                                }
                            },
                            rollback = {
                                // A synchronous callback may have completed/replaced the operation.
                                recoveryOwners.runIfCurrent(owner) {
                                    if (controller.hidProxy === queriedProxy && controller.clearPendingConnect(addr)) {
                                        cancelStateWatchdog()
                                    }
                                }
                            },
                            onPermissionFailure = { Log.w(TAG, "HID 自動連線權限不足", it) },
                        )
                        if (!accepted) {
                            recoveryOwners.runIfCurrent(owner) {
                                if (expectedRecovery(addr) && controller.hidProxy === queriedProxy &&
                                    controller.hostDevice?.address != addr) {
                                    scheduleAutoReconnectAfterDisconnect()
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "HID 自動重連權限不足", e)
        }
    }

    /** Invalidates already-dequeued recovery work as well as removing scheduled callbacks. */
    fun cancelRecovery() {
        updateRecovery {
            recoveryOwners.invalidate()
            timers.cancel(Work.ACL_READY, Work.HID_POLL)
            activePollAddress = null
        }
    }

    /** 給 shutdown / 切換目標用：把所有排程與已開始的 recovery owner 拔掉。 */
    fun cancelAll() {
        updateRecovery {
            recoveryOwners.invalidate()
            timers.cancelAll()
            activePollAddress = null
        }
    }

    private fun remoteDevice(address: String): BluetoothDevice? = try {
        deviceForAddress(address)
    } catch (e: IllegalArgumentException) {
        Log.w(TAG, "HID recovery 裝置地址無效: $address", e)
        null
    } catch (e: SecurityException) {
        Log.w(TAG, "HID recovery 讀取裝置權限不足", e)
        null
    }

    private fun queryState(hid: BluetoothHidDevice, device: BluetoothDevice, fallback: Int): Int = try {
        hid.getConnectionState(device)
    } catch (e: SecurityException) {
        Log.w(TAG, "HID recovery 查詢狀態權限不足", e)
        fallback
    }

    private companion object {
        const val TAG = "BluetoothController"
        // ACL may precede registration; keep a 5-second fallback beside readiness callbacks.
        const val ACL_READY_POLL_MS = 250L
        const val ACL_READY_ATTEMPTS = 20
        // Missing CONNECTED callbacks: query for 5 seconds, then permit one SDP rescue.
        const val HID_STATE_POLL_MS = 500L
        const val HID_STATE_POLL_ATTEMPTS = 10
        // Slow PC cleanup, page-scan and HID authentication have taken 20–25 seconds.
        const val STUCK_STATE_TIMEOUT_MS = 30_000L
        // Three fast retries cover transient interference; later intervals limit battery use.
        const val FAST_RECONNECT_MS = 3_000L
        const val MEDIUM_RECONNECT_MS = 10_000L
        const val SLOW_RECONNECT_MS = 30_000L
        const val MAX_RECONNECT_MS = 60_000L
    }
}
