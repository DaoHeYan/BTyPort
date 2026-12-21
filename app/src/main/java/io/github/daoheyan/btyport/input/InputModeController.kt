package io.github.daoheyan.btyport.input

import android.bluetooth.BluetoothDevice
import android.content.SharedPreferences
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import io.github.daoheyan.btyport.AppLocales
import io.github.daoheyan.btyport.R
import io.github.daoheyan.btyport.connection.BtServiceBinding
import io.github.daoheyan.btyport.connection.ConnectionStatus
import io.github.daoheyan.btyport.state.ConnectionNotice
import io.github.daoheyan.btyport.state.ConnectionState
import io.github.daoheyan.btyport.state.SppPhase
import io.github.daoheyan.btyport.state.SppStatusReason
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * 管 HID / SPP 模式切換。
 *
 *  - HID 模式按鈕（左側）：只有在未連線且未進行 SPP 連線時可點按，循環切換
 *    [InputModePreferences] 勾選的「enabled HID 模式」。
 *  - Switch toggle（右側）：只有握手完成才 checked；連線／重連中再次點按可取消。
 *  - 任一模式或就緒主機變更時透過 [onInputModeChanged] 重設遠端文字上下文。
 *
 * SPP 的持續狀態由 [ConnectionStatus] 提供（唯讀）；[BtServiceBinding] 提供目前生命週期的命令入口。
 */
