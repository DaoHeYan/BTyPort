package io.github.daoheyan.btyport.connection

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.core.content.edit
import io.github.daoheyan.btyport.AppLocales
import io.github.daoheyan.btyport.DescriptorCollection
import io.github.daoheyan.btyport.R
import io.github.daoheyan.btyport.device.DeviceHistoryRepository
import io.github.daoheyan.btyport.state.HidHardwareState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide HID link owner.
 *
 * ## Lock order
 * Acquire in this order only; never take an earlier lock while holding a later one:
 *  1. `ProcessLifecycleStateMachine.lock`. `runOrDefer` still runs the whole initialization under
 *     it (`init`, the deferred `connect`, and any effect emitted outside a guarded section), so
 *     everything below may be nested inside it on that path.
 *  2. [hidStateLock]: one monitor shared by `HidRegistrationRecovery` and every [SessionOwner]
 *     (`profileRequestOwners`, `HidReconnectManager.recoveryOwners`, `hidCallbackOwners`). The
 *     registration, callback and recovery state machines call into each other in both
 *     directions; sharing one lock makes those nestings re-entrant on any thread instead of a
 *     lock-order inversion that only Main-thread confinement prevented.
 *  3. [hidReportSessionLock]
 *  4. `SppController.connectLock`
 *
 * Leaf locks, never held while taking another: `hardwareLock` here and `ConnectionManager`'s
 * `stateLock` (taken only after HID locks are released, and never around a platform call).
 *
 * While holding 2 or 3, code must not call [ConnectionEvents], SharedPreferences or
 * `SppController` directly. Those side effects go through [effects], which delivers them after the
 * thread leaves its outermost guarded section. [hidReportSessionLock] only guards field swaps and
 * the final `sendReport`; it never emits effects.
 */
@SuppressLint("MissingPermission", "WrongConstant")
object BluetoothController : BtSystemBroadcasts.Callback {

    const val TAG = "BluetoothController"

    /** Listener/persistence/SPP side effects decided under HID locks run after those locks are released. */
    internal val effects = DeferredEffects()

    /** Level-2 lock shared by the registration, callback-owner and recovery state machines. */
    internal val hidStateLock = Any()

    @VisibleForTesting internal var btAdapterOverrideForTest: BluetoothAdapter? = null

    val btAdapter: BluetoothAdapter?
        get() = btAdapterOverrideForTest
            ?: (appContext?.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    /**
     * Report ownership and the final platform send use this same short lock (order 3: after the
     * owner locks, before `SppController.connectLock`). No listener or I/O may run under it.
     */
    internal val hidReportSessionLock = Any()

    /**
     * The only mutable HID link state: proxy, host and generation change together as one
     * immutable [HidLinkSession]. Connection fields are written only inside this object, through
     * the named transitions below; collaborators call those transitions instead of assigning.
     */
    @Volatile private var link: HidLinkSession = HidLinkSession.EMPTY

    var hidProxy: BluetoothHidDevice?
        get() = link.proxy
        private set(value) = updateLink { it.withProxy(value) }
    var hostDevice: BluetoothDevice?
        get() = link.host
        private set(value) = updateLink { it.withHost(value) }
    internal val inputSessionGeneration: Long get() = link.generation

    private fun updateLink(transform: (HidLinkSession) -> HidLinkSession) {
        synchronized(hidReportSessionLock) { link = transform(link) }
        // Outside the report lock: the wake lock is a Binder call. It re-reads the link under its
        // own monitor, so concurrent updates converge on the latest host.
        wakeLock.follow { link.host != null }
        publishHardware()
    }

    /** Drops proxy and host in one swap (one generation bump), so no half-cleared link is published. */
    private fun clearLink() = updateLink { it.cleared() }

    private val hardwareLock = Any()
    private val mutableHardware = MutableStateFlow(HidHardwareState())

    /** Hardware truth for [ConnectionManager]'s projection: connected host and active descriptor. */
    val hardware: StateFlow<HidHardwareState> = mutableHardware.asStateFlow()

    /**
     * Re-reads the link and registered descriptor. Called only from their write points:
     * [updateLink], and in [HidProfileBinder] the confirmed-mode setter and the recovery's
     * `onRegistrationChanged`. A change notifies [ConnectionEvents.hardwareChanged] through
     * [effects] (after HID locks are released).
     */
    internal fun publishHardware() {
        // Read and publish under one lock: a concurrent publisher cannot overwrite a newer
        // snapshot with one it read earlier. hardwareLock is a leaf; the reads take no lock.
        val changed = synchronized(hardwareLock) {
            val next = HidHardwareState(link.host?.address, ptpDescriptorActive)
            if (mutableHardware.value == next) false else { mutableHardware.value = next; true }
        }
        if (changed) emitEvent("hardwareChanged") { hardwareChanged() }
    }

    // --- Facade for ConnectionCommands: the lock and link fields stay private to this object ---

    /** The destination an input accepted now is bound to; null unless a ready link has a host. */
    internal fun captureActiveLink(): HidDestination? = synchronized(hidReportSessionLock) {
        if (!isReadyForConnect) null else link.destination()
    }

    /**
     * Runs [block] for the current active link while it cannot be replaced. [block] may consult
     * SppController (lock order 3 then 4) but must not call listeners or block.
     */
    internal fun <T> withActiveLink(block: (HidDestination) -> T?): T? = synchronized(hidReportSessionLock) {
        val destination = (if (isReadyForConnect) link.destination() else null) ?: return@synchronized null
        block(destination)
    }

    /** Sends only while [destination] is still the active link; the result is platform acceptance. */
    internal fun sendHidReportTo(destination: HidDestination, reportId: Int, data: ByteArray): Boolean =
        synchronized(hidReportSessionLock) {
            val current = link
            if (!isReadyForConnect || !current.accepts(destination)) return@synchronized false
            val hid = current.proxy ?: return@synchronized false
            val device = current.host ?: return@synchronized false
            try { hid.sendReport(device, reportId, data) }
            catch (e: SecurityException) { Log.w(TAG, "Bluetooth permission revoked: ${e.message}"); false }
        }

    /** The connected host, for SPP commands that target the same peer. */
    internal fun currentHost(): BluetoothDevice? = link.host
    // Emergency shutdown writes this from a bounded worker thread.
    @Volatile
    var autoPairFlag = true // 預設開啟自動連線
        private set
    internal var lastConnectedAddress: String? = null // 紀錄最後連線的裝置 MAC
        private set
    internal var appContext: Context? = null
    private var deviceHistory: DeviceHistoryRepository? = null
    const val PREFS_NAME = "BT_CONTROLLER"
    internal const val KEY_LAST_ADDRESS = "LAST_CONNECTED_ADDRESS"
    private const val KEY_LAST_ADDRESS_MIGRATED = "LAST_CONNECTED_ADDRESS_MIGRATED_V2"

    // 觸控板（PTP）模式：true → HID 註冊精密觸控板描述符（取代滑鼠）。UI 經命令入口
    // 切換並持久化；HidProfileBinder 在 registerApp 時讀這個值決定描述符。
    @Volatile
    var touchpadPtpMode: Boolean = false
        private set

    private val ptpRecovery = PtpRecoveryPolicy()
    // Swapped under hidCallbackOwners; emergency shutdown may clear it from a worker thread.
    @Volatile private var ptpStableCheck: Runnable? = null

    // 目前實際生效（已確認註冊）的描述符是否為 PTP。輸入路由直接讀這個值；
    // ConnectionManager 經 [hardware] 快照取得，註冊狀態一變就會重新發布。
    val ptpDescriptorActive: Boolean get() = binder.registeredPtpMode == true

    /** One process-lifetime event adapter installed before any Service initializes transports. */
    internal interface ConnectionEvents {
        fun disconnectSpp() = Unit
        fun bluetoothUnavailable() = Unit
        fun hidConnected(hid: BluetoothHidDevice, device: BluetoothDevice) = Unit
        fun hidDisconnected() = Unit
        fun transitionAborted() = Unit
        fun connectionProblem(message: String) = Unit
        fun aclConnectedForActiveHost(device: BluetoothDevice) = Unit
        /** [hardware] changed; delivered after HID locks are released. */
        fun hardwareChanged() = Unit
    }
    @Volatile private var connectionEvents: ConnectionEvents? = null

    internal fun installConnectionEvents(events: ConnectionEvents) {
        val immediate = synchronized(this) {
            if (connectionEvents === events) return
            check(connectionEvents == null) { "Connection events already installed" }
            connectionEvents = events
            val hid = hidProxy
            val host = hostDevice
            if (hid != null && host != null) hid to host else null
        }
        if (immediate != null) {
            try {
                events.hidConnected(immediate.first, immediate.second)
            } catch (e: CancellationException) {
                synchronized(this) {
                    if (connectionEvents === events) connectionEvents = null
                }
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "installConnectionEvents immediate fire 失敗", e)
            }
        }
    }

