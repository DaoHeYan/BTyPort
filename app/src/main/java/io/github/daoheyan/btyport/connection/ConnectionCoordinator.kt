package io.github.daoheyan.btyport.connection

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.provider.Settings
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.widget.ArrayAdapter
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.daoheyan.btyport.BluetoothPermissions
import io.github.daoheyan.btyport.R
import io.github.daoheyan.btyport.SelectDeviceActivity
import io.github.daoheyan.btyport.databinding.ActivityMainBinding
import io.github.daoheyan.btyport.device.DeviceHistoryRepository
import io.github.daoheyan.btyport.device.DeviceListDialog
import io.github.daoheyan.btyport.hid.HidScope
import io.github.daoheyan.btyport.input.InputModeController
import io.github.daoheyan.btyport.state.ConnectionState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

const val SELECT_DEVICE_REQUEST_CODE = 999

/**
 * Owns the HID/SPP connection lifecycle: device pick → connect → status text,
 * plus the Spinner dropdown / device-list popup that triggers (re)connects.
 * MainActivity forwards onActivityResult here.
 */
@SuppressLint("ClickableViewAccessibility", "SetTextI18n", "MissingPermission")
class ConnectionCoordinator(
    private val activity: AppCompatActivity,
    private val binding: ActivityMainBinding,
    private val deviceHistory: DeviceHistoryRepository,
    private val onAllKeysUp: () -> Unit,
    private val onHidConnected: () -> Unit,
) {
    /** Framework handle derived from the process-wide state; never an independently writable truth. */
    val connectedDevice: BluetoothDevice?
        get() {
            val connected = ConnectionStatus.state.value as? ConnectionState.Connected ?: return null
            return try {
                BluetoothAdapter.getDefaultAdapter()?.getRemoteDevice(connected.address)
            } catch (e: IllegalArgumentException) {
                Log.w("ConnectionCoord", "目前連線位址無效", e)
                null
            } catch (e: SecurityException) {
                Log.w("ConnectionCoord", "解析目前連線裝置權限失效", e)
                null
            }
        }

    private lateinit var inputMode: InputModeController

    private var stateCollectionJob: Job? = null
    private var initialFailureJob: Job? = null
    private var pendingInitialFailureMessage: String? = null
    private val _deferringInitialFailure = MutableStateFlow(false)
    /** True while a startup failure dialog is delayed so the user sees "Connecting..." first. */
    val deferringInitialFailure: StateFlow<Boolean> = _deferringInitialFailure.asStateFlow()
    // Activity selection waiting for its endpoint; Service/HID readiness belongs below this boundary.
    private var pendingBindingAddress: String? = null

    // Binding owns only the Android connection; commands are a Service-lifetime endpoint.
    val serviceBinding = BtServiceBinding(activity.applicationContext)

    // 連線異常對話框參考——同時只允許一個，避免 fireProblem 連發時疊出多個 dialog。
    private var btProblemDialog: AlertDialog? = null
    
    private var deviceListPopup: android.widget.ListPopupWindow? = null
    // popup dismiss 時間戳：用來擋「點 anchor 收起 popup 後立刻再開」的 race。
    // ListPopupWindow 的 outside-touch dismiss 比 anchor 的 click handler 早一拍跑,
    // 沒有 guard 的話，click handler 看到 isShowing=false → 重開，使用者覺得收不起來。
    private var deviceListPopupDismissedAt: Long? = null

    fun attach(inputMode: InputModeController) {
        this.inputMode = inputMode
    }

    fun install(deferInitialFailure: Boolean = false) {
        observeConnectionState(deferInitialFailure)
        // 先記錄，避免已就緒的 binding 在 listener 安裝時立即回呼而漏掉啟動請求。
        pendingBindingAddress = deviceHistory.lastConnectedMac
        serviceBinding.bind()
        setupConnectionListener()
        setupConnectDropdown()

        // 啟動時自動嘗試連回上一個裝置——但要等 binding ready 才知道 service 是否
        // 「已經連著」。config 變更（換語言等）重建 Activity 時，連線本體還活在
        // BluetoothService；若這裡直接 connectToDevice，新 coordinator 的
        // connectedDevice=null 會讓同台 no-op guard 失效，走進 sppDisconnect → 重連
        // 流程，SPP 白掉一次又跳「已斷線」——正是 MainActivity.onDestroy 用
        // isChangingConfigurations 跳過斷線想避免的事。實際連線決策在
        // onServiceBindingChanged。
    }

    fun onBluetoothPermissionGranted() {
        onBindingReady()
    }

    private fun onBindingReady() {
        if (!BluetoothPermissions.hasConnectPermission(activity)) return
        // onResume() can run before bindService delivers onServiceConnected.  In that case
        // resumeService() is a no-op; retry it at the binding boundary so an idle-shutdown
        // generation is brought back before we replay the connection request.
        serviceBinding.commands?.resumeService()
        val mac = pendingBindingAddress ?: return
        pendingBindingAddress = null
        if (activity.isFinishing || activity.isDestroyed) return
        val currentState = ConnectionStatus.state.value
        val alreadyTargeting = (currentState is ConnectionState.Connected && currentState.address == mac) ||
            (currentState is ConnectionState.Preparing && currentState.targetAddress == mac) ||
            (currentState is ConnectionState.Connecting && currentState.targetAddress == mac)
        if (!alreadyTargeting) connectToDevice(mac)
    }

    fun handleActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != SELECT_DEVICE_REQUEST_CODE) return
        cancelInitialFailure()
        if (resultCode != AppCompatActivity.RESULT_OK) {
            // 使用者取消了選擇（或直接按返回鍵離開）
            // 嘗試連回剛剛斷開的裝置
            deviceHistory.lastConnectedMac?.let { mac ->
                connectToDevice(mac)
            }
            return
        }
        val address = data?.getStringExtra("DEVICE_ADDRESS") ?: return
        Log.d("MainActivity", "從 SelectDeviceActivity 選擇了裝置: $address")
        // 管理入口已斷線並重新註冊；controller 會等註冊回呼後才實際連線。
        connectToDevice(address)
    }

    fun teardown() {
        pendingBindingAddress = null
        cancelInitialFailure()
        stateCollectionJob?.cancel()
        stateCollectionJob = null
        serviceBinding.removeListener(bindingListener)
        serviceBinding.unbind()
        // 對話框與下拉選單參考 Activity 的 window，Activity 死掉前要主動 dismiss 避免 window leak
        try {
            deviceListPopup?.setOnDismissListener(null)
            deviceListPopup?.takeIf { it.isShowing }?.dismiss()
        } catch (e: IllegalArgumentException) {
            Log.w("ConnectionCoord", "裝置選單 window 已移除: ${e.message}")
        }
        deviceListPopup = null
        DeviceListDialog.dismissEditDialog()
        try { btProblemDialog?.takeIf { it.isShowing }?.dismiss() }
        catch (e: IllegalArgumentException) { Log.w("ConnectionCoord", "對話框 window 已移除: ${e.message}") }
        btProblemDialog = null
    }

    private fun setupConnectDropdown() {
        binding.buttonConnect.adapter = ArrayAdapter(
            activity, android.R.layout.simple_spinner_dropdown_item, listOf(activity.getString(R.string.select_device_prompt))
        )
        binding.buttonConnect.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP) showDeviceListPopup()
            true
        }
        binding.layoutConnectTrigger.setOnClickListener { showDeviceListPopup() }
    }

    private fun showDeviceListPopup() {
        if (deviceListPopup?.isShowing == true) {
            deviceListPopup?.dismiss()
            deviceListPopup = null
            return
        }
        // 剛剛因為點到 anchor 而 dismiss 的視窗 → 這次 click 是同一次「想收起」的動作,
        // 不要又開回來。300ms 抓得住正常雙連點，使用者真心想再開也只是稍等一下。
        if (deviceListPopupDismissedAt?.let { SystemClock.uptimeMillis() - it < 300 } == true) return
        deviceListPopup = DeviceListDialog.showList(
            activity = activity,
            anchor = binding.layoutConnectTrigger,
            repo = deviceHistory,
            onSelectMac = { mac ->
                cancelInitialFailure()
                connectToDevice(mac)
            },
            onAddNew = { showSelectDevice() },
            onRecordUpdated = { device -> onDeviceRecordUpdated(device.address, device.name) },
            onRecordDeleted = { device ->
                serviceBinding.commands?.forgetDevice(device.address)
            },
        )
        deviceListPopup?.setOnDismissListener {
            deviceListPopupDismissedAt = SystemClock.uptimeMillis()
            deviceListPopup = null
        }
    }

    private fun onDeviceRecordUpdated(mac: String, newName: String) {
        serviceBinding.commands?.updateConnectedDeviceName(mac, newName)
        val connectedMac = ConnectionStatus.connectedAddress
        if (connectedMac == mac) {
            if (!deviceHistory.isSppEnabled(mac)) {
                serviceBinding.commands?.sppDisconnect(userInitiated = true)
            }
            // Do not mutate touchpadPtpMode while this host stays connected: changing the desired
            // mode makes isReadyForConnect false and blocks active HID reports until re-register.
            // Reconnect/showSelectDevice syncs the new mode once the old session is torn down.
            if (::inputMode.isInitialized) {
                inputMode.refreshAvailability()
            }
        } else if (connectedMac == null && deviceHistory.lastConnectedMac == mac) {
            serviceBinding.commands?.configureTouchpadMode(deviceHistory.isPtpEnabled(mac))
        }
    }

    private fun showSelectDevice() {
        pendingBindingAddress = null
        cancelInitialFailure()
        val commands = serviceBinding.commands ?: return
        val targetMac = ConnectionStatus.connectedAddress ?: deviceHistory.lastConnectedMac
        commands.disconnectInOrder(true) { current ->
            if (!current) return@disconnectInOrder
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                targetMac?.let { mac ->
                    commands.configureTouchpadMode(deviceHistory.isPtpEnabled(mac))
                }
                commands.reRegisterHidApp()
                // 管理頁不需要等 HID 註冊；返回／選定後的連線由註冊 readiness 推進。
                activity.startActivityForResult(
                    Intent(activity, SelectDeviceActivity::class.java), SELECT_DEVICE_REQUEST_CODE
                )
            }
        }
    }

    private fun connectToDevice(mac: String) {
        // 即使選到目前裝置，也要取消之前捕捉舊 MAC 的啟動自動連線。
        pendingBindingAddress = null
        val connected = ConnectionStatus.state.value as? ConnectionState.Connected
        val desiredPtp = deviceHistory.isPtpEnabled(mac)
        // 已連到同一台且 PTP 描述符一致 → no-op；若 PTP 已切換則必須重新斷線、註冊與連線。
        if (connected?.address == mac && connected.ptpActive == desiredPtp) return

        val commands = serviceBinding.commands
        if (commands == null) {
            // Replay the whole selection after binding, including its descriptor configuration.
            // Without a binding there is no command path; the replayed switch records the intent.
            pendingBindingAddress = mac
            return
        }

        val switching = connected != null
        onAllKeysUp()
        // 切換由 ConnectionManager 的有序斷線統一負責。這裡只更新 UI／輸入路由；
        // 若使用預設副作用會先呼叫 sppDisconnect，讓後續排序流程拿不到正在 close 的 socket。
        if (::inputMode.isInitialized && inputMode.isSpp) {
            inputMode.refreshAvailability()
        }
        HidScope.scope.launch(Dispatchers.Main.immediate) {
            if (!commands.switchTo(mac, desiredPtp, switching)) {
                Log.w("ConnectionCoord", "Device selection cancelled or could not continue: $mac")
            }
        }
    }

    private val bindingListener = object : BtServiceBinding.Listener {
        override fun onServiceBindingChanged(bound: Boolean) {
            if (bound) activity.runOnUiThread { onBindingReady() }
        }
    }

    private fun setupConnectionListener() {
        serviceBinding.addListener(bindingListener)
    }

    private fun observeConnectionState(deferInitialFailure: Boolean) {
        stateCollectionJob?.cancel()
        stateCollectionJob = activity.lifecycleScope.launch {
            var previous: ConnectionState? = null
            ConnectionStatus.state.collect { state ->
                when (state) {
                    is ConnectionState.Connected -> {
                        cancelInitialFailure()
                        val old = previous as? ConnectionState.Connected
                        if (old?.address != state.address) {
                            onHidConnectedInternal()
                        }
                    }
                    ConnectionState.Idle -> {
                        cancelInitialFailure()
                        if (previous != null && previous !is ConnectionState.Idle) {
                            handleUnexpectedDisconnect()
                        }
                    }
                    is ConnectionState.Disconnecting -> cancelInitialFailure()
                    is ConnectionState.Failed -> {
                        val old = previous as? ConnectionState.Failed
                        if (old?.message != state.message) {
                            if (shouldDeferInitialFailure(deferInitialFailure, previous, initialFailureJob != null)) {
                                deferInitialFailureDialog(state.message)
                            } else {
                                cancelInitialFailure()
                                resetUiToDisconnected()
                                showBluetoothProblemDialog(state.message)
                            }
                        }
                    }
                    is ConnectionState.Preparing,
                    is ConnectionState.Connecting -> Unit
                }
                previous = state
            }
        }
    }

    private fun deferInitialFailureDialog(message: String) {
        pendingInitialFailureMessage = message
        _deferringInitialFailure.value = true
        if (initialFailureJob != null) return
        initialFailureJob = activity.lifecycleScope.launch {
            delay(INITIAL_FAILURE_DIALOG_DELAY_MS)
            val failureMessage = pendingInitialFailureMessage
            initialFailureJob = null
            pendingInitialFailureMessage = null
            _deferringInitialFailure.value = false
            if (failureMessage != null && shouldShowDeferredFailure(ConnectionStatus.state.value)) {
                resetUiToDisconnected()
                showBluetoothProblemDialog(failureMessage)
            }
        }
    }

    private fun cancelInitialFailure() {
        initialFailureJob?.cancel()
        initialFailureJob = null
        pendingInitialFailureMessage = null
        _deferringInitialFailure.value = false
    }

    private fun onHidConnectedInternal() {
        // 連線成功 = 任何先前的「連線異常」對話框都失效了，主動關掉避免使用者看到
        // 殘留對話框問「為什麼明明連上了還叫我重啟藍牙」。發生時機：reconnect 慢到
        // state watchdog 在 30s 觸發 fireProblem，但稍晚才回 STATE_CONNECTED。
        // dismiss 對「Activity 已 destroyed」會丟 IllegalArgumentException——理論上
        // 我們在 runOnUiThread 內檢查 isFinishing 是夠的，但 fireConnected 走 Activity
        // 生命週期外的 path（Service 也可能 fire），保險加 try-catch。
        DeviceListDialog.dismissEditDialog()
        try { btProblemDialog?.takeIf { it.isShowing }?.dismiss() }
        catch (e: IllegalArgumentException) { Log.w("ConnectionCoord", "對話框 window 已移除: ${e.message}") }
        btProblemDialog = null

        onHidConnected()

        // 依目前主機的實際 SPP 就緒狀態繪製；Activity 重建只重新顯示，
        // 不修改輸入模式，也不關閉仍存活的 SPP 連線。
        inputMode.refreshAvailability()
    }

    /**
     * 非預期斷線：HID 自然掉線。切換裝置由 ConnectionManager 的 SPP→HID 非同步流程處理，
     * 所以這條 path 主要剩「對端離線／距離過遠」等真實斷線。切換中的 transient
     * onDisconnected 不應把 UI 文案蓋掉。
     *
     * connectionProblem 走 [resetUiToDisconnected] 不檢查這個 guard，因為 problem 是
     * 終局訊號（watchdog 已宣判失敗），必須蓋過任何 transient 文案。
     */
    private fun handleUnexpectedDisconnect() {
        when (ConnectionStatus.state.value) {
            is ConnectionState.Preparing,
            is ConnectionState.Connecting,
            is ConnectionState.Disconnecting -> return
            else -> Unit
        }
        resetUiToDisconnected()
    }

    /**
     * 連線異常專用對話框：把完整訊息呈現給使用者，並提供一鍵到系統藍牙設定的捷徑。
     * 之前只把訊息塞進通知欄裡截短了「請至系統藍牙設定關閉再開啟」這個關鍵指引,
     * 使用者不一定看得到。改用 AlertDialog + Intent.ACTION_BLUETOOTH_SETTINGS。
     */
    private fun showBluetoothProblemDialog(message: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        // 同時只顯示一個——多次 fireProblem 不疊出多個 dialog。
        if (btProblemDialog?.isShowing == true) return
        btProblemDialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.dlg_conn_error_title)
            .setMessage(message)
            .setPositiveButton(R.string.action_go_bt_settings) { _, _ ->
                try {
                    activity.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                } catch (e: android.content.ActivityNotFoundException) {
                    Log.w("ConnectionCoord", "系統沒有藍牙設定入口", e)
                } catch (e: SecurityException) {
                    Log.w("ConnectionCoord", "無法開啟藍牙設定", e)
                }
            }
            .setNegativeButton(R.string.action_close, null)
            .setOnDismissListener { btProblemDialog = null }
            .show()
    }

    /** Resets transient UI key state and refreshes the input mode when disconnected or failed. */
    private fun resetUiToDisconnected() {
        onAllKeysUp()
        inputMode.refreshAvailability()
    }

    internal companion object {
        const val INITIAL_FAILURE_DIALOG_DELAY_MS = 1_000L

        fun shouldDeferInitialFailure(
            deferInitialFailure: Boolean,
            previousState: ConnectionState?,
            hasPendingDeferral: Boolean,
        ): Boolean =
            deferInitialFailure && (previousState == null || hasPendingDeferral)

        fun shouldShowDeferredFailure(state: ConnectionState): Boolean =
            state is ConnectionState.Failed
    }

}