class InputModeController(
    private val activity: AppCompatActivity,
    private val hidModeButton: TextView,
    private val sppToggle: SwitchMaterial,
    private val getConnectedDevice: () -> BluetoothDevice?,
    private val serviceBinding: BtServiceBinding,
    private val onInputModeChanged: () -> Unit,
    // 對端是否啟用 SPP（per-device 設定，使用者在裝置長按設定可關掉）。
    // 沒連線時回 true（UI 不擋 toggle，使用者切換命令會自行處理「請先連線」）。
    private val isSppEnabledForCurrentDevice: () -> Boolean = { true },
) {
    var preferredHid: InputMode = InputModePreferences.getPreferredHid(activity)
        private set
    val current: InputMode get() = if (switchState.ready) InputMode.SPP else preferredHid
    val isSpp: Boolean get() = current == InputMode.SPP

    private var suppressToggleCallback = false
    private var stateJob: Job? = null
    private var noticeJob: Job? = null
    private var lastObservedMode: InputMode = preferredHid
    private var lastReadyAddress: String? = null
    private var lastHidHostAddress: String? = null

    private val switchState: SppSwitchState
        get() = SppSwitchState(ConnectionStatus.currentSpp.phase)

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            InputModePreferences.PREF_KEY_PREFERRED_HID,
            InputModePreferences.PREF_KEY_ENABLED_HIDS -> {
                preferredHid = InputModePreferences.getPreferredHid(activity)
                renderUI()
                notifyIfModeChanged()
            }
        }
    }

    fun install() {
        lastObservedMode = current
        lastHidHostAddress = currentConnectedAddress()
        lastReadyAddress = if (switchState.ready) lastHidHostAddress else null

        hidModeButton.setOnClickListener {
            val state = switchState
            if (state.ready || state.busy) return@setOnClickListener
            preferredHid = InputModePreferences.cycleToNextEnabled(activity)
            renderUI()
            notifyIfModeChanged()
        }

        // Avoid restoring a stale checked state after recreation; renderUI() is the sole source.
        sppToggle.isSaveEnabled = false
        sppToggle.setOnCheckedChangeListener { _, _ ->
            if (suppressToggleCallback) return@setOnCheckedChangeListener
            // The widget's optimistic checked value is a click, not proof of readiness.
            if (switchState.toggleAction == SppSwitchState.Action.DISCONNECT) {
                serviceBinding.commands?.sppDisconnect(userInitiated = true)
                renderUI()
                return@setOnCheckedChangeListener
            }
            // 使用者切到 SPP 但裝置已被標記停用 SPP（例如連的是純 HID 電視盒）：
            // 直接擋下並回滾 toggle，否則 sppConnect 會 8s timeout 然後一直重試。
            if (getConnectedDevice() != null && !isSppEnabledForCurrentDevice()) {
                Toast.makeText(activity, R.string.toast_spp_disabled_device, Toast.LENGTH_SHORT).show()
                renderUI()
                return@setOnCheckedChangeListener
            }
            if (getConnectedDevice() == null) {
                Toast.makeText(activity, R.string.toast_connect_device_first, Toast.LENGTH_SHORT).show()
            } else {
                serviceBinding.commands?.sppConnect()
            }
            renderUI()
        }

        observeSppState()

        InputModePreferences.registerListener(activity, prefsListener)
        // 初始畫面只反映實際狀態，不依賴 Service binding 的先後順序。
        renderUI()
    }

    /** Re-render actual availability; rendering never starts or stops a transport. */
    fun refreshAvailability() = renderUI()

    fun teardown() {
        stateJob?.cancel()
        noticeJob?.cancel()
        stateJob = null
        noticeJob = null
        InputModePreferences.unregisterListener(activity, prefsListener)
    }

    // SPP 斷線提示常在「切語言觸發 Activity 重建」的瞬間打出，不能用正在銷毀的舊
    // Activity 的 resources（會慢一個語言）——統一走 AppLocales。
    private fun localizedString(resId: Int): String =
        AppLocales.getString(activity.applicationContext, resId)

    private fun currentConnectedAddress(): String? =
        (ConnectionStatus.state.value as? ConnectionState.Connected)?.address ?: getConnectedDevice()?.address

    private fun notifyIfModeChanged() {
        val mode = current
        val hidHostAddress = currentConnectedAddress()
        val readyAddress = if (switchState.ready) hidHostAddress else null
        val hidHostChanged = hidHostAddress != null && hidHostAddress != lastHidHostAddress
        if (mode != lastObservedMode ||
            (readyAddress != null && readyAddress != lastReadyAddress) ||
            hidHostChanged
        ) {
            lastObservedMode = mode
            lastReadyAddress = readyAddress
            lastHidHostAddress = hidHostAddress
            onInputModeChanged()
        } else {
            lastReadyAddress = readyAddress
            lastHidHostAddress = hidHostAddress
        }
    }

    private fun observeSppState() {
        stateJob?.cancel()
        stateJob = activity.lifecycleScope.launch {
            combine(ConnectionStatus.state, ConnectionStatus.sppState) { _, _ -> Unit }.collect {
                renderUI()
                notifyIfModeChanged()
            }
        }
        noticeJob?.cancel()
        noticeJob = activity.lifecycleScope.launch {
            ConnectionStatus.notices.collect { notice ->
                if (notice !is ConnectionNotice.SppStatus) return@collect
                val incompatible = notice.event.reason == SppStatusReason.INCOMPATIBLE_PEER
                val shown = localizedString(when {
                    notice.event.connected -> R.string.status_spp_connected
                    incompatible -> R.string.toast_spp_incompatible_peer
                    else -> R.string.status_spp_disconnected
                })
                Toast.makeText(activity, shown, if (incompatible) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** 純畫面更新；render 路徑不得觸發 connect/disconnect。 */
    private fun renderUI() {
        val state = switchState
        val hidSelectable = !state.ready && !state.busy
        hidModeButton.isEnabled = hidSelectable
        hidModeButton.alpha = if (hidSelectable) 1f else 0.55f
        val hidLabel = if (state.busy) {
            localizedString(
                if (state.phase == SppPhase.RETRYING) R.string.spp_switch_label_retrying
                else R.string.spp_switch_label_connecting
            )
        } else {
            current.shortName
        }
        hidModeButton.text = hidLabel
        hidModeButton.contentDescription = hidLabel
        hidModeButton.tooltipText = hidLabel
        sppToggle.contentDescription = when {
            state.ready -> localizedString(R.string.status_spp_connected)
            state.busy -> AppLocales.getString(activity.applicationContext,
                if (state.phase == SppPhase.RETRYING) R.string.spp_switch_retrying else R.string.spp_switch_connecting,
                preferredHid.shortName)
            state.phase == SppPhase.INCOMPATIBLE -> AppLocales.getString(activity.applicationContext, R.string.spp_switch_incompatible, preferredHid.shortName)
            state.phase == SppPhase.FAILED -> AppLocales.getString(activity.applicationContext, R.string.spp_switch_failed, preferredHid.shortName)
            else -> current.shortName
        }
        sppToggle.tooltipText = sppToggle.contentDescription
        suppressToggleCallback = true
        sppToggle.isChecked = state.ready
        suppressToggleCallback = false
    }
}