    // Every listener call goes through [effects]: inside a guarded lock section it is queued and
    // delivered after release, otherwise it runs immediately. The installed adapter is captured
    // when the effect is emitted.
    private inline fun emitEvent(name: String, crossinline call: ConnectionEvents.() -> Unit) {
        val events = connectionEvents ?: return
        effects.emit {
            try { events.call() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { Log.w(TAG, "$name listener 例外", e) }
        }
    }

    internal fun fireConnected(hid: BluetoothHidDevice, device: BluetoothDevice) =
        emitEvent("connected") { hidConnected(hid, device) }

    internal fun fireDisconnected() = emitEvent("disconnected") { hidDisconnected() }

    internal fun fireTransitionAborted() = emitEvent("transitionAborted") { transitionAborted() }

    internal fun fireProblem(message: String) = emitEvent("problem") { connectionProblem(message) }


    private fun requestSppDisconnect() = emitEvent("disconnectSpp") { disconnectSpp() }

    private val mainHandler = Handler(Looper.getMainLooper())
    internal val wakeLock = ConnectionWakeLock { appContext }
    internal val binder = HidProfileBinder(this, mainHandler)
    // A profile proxy can bind before ACTION_STATE_CHANGED reports STATE_ON.
    // Do not let that early binding start HID registration during radio initialization.
    @Volatile internal var hidRadioReady = false
        private set
    internal val isReadyForConnect: Boolean
        get() = hidRadioReady && hidProxy != null && binder.isDesiredDescriptorRegistered
    private val reconnect = HidReconnectManager(this)

    /** Resources detached atomically at shutdown; background cleanup must touch only this snapshot. */
    internal data class ShutdownResources(
        val hid: BluetoothHidDevice?,
        val host: BluetoothDevice?,
        val release: HidReleaseTarget? = null,
    )

    internal data class HidReleaseTarget(val hid: BluetoothHidDevice, val observation: HidReleaseObservation)
    private var currentHidRelease: HidReleaseTarget? = null
    private val releaseScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    internal fun captureHidRelease(): HidReleaseTarget? = hidCallbackOwners.runCurrent {
        val hid = hidProxy ?: return@runCurrent currentHidRelease?.takeIf { it.observation.isRetired }
        val target = currentHidRelease?.takeIf { it.hid === hid }
            ?: HidReleaseTarget(hid, HidReleaseObservation()).also { currentHidRelease = it }
        target.observation.retire()
        target
    }

    internal fun requestHidRelease(target: HidReleaseTarget): Deferred<HidReleaseObservation.Result> =
        target.observation.request(releaseScope) {
            try { target.hid.unregisterApp() }
            catch (e: SecurityException) { Log.w(TAG, "HID unregisterApp 權限失效", e); false }
        }

    @Volatile
    internal var pendingConnectAddress: String? = null
        private set
    // Read by emergency shutdown on a worker thread; register/unregister are synchronized.
    @Volatile private var broadcasts: BtSystemBroadcasts? = null

    private val profileRequestOwners = SessionOwner(effects, hidStateLock)
    private val hidCallbackOwners = SessionOwner(effects, hidStateLock)

    /**
     * Request SPP teardown before HID disconnect. This hook does not wait for socket close.
     * Cross-protocol completion ordering belongs to ConnectionManager.disconnectInOrder;
     * Service shutdown uses the captured-resource cleanup barrier.
     */
    private fun disconnectHidCleanly(device: BluetoothDevice) {
        requestSppDisconnect()
        try { hidProxy?.disconnect(device) } catch (e: SecurityException) {
            Log.w(TAG, "hid.disconnect 權限失效", e)
        }
    }

    // --- 初始化 ---

    fun init(ctx: Context) {
        appContext = ctx.applicationContext
        val adapter = btAdapter
        if (adapter == null) {
            Log.w(TAG, "裝置不支援藍牙硬體，略過 HID 初始化")
            hidRadioReady = false
            return
        }
        // Install the receiver before reading the current state so an ON transition
        // cannot be missed while a cold Service is starting with Bluetooth disabled.
        registerAclReceiver()
        hidRadioReady = adapter.isEnabled
        deviceHistory = DeviceHistoryRepository(ctx)
        val controllerPrefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val repository = deviceHistory!!
        if (!controllerPrefs.getBoolean(KEY_LAST_ADDRESS_MIGRATED, false)) {
            if (repository.lastConnectedMac == null) {
                controllerPrefs.getString(KEY_LAST_ADDRESS, null)
                    ?.takeIf(BluetoothAdapter::checkBluetoothAddress)
                    ?.let { repository.lastConnectedMac = it }
            }
            controllerPrefs.edit(commit = true) {
                remove(KEY_LAST_ADDRESS)
                putBoolean(KEY_LAST_ADDRESS_MIGRATED, true)
            }
        }
        // 每次 init 都同步，包括 hidProxy 尚存的同程序重啟路徑。
        lastConnectedAddress = repository.lastConnectedMac
        // 冷啟動在 registerApp 前讀回最後一台裝置的 PTP 開關。
        touchpadPtpMode = lastConnectedAddress?.let(repository::isPtpEnabled) ?: false
        resetPtpRecovery()
        // 新的 running generation 恢復自動連線意圖，註冊回呼再推進實際連線。
        autoPairFlag = true
        if (hidProxy != null) {
            // Service 重複初始化可沿用仍存活的 proxy；註冊已失效則由 binder 補救。
            if (isReadyForConnect) {
                Log.d(TAG, "init: proxy 仍存活且已註冊，直接嘗試自動重連")
                autoConnectIfPossible()
            } else {
                Log.d(TAG, "init: proxy 仍存活但 HID app 已被系統反註冊，重新 registerApp")
                binder.ensureDesiredDescriptor()
            }
            return
        }
        Log.d(TAG, "載入上次連線位址: $lastConnectedAddress")
        // The registration state machine deduplicates onCreate/onStartCommand and
        // owns the proxy callback deadline as well as subsequent registration.
        binder.ensureRegistration()
    }

    private fun registerAclReceiver() {
        val ctx = appContext ?: return
        val existing = broadcasts
        val b = existing ?: BtSystemBroadcasts(ctx, this).also { broadcasts = it }
        b.register()
    }

    // ACL_CONNECTED fallback：使用者從系統「藍牙設定」連線時，HID profile 的
    // onConnectionStateChanged 不會被觸發；ACL 廣播是 fallback signal。
    override fun onSystemAclConnected(device: BluetoothDevice) {
        if (!autoPairFlag) return
        // 只接受「上次連線過」或「使用者剛剛點選」的目標，避免被路過的其他配對裝置搶走。
        // 「expected == null」表示使用者還沒下過任何意圖（全新安裝、第一次開 APP）——這時
        // 絕對不能代替使用者挑裝置！否則手環之類本來就跟手機連著的東西觸發 ACL_CONNECTED 時，
        // 會被 fall through 進去 hid.connect → connect() 又把它寫進 lastConnectedAddress → 從此鎖死。
        val expected = pendingConnectAddress ?: lastConnectedAddress
        if (expected == null) {
            Log.d(TAG, "尚無使用者意圖目標，ACL 自動連線停用: ${device.address}")
            return
        }
        if (expected != device.address) {
            Log.d(TAG, "ACL 連線非目標裝置 (${device.address})，忽略")
            return
        }
        if (hostDevice?.address == device.address) {
            emitEvent("aclConnectedForActiveHost") { aclConnectedForActiveHost(device) }
            return
        }
        val hid = hidProxy
        if (hid != null) {
            try {
                if (hid.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED) {
                    if (acceptHidConnection(device, hid)) return
                }
            } catch (e: SecurityException) {
                Log.w(TAG, "ACL HID 狀態查詢權限失效: ${e.message}")
            }
        }
        Log.d(TAG, "偵測到系統 ACL 連線: ${device.address}，準備建立 HID 連線")
        reconnect.triggerHidConnectWhenReady(device.address)
        // 補救：HID callback 偶爾會漏掉 STATE_CONNECTED 事件（特別是剛 reRegisterHidApp 完）
        // 在 5 秒內輪詢 HID 狀態，若實際已 CONNECTED 但 hostDevice 還沒被設，手動觸發 listener
        reconnect.pollHidStateAndSync(device)
    }

    override fun onBluetoothTurningOff() {
        hidRadioReady = false
        invalidateHidCallbacks()
        binder.markUnregistered()
    }

    override fun onBluetoothTurnedOff() = effects.guarded {
        hidRadioReady = false
        Log.d(TAG, "藍牙已關閉，清理舊狀態")
        invalidatePtpConnection()
        profileRequestOwners.invalidate()
        hidCallbackOwners.invalidate()
        // SPP socket 在藍牙關閉後會變廢的 fd，必須一起清掉，
        // 否則 reader coroutine 還掛著、再開藍牙時會 race。
        requestSppDisconnect()
        val hadHost = hostDevice != null
        // Clear the link before the descriptor: never publish the old host without its descriptor.
        clearLink()
        binder.markUnregistered()
        reconnect.cancelAll()
        emitEvent("bluetoothUnavailable") { bluetoothUnavailable() }
        // 通知訂閱者：HID 已不再連線。STATE_OFF 不會走 onConnectionStateChanged,
        // 不主動 fire 的話 Service 的通知文案會卡在「已連線」騙人。
        if (hadHost) fireDisconnected()
    }

    override fun onBluetoothTurnedOn() {
        if (btAdapter == null) {
            hidRadioReady = false
            return
        }
        hidRadioReady = true
        Log.d(TAG, "藍牙已開啟，重新取得 HID proxy")
        // 藍牙整個重啟視為清白狀態：若先前因連續失敗把 autoPairFlag 關掉，
        // 不重置的話使用者要手動 connect 才能恢復，UX 很差。
        autoPairFlag = true
        // 重開藍牙後重新計算失敗次數。
        resetPtpRecovery()
        reconnect.resetAttempts()
        if (appContext != null) binder.ensureRegistration()
    }

    internal fun forceInstantDisconnectAndCleanup(resources: ShutdownResources): Boolean {
        val hid = resources.hid
        val operations = buildList<Pair<String, () -> Boolean>> {
            resources.host?.let { dev -> add("disconnect" to { hid?.disconnect(dev) == true }) }
            if (hid != null) {
                add("unregisterApp" to {
                    if (resources.release?.observation?.claimEmergency() != false) hid.unregisterApp() else false
                })
                add("closeProfileProxy" to {
                    btAdapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid)
                    true
                })
            }
        }
        val accepted = attemptHidCleanup(operations) { operation, error ->
            Log.w(TAG, "force $operation 權限失效: ${error.message}")
        }
        // API acceptance is not callback-confirmed release. Empty snapshots do not
        // resolve the adapter or make a close(null) call against another binding.
        return accepted && resources.host == null && hid == null
    }

    /** Normal shutdown observes the captured registration; emergency cleanup remains best effort. */
    internal suspend fun disconnectAndCleanup(
        resources: ShutdownResources,
        closeProxy: (BluetoothHidDevice) -> Unit = { btAdapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, it) },
    ): Boolean = withContext(NonCancellable + Dispatchers.IO) {
        val hid = resources.hid ?: return@withContext resources.host == null
        var released = false
        val target = resources.release ?: HidReleaseTarget(hid, HidReleaseObservation())
        var failure: Exception? = null
        var disconnectAccepted = true
        try {
            if (resources.host != null) disconnectAccepted = hid.disconnect(resources.host)
        } catch (e: SecurityException) { Log.w(TAG, "HID disconnect 權限失效", e); disconnectAccepted = false }
        catch (e: Exception) { failure = e }
        try {
            val result = requestHidRelease(target).await()
            released = target.observation.isConfirmed
            Log.i(TAG, "HID shutdown release=$result; close captured proxy")
        } catch (e: Exception) { if (failure == null) failure = e else failure.addSuppressed(e) }
        var closed = false
        try { closeProxy(hid); closed = true }
        catch (e: SecurityException) { Log.w(TAG, "HID closeProfileProxy 權限失效", e) }
        catch (e: Exception) { if (failure == null) failure = e else failure.addSuppressed(e) }
        failure?.let { throw it }
        disconnectAccepted && released && closed && target.observation.isConfirmed
    }

    /** 強制重新註冊 HID App（連不上 Google TV 時的常見救援動作）。 */
    fun reRegisterHidApp() = binder.reRegisterHidApp()

    fun ensureHidDescriptor() = binder.ensureDesiredDescriptor()

    /** 只更新描述符設定；由連線排程合併重新註冊，避免在 SPP/HID 清理前 unregister。 */
    fun configureTouchpadMode(ptp: Boolean): Boolean {
        if (touchpadPtpMode == ptp) return false
        touchpadPtpMode = ptp
        // 使用者明確切換模式後重新計算失敗次數。
        resetPtpRecovery()
        Log.i(TAG, "觸控板模式更新為 PTP=$ptp，等待連線排程重新註冊")
        return true
    }

    // 由 HidReconnectManager 在「ACL 已連上但 HID 卡 connecting、輪詢逾時」時呼叫。
    // reRegister 試過仍不行就累計，達門檻停止無限重連。
    // 只在 ACL 連上(host 可達/已 bond) 後呼叫 → 不會把「電腦端 remove 後連未配對 host 的失敗」誤判。
    internal fun notePtpAclStall() {
        hidCallbackOwners.runCurrent {
            val failure = ptpRecovery.aclStalled(touchpadPtpMode, autoPairFlag) ?: return@runCurrent
            Log.w(TAG, "PTP ACL 連上但 HID 卡 connecting，第 ${failure.count}/${PtpRecoveryPolicy.FAILURE_LIMIT} 次")
            if (failure.shouldStop) stopPtpAutoReconnect()
        }
    }

    private fun cancelPtpStableCheck() = hidCallbackOwners.runCurrent {
        // Take-and-clear under the owner lock; Handler.removeCallbacks itself is thread-safe.
        val pending = ptpStableCheck
        ptpStableCheck = null
        pending?.let(mainHandler::removeCallbacks)
        ptpRecovery.cancelStability()
    }

    private fun resetPtpRecovery() = hidCallbackOwners.runCurrent {
        cancelPtpStableCheck()
        ptpRecovery.reset()
    }

    private fun invalidatePtpConnection() = hidCallbackOwners.runCurrent {
        cancelPtpStableCheck()
        ptpRecovery.invalidateConnection()
    }

    // 秒斷或 ACL 卡住都不能單憑現象確定描述符是根因；停止重連，交由使用者換模式並重新配對。
    private fun stopPtpAutoReconnect() {
        autoPairFlag = false
        pendingConnectAddress = null
        resetPtpRecovery()
        reconnect.cancelAll()
        Log.e(TAG, "PTP 連續連線失敗，停止自動重連；可能需要關閉 PTP 並重新配對")
        appContext?.let { fireProblem(AppLocales.getString(it, R.string.msg_ptp_reconnect_stopped)) }
    }

    // --- 核心邏輯：手動連線 ---
    fun connect(address: String): Boolean = connectToTarget(address)

    private fun connectToTarget(address: String): Boolean {
        if (!BluetoothAdapter.checkBluetoothAddress(address)) {
            Log.w(TAG, "無效的藍牙位址: $address")
            return false
        }
        // Invalidate delayed ACL/poll work before changing the selected target.
        reconnect.cancelAll()
        // 先記錄目標，再檢查 hidProxy。首次啟動時 HID proxy / registerApp 是非同步的，
        // 使用者可能在服務 ready 前就選裝置；這時 onAppStatusChanged 會接手補連。
        // 若 pendingConnectAddress 是別的裝置（例如 APP 開啟時自動連舊裝置還卡在 CONNECTING），
        // 先送 disconnect 把那邊取消，否則手機系統藍牙頁面會一直顯示舊裝置「正在連線」。
        val previousPending = pendingConnectAddress
        if (previousPending != null && previousPending != address &&
            BluetoothAdapter.checkBluetoothAddress(previousPending)) {
            try {
                val oldDevice = btAdapter?.getRemoteDevice(previousPending)
                if (oldDevice != null) {
                    disconnectHidCleanly(oldDevice)
                    Log.d(TAG, "取消舊的 pending 連線: $previousPending")
                }
            } catch (e: SecurityException) {
                Log.w(TAG, "取消舊 pending 連線權限失效", e)
            }
        }
        lastConnectedAddress = address
        pendingConnectAddress = address
        autoPairFlag = true
        // 使用者手動發起，視為全新嘗試：重連計數歸零、取消任何排程中的延遲重連與卡住看門狗
        resetPtpRecovery()
        reconnect.onConnected()
        reconnect.cancelStateWatchdog()

        val hid = hidProxy
        if (!isReadyForConnect || hid == null) {
            Log.i(TAG, "HID 尚未 ready，保留連線意圖等待註冊完成: $address")
            // onAppStatusChanged(true) 會呼叫 autoConnectIfPossible，無需 UI 猜固定延遲。
            if (appContext != null) binder.ensureDesiredDescriptor()
            return true
        }
        return attemptHidConnect(
            connect = {
                val device = btAdapter?.getRemoteDevice(address)
                if (device == null) {
                    false
                } else {
                    Log.d(TAG, "正在手動連線至: ${device.name ?: address}")
                    hostDevice?.let {
                        if (it.address != address) disconnectHidCleanly(it)
                    }
                    reconnect.startStateWatchdog(address, BluetoothProfile.STATE_CONNECTING)
                    hid.connect(device).also { accepted ->
                        if (!accepted) Log.w(TAG, "hid.connect 同步回 false: $address")
                    }
                }
            },
            rollback = {
                // A synchronous callback may already have completed or replaced this target.
                if (clearPendingConnect(address)) reconnect.cancelStateWatchdog()
            },
            onPermissionFailure = { Log.w(TAG, "手動連線權限失效", it) },
        )
    }

    /**
     * 主動斷開連線並請求 SPP 拆解；需要等待 SPP 關閉時使用 ConnectionManager.disconnectInOrder。
     *
     * @param disableAutoPair 必須明確指定。傳 `true` = 使用者主動切斷，會關閉 autoPairFlag
     * 防止 STATE_DISCONNECTED 立刻重連回來；傳 `false` 表示「只斷一下、之後自動重連回來」，
     * 例如切換配對裝置前的暫時斷線。歷史上預設值是 false 但容易被誤用——任何只想暫停連線
     * 的呼叫端都會踩到「斷線後立刻又被自動重連回來」這個雷，故移除預設值，強制呼叫端寫清楚意圖。
     */
    fun disconnect(device: BluetoothDevice, disableAutoPair: Boolean) {
        reconnect.cancelAll()
        if (disableAutoPair) autoPairFlag = false
        if (disableAutoPair || pendingConnectAddress == device.address) pendingConnectAddress = null
        disconnectHidCleanly(device)
        if (hostDevice?.address == device.address) {
            invalidatePtpConnection()
            // 不等 STATE_DISCONNECTED callback 才清 host（wake lock 隨之釋放）：某些 ROM 在
            // 使用者主動斷線後不會再回 callback，否則裝置會一直無法進入低耗電。
            hostDevice = null
            // 主動通知訂閱者「已斷線」。onConnectionStateChanged 雖然之後也可能呼叫到,
            // 但那時 hostDevice 已被我們 null 掉、wasCurrentHost=false → 早退 return,
            // 不會 fire——Service 的通知會卡在「已連線」直到下次事件。
            fireDisconnected()
        }
    }

    /** A user disconnect recorded before the Service initialized keeps the restored target idle. */
    fun disableAutoPair() {
        autoPairFlag = false
        reconnect.cancelRecovery()
    }

    /** Stop pending connection attempts and automatic reconnect when no host is currently connected. */
    internal fun cancelPendingConnect(disableAutoPair: Boolean, nextTargetAddress: String? = null) {
        reconnect.cancelAll()
        val pending = pendingConnectAddress
        val shouldDisconnectPending = pending != null && (nextTargetAddress == null || pending != nextTargetAddress)
        if (disableAutoPair) {
            autoPairFlag = false
            pendingConnectAddress = null
        } else if (shouldDisconnectPending) {
            pendingConnectAddress = null
        }
        if (shouldDisconnectPending && appContext != null && hidProxy != null &&
            BluetoothAdapter.checkBluetoothAddress(pending)) {
            try {
                btAdapter?.getRemoteDevice(pending)?.let(::disconnectHidCleanly)
            } catch (e: SecurityException) {
                Log.w(TAG, "取消 pending 連線權限失效", e)
            }
        }
    }

    /** Automatic reconnect claims its target the same way a manual connect does. */
    internal fun markPendingConnect(address: String) {
        pendingConnectAddress = address
    }

    /** Rolls back a rejected connect only if no callback has completed or replaced the target. */
    internal fun clearPendingConnect(address: String): Boolean {
        if (pendingConnectAddress != address) return false
        pendingConnectAddress = null
        return true
    }

    fun autoConnectIfPossible() = reconnect.autoConnectIfPossible()

    internal fun prepareForShutdown(): ShutdownResources {
        invalidatePtpConnection()
        autoPairFlag = false
        pendingConnectAddress = null
        reconnect.cancelAll()
        binder.cancelRegistrationRecovery()
        // Wait for any already-running callback, then reject late callbacks before
        // capturing handles. Otherwise an old callback can republish after detach.
        profileRequestOwners.invalidate()
        val resources = hidCallbackOwners.runCurrent {
            val release = captureHidRelease()
            hidCallbackOwners.invalidate()
            ShutdownResources(hidProxy ?: release?.hid, hostDevice, release).also { currentHidRelease = null }
        }
        // Detach before any blocking platform call. A resumed generation may now install new
        // values; cleanup of [resources] never writes these current-session fields again.
        clearLink()
        // This path detaches the proxy. Preserving REGISTERED would make the next
        // same-process init skip ensureRegistration even though hidProxy is null.
        // Clear it after callback invalidation so an in-flight callback cannot restore it.
        binder.markUnregistered()
        broadcasts?.unregister()
        return resources
    }

    /** The in-memory target changes now; the SharedPreferences write runs after HID locks are released. */
    internal fun persistLastConnectedAddress(address: String) {
        lastConnectedAddress = address
        val history = deviceHistory ?: return
        effects.emit { history.lastConnectedMac = address }
    }

    fun forgetDevice(address: String) {
        if (lastConnectedAddress == address) lastConnectedAddress = null
        if (pendingConnectAddress == address) {
            pendingConnectAddress = null
            reconnect.cancelAll()
            fireTransitionAborted()
        }
    }

    // --- BluetoothProfile.ServiceListener 回調 ---

    /** Each proxy request gets an owner token so callbacks from a cleaned-up binding stay stale. */
    internal fun requestHidProfileProxy(context: Context): Boolean {
        val requestOwner = profileRequestOwners.next()
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
                if (profile != BluetoothProfile.HID_DEVICE || proxy !is BluetoothHidDevice) return
                val accepted = profileRequestOwners.runIfCurrent(requestOwner) {
                    binder.handleServiceConnected(proxy)
                }
                if (!accepted) {
                    try { btAdapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, proxy) }
                    catch (e: SecurityException) { Log.w(TAG, "舊 HID proxy close 權限失效: ${e.message}") }
                }
            }

            override fun onServiceDisconnected(profile: Int) {
                if (profile == BluetoothProfile.HID_DEVICE) {
                    profileRequestOwners.runIfCurrent(requestOwner) { binder.handleServiceDisconnected() }
                }
            }
        }
        val adapter = btAdapter ?: return false
        return try {
            adapter.getProfileProxy(context, listener, BluetoothProfile.HID_DEVICE)
        } catch (e: SecurityException) {
            Log.w(TAG, "取得 HID proxy 權限失效: ${e.message}")
            false
        }
    }

    /** Closing a stuck proxy must also invalidate its late ServiceListener callbacks. */
    internal fun invalidateHidProfileRequest() {
        profileRequestOwners.invalidate()
    }

    internal fun attachHidProxy(proxy: BluetoothHidDevice) {
        hidProxy = proxy
    }

    /** Detaches [old] only while it is still current; its late profile and HID callbacks go stale. */
    internal fun detachHidProxy(old: BluetoothHidDevice) = effects.guarded {
        val prevHost = synchronized(hidReportSessionLock) {
            if (link.proxy !== old) return@guarded
            val host = link.host
            link = link.cleared()
            host
        }
        wakeLock.follow { link.host != null }
        publishHardware()
        invalidateHidProfileRequest()
        invalidateHidCallbacks()
        if (prevHost != null) fireDisconnected()
    }

    // --- BluetoothHidDevice.Callback ownership ---

    /** A registration owns its callback; shutdown/re-register makes all earlier callbacks inert. */
    internal fun callbackForNewHidRegistration(
        ptp: Boolean = touchpadPtpMode,
        hid: BluetoothHidDevice? = hidProxy,
    ): BluetoothHidDevice.Callback {
        val release = hid?.let { HidReleaseTarget(it, HidReleaseObservation()) }
        val owner = hidCallbackOwners.runCurrent {
            invalidatePtpConnection()
            synchronized(hidReportSessionLock) { link = link.invalidated() }
            currentHidRelease = release
            hidCallbackOwners.next()
        }
        return object : BluetoothHidDevice.Callback() {
            override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
                Log.i(TAG, "HID app status owner=$owner registered=$registered cleanup=${release?.observation?.isRetired == true}")
                if (release?.observation?.consumeStatus(registered) == true) return
                hidCallbackOwners.runIfCurrent(owner) {
                    if (hidProxy === hid) {
                        if (!registered) synchronized(hidReportSessionLock) { link = link.invalidated() }
                        binder.handleAppStatusChanged(registered, ptp)
                    }
                }
            }

            override fun onConnectionStateChanged(device: BluetoothDevice?, state: Int) {
                hidCallbackOwners.runIfCurrent(owner) {
                    if (hidProxy !== hid) return@runIfCurrent
                    // This callback proves the captured descriptor even if app-status was lost.
                    if (state == BluetoothProfile.STATE_CONNECTED && device != null &&
                        device.address == (pendingConnectAddress ?: lastConnectedAddress)) {
                        binder.markRegistered(ptp)
                        if (!isReadyForConnect) { binder.ensureDesiredDescriptor(); return@runIfCurrent }
                    }
                    handleConnectionStateChanged(device, state)
                }
            }

            override fun onSetReport(device: BluetoothDevice?, type: Byte, id: Byte, data: ByteArray?) {
                hidCallbackOwners.runIfCurrent(owner) {
                    if (hid != null && hidProxy === hid) handleSetReport(hid, ptp, device, type, id, data)
                }
            }

            override fun onGetReport(device: BluetoothDevice?, type: Byte, id: Byte, bufferSize: Int) {
                hidCallbackOwners.runIfCurrent(owner) {
                    if (hid != null && hidProxy === hid) handleGetReport(hid, ptp, device, type, id, bufferSize)
                }
            }
        }
    }

    internal fun invalidateHidCallbacks() {
        invalidatePtpConnection()
        hidCallbackOwners.invalidate()
        synchronized(hidReportSessionLock) { link = link.invalidated() }
        reconnect.cancelRecovery()
    }

    /** Callback and queried CONNECTED results must publish the same connection transition. */
    internal fun acceptHidConnection(device: BluetoothDevice, hid: BluetoothHidDevice?) = hidCallbackOwners.runCurrent {
        val expectedAddress = pendingConnectAddress ?: lastConnectedAddress
        if (device.address != expectedAddress || hidProxy !== hid || !isReadyForConnect) return@runCurrent false
        // A late callback after polling must not restart the short/stable connection clocks.
        if (hostDevice?.address == device.address && pendingConnectAddress == null &&
            ptpRecovery.isConnected(device.address)) return@runCurrent true

        reconnect.cancelStateWatchdog()
        hostDevice = device
        pendingConnectAddress = null
        reconnect.onConnected()
        persistLastConnectedAddress(device.address)
        autoPairFlag = true
        cancelPtpStableCheck()
        val stableTicket = ptpRecovery.connected(device.address, android.os.SystemClock.elapsedRealtime())
        if (touchpadPtpMode) {
            val r = object : Runnable {
                override fun run() {
                    hidCallbackOwners.runCurrent {
                        if (ptpStableCheck === this) ptpStableCheck = null
                        if (touchpadPtpMode && hostDevice?.address == stableTicket.address) {
                            ptpRecovery.markStable(stableTicket, android.os.SystemClock.elapsedRealtime())
                        }
                    }
                }
            }
            ptpStableCheck = r
            mainHandler.postDelayed(r, PtpRecoveryPolicy.STABLE_CONNECTION_MS)
        }
        // Publish policy before listeners: a cancelled subscriber must not leave it incomplete.
        if (hid != null) fireConnected(hid, device)
        true
    }

    private fun handleConnectionStateChanged(device: BluetoothDevice?, state: Int) {
        Log.i(TAG, "連線狀態更新: ${when(state) {
            BluetoothProfile.STATE_CONNECTING -> "正在連線"
            BluetoothProfile.STATE_CONNECTED -> "已連線"
            BluetoothProfile.STATE_DISCONNECTING -> "斷開中"
            BluetoothProfile.STATE_DISCONNECTED -> "已斷開"
            else -> "狀態: $state"
        }}")

        if (state == BluetoothProfile.STATE_CONNECTED) {
            if (device != null) {
                val expectedAddress = pendingConnectAddress ?: lastConnectedAddress
                if (expectedAddress == null || device.address != expectedAddress) {
                    Log.d(TAG, "忽略非目前目標裝置的連線事件: ${device.address}")
                    return
                }
                acceptHidConnection(device, hidProxy)
            }
        } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
            onPlatformDisconnected(device)
        } else if (state == BluetoothProfile.STATE_CONNECTING || state == BluetoothProfile.STATE_DISCONNECTING) {
            val address = device?.address ?: return
            val belongsToCurrentOperation = address == pendingConnectAddress || address == hostDevice?.address
            if (belongsToCurrentOperation) {
                reconnect.startStateWatchdog(address, state)
            } else {
                Log.d(TAG, "忽略非目前操作裝置的中間狀態: $address, state=$state")
            }
        }
    }

    // --- Link loss: six named transitions clear the current HID link ---
    //
    // Each replaces [link] in one HidLinkSession swap (rows that drop both proxy and host use
    // clearLink, a single generation bump) and keeps its existing order and side effects. Every
    // row also notifies hardwareChanged once the link is gone, and the connection wake lock is
    // released by [updateLink] itself. The differences, kept visible for the follow-up that
    // decides which of them are intended:
    //
    //   transition               SPP       autoPair  pending       host     proxy  listeners
    //   onBluetoothTurnedOff     close     keep      keep          clear    clear  disconnected if had host
    //   disconnect               close     off(1)    clear(1,2)    if host  keep   disconnected if host
    //   prepareForShutdown       by caller off       clear         clear    clear  none (caller marks intent first)
    //   onPlatformDisconnected   if host   keep(3)   if target     if host  keep   disconnected
    //   onHidProfileServiceLost  keep      keep      keep          clear    clear  disconnected
    //   abandonStuckConnection   keep      off       clear         clear    keep   problem only (manager)
    //
    //   (1) when disableAutoPair  (2) or when pending is [disconnect]'s device
    //   (3) unless the PTP short-connection policy stops reconnect

    internal fun onPlatformDisconnected(
        device: BluetoothDevice?,
        reconnectManager: HidReconnectManager = reconnect,
    ) {
        val disconnectedAddress = device?.address
        val wasCurrentHost = disconnectedAddress != null && disconnectedAddress == hostDevice?.address
        val wasPendingConnect = disconnectedAddress != null && disconnectedAddress == pendingConnectAddress

        if (!wasCurrentHost && !wasPendingConnect) {
            Log.d(TAG, "忽略非目前目標裝置的斷線事件: ${disconnectedAddress ?: "unknown"}")
            return
        }

        // A 的遲到 DISCONNECTED 可能在 B 已連線後才抵達。必須先驗證 callback
        // 屬於目前 session，否則會取消 B 的 watchdog；wake lock 只跟著 host 走。
        reconnectManager.cancelStateWatchdog()
        cancelPtpStableCheck()

        if (wasCurrentHost) {
            hostDevice = null
            // HID 自然斷線（PC 端先掉、link supervision timeout 等）：SPP 也必然
            // 跟著失效，要主動關掉 socket，否則 reader 還會阻塞在已壞的 fd 上，
            // 同時 PC 那邊的 SppSession 要等 11 秒心跳超時才會放手。
            requestSppDisconnect()
        }
        if (wasPendingConnect) {
            pendingConnectAddress = null
        }
        fireDisconnected()

        // PTP 模式下，只算「真的連上(wasCurrentHost) 後撐不到 5 秒就斷」的秒斷。
        // 連線「嘗試失敗」(wasPendingConnect、從沒 CONNECTED) 不算，否則
        // 在電腦端 bluetoothctl remove 後手機重連一個未配對 PC 的正常失敗，會被誤判成風暴而誤觸
        // hard-stop 把 autoPairFlag 關掉 → 之後連不上要重啟 app。
        val failure = ptpRecovery.disconnected(
            android.os.SystemClock.elapsedRealtime(), wasCurrentHost, touchpadPtpMode, autoPairFlag,
        )
        if (failure != null) {
            Log.w(TAG, "PTP 連上後秒斷，第 ${failure.count}/${PtpRecoveryPolicy.FAILURE_LIMIT} 次")
            if (failure.shouldStop) {
                stopPtpAutoReconnect()
                return
            }
        }

        // 只有在 autoPairFlag 仍然開啟時，才進行自動重連
        if (autoPairFlag) reconnectManager.scheduleAutoReconnectAfterDisconnect()
    }

    /** The profile service died; registration recovery stays with [HidProfileBinder]. */
    internal fun onHidProfileServiceLost() = effects.guarded {
        invalidateHidCallbacks()
        clearLink()
        fireDisconnected()
    }

    /** CONNECTING/DISCONNECTING outlived the watchdog; [HidReconnectManager] reports the problem. */
    internal fun abandonStuckConnection() {
        autoPairFlag = false
        pendingConnectAddress = null
        hostDevice = null
        reconnect.cancelRecovery()
    }

    /** Fixture seam for this process-wide object; production writes use the transitions above. */
    @VisibleForTesting
    internal fun setLinkStateForTest(
        hid: BluetoothHidDevice? = hidProxy,
        host: BluetoothDevice? = hostDevice,
        pending: String? = pendingConnectAddress,
        last: String? = lastConnectedAddress,
        autoPair: Boolean = autoPairFlag,
        radioReady: Boolean = hidRadioReady,
    ) {
        hidProxy = hid
        hostDevice = host
        pendingConnectAddress = pending
        lastConnectedAddress = last
        autoPairFlag = autoPair
        hidRadioReady = radioReady
    }

    private val controlReports = HidControlReports()

    private fun handleSetReport(
        hid: BluetoothHidDevice,
        ptp: Boolean,
        device: BluetoothDevice?,
        type: Byte,
        id: Byte,
        data: ByteArray?,
    ) {
        if (device == null || hidProxy !== hid) return
        val status = controlReports.set(ptp, type, id, data)
        try {
            hid.reportError(device, status)
        } catch (e: SecurityException) {
            Log.e(TAG, "HID reportError 權限不足", e)
        }
    }

    private fun handleGetReport(
        hid: BluetoothHidDevice,
        ptp: Boolean,
        device: BluetoothDevice?,
        type: Byte,
        id: Byte,
        bufferSize: Int,
    ) {
        if (device == null || hidProxy !== hid) return
        try {
            when (val reply = controlReports.get(ptp, type, id, bufferSize)) {
                is HidControlReports.Reply.Data -> hid.replyReport(device, type, id, reply.bytes)
                is HidControlReports.Reply.Error -> hid.reportError(device, reply.code)
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "HID getReport 回覆權限不足", e)
        }
    }
}
