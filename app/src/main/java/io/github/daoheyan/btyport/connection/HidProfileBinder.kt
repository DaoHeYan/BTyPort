package io.github.daoheyan.btyport.connection

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppQosSettings
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothProfile
import android.os.Handler
import android.util.Log
import io.github.daoheyan.btyport.AppLocales
import io.github.daoheyan.btyport.CrashMarker
import io.github.daoheyan.btyport.DescriptorCollection
import io.github.daoheyan.btyport.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 負責 HID profile 的綁定全套流程：
 *  - SDP / QoS 描述子
 *  - [BluetoothProfile.ServiceListener] 回調的實作（profile proxy 拿到 / 失去）
 *  - registerApp / unregisterApp 的平台邊界，HidRegistrationRecovery 統一補救狀態與期限
 *  - HID app 狀態旗標 [isHidAppRegistered]
 *
 * Service 退出目前使用完整清理，包含 unregisterApp / closeProfileProxy。
 * 一般換裝置使用有序 disconnect；完整退出只清理捕獲資源，避免碰到新 owner。
 */
@SuppressLint("MissingPermission")
internal class HidProfileBinder(
    private val controller: BluetoothController,
    private val mainHandler: Handler
) {

    // 每次 registerApp 捕獲模式；同一快照同時建立 SDP 與 callback，不能在回呼時讀設定：
    //   PTP 模式 → 精簡鍵盤（無 LED）+ 精密觸控板（取代滑鼠），247B。
    //             描述符裁剪保留既有裝置相容策略；較低 SDP 限制不是 Android API 通用上限。
    //             → PTP 開啟時觸控板手勢與實體鍵盤 raw 快捷鍵並存。
    //   一般模式 → keyboard+consumer+mouse combo
    private fun sdpRecord(ptp: Boolean): BluetoothHidDeviceAppSdpSettings {
        val descriptor =
            if (ptp) DescriptorCollection.KEYBOARD_PTP
            else DescriptorCollection.MOUSE_KEYBOARD_COMBO
        Log.d(TAG, "註冊 HID 描述符: ${descriptor.size} bytes (PTP=$ptp)")
        return BluetoothHidDeviceAppSdpSettings(
            "Android Remote",         // 修改為更通用的名稱
            "Bluetooth HID Remote",   // 描述也改為標準遙控器格式
            "Google",                 // 廠商改為通用名
            BluetoothHidDevice.SUBCLASS1_COMBO,
            descriptor,
        )
    }

    private val qosOut by lazy {
        BluetoothHidDeviceAppQosSettings(
            BluetoothHidDeviceAppQosSettings.SERVICE_BEST_EFFORT,
            800,    // Token Rate
            9,      // Token Bucket Size
            0,      // Peak Bandwidth
            5000,   // Latency (降低延遲至 5ms，對 Google TV 更有利)
            BluetoothHidDeviceAppQosSettings.MAX
        )
    }

    // HID callback executor：把所有 BluetoothHidDevice.Callback（onConnectionStateChanged /
    // onAppStatusChanged 等）分派到主執行緒。原本用 inline `{ it.run() }`，callback 會落在
    // binder thread，與 HidReconnectManager 全程走 mainHandler 的排程分屬兩條執行緒，是
    // hostDevice / hidProxy / pendingConnectAddress 等到處要 @Volatile 的根因。改用主執行緒
    // executor 後整個 BT 控制層單執行緒化——斷線/連線/重連的「做什麼」一字不改，只改「在哪條
    // 執行緒做」。重用既有 mainHandler（= Handler(Looper.getMainLooper())），免持 Context。
    private val callbackExecutor = java.util.concurrent.Executor { mainHandler.post(it) }
    private val registrationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var releaseTarget: BluetoothController.HidReleaseTarget? = null

    private val recovery: HidRegistrationRecovery = HidRegistrationRecovery(
        platform = object : HidRegistrationRecovery.Platform {
            override val radioReady: Boolean get() = controller.hidRadioReady
            override val hasProxy: Boolean get() = controller.hidProxy != null
            override val autoRecoveryEnabled: Boolean get() = controller.autoPairFlag
            override val needsPlatformRecovery: Boolean get() = CrashMarker.needsPlatformRecovery

            override fun invalidateCallbacks() = controller.invalidateHidCallbacks()

            // Every registration, including retries, crosses this one platform boundary.
            override fun registerApp(): Boolean {
                val hid = controller.hidProxy ?: return false
                releaseTarget = null
                val ptp = controller.touchpadPtpMode
                return try {
                    hid.registerApp(sdpRecord(ptp), null, qosOut, callbackExecutor,
                        controller.callbackForNewHidRegistration(ptp, hid))
                } catch (e: SecurityException) {
                    Log.w(TAG, "HID registerApp 權限失效: ${e.message}")
                    false
                }
            }

            override val hasConfirmedRelease: Boolean
                get() = releaseTarget?.let { it.hid === controller.hidProxy && it.observation.isConfirmed } == true

            override fun unregisterApp(onComplete: (Boolean) -> Unit) {
                val target = controller.captureHidRelease()
                releaseTarget = target
                if (target == null) { onComplete(false); return }
                registrationScope.launch(Dispatchers.IO) {
                    val confirmed = try {
                        val result = controller.requestHidRelease(target).await()
                        Log.i(TAG, "HID reregister release=$result")
                        target.observation.isConfirmed
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) { Log.e(TAG, "HID unregister observation failed", e); false }
                    mainHandler.post { onComplete(confirmed) }
                }
            }

            override fun closeProxy() {
                // Preserve the OEM rescue: close only after the first missing callback;
                // do not unregister the already stuck binding again.
                closeCapturedProxy(controller.hidProxy)
            }

            override fun closeProxyAfterUnregister() = closeCapturedProxy(releaseTarget?.hid)

            override fun requestProxy(): Boolean = controller.appContext?.let {
                controller.requestHidProfileProxy(it)
            } ?: false

            override fun onRegistered() {
                if (isDesiredDescriptorRegistered) controller.autoConnectIfPossible()
                else recovery.reregister()
            }
            override fun onFailure() {
                if (controller.hidProxy == null) controller.invalidateHidProfileRequest()
                Log.e(TAG, "HID 註冊／proxy 補救已達 ${HidRegistrationRecovery.MAX_FAILURES} 次上限")
                controller.appContext?.let { ctx ->
                    controller.fireProblem(AppLocales.getString(ctx, R.string.msg_bt_no_response))
                }
            }

            // One of the two write points of the registered descriptor (with [confirmedPtp]):
            // every isRegistered change, from any path, republishes BluetoothController.hardware.
            override fun onRegistrationChanged() = controller.publishHardware()

            override fun onRejected(command: String) {
                Log.w(TAG, "$command 未被平台接受，保持未就緒並使用有界補救")
            }
        },
        scope = registrationScope,
        effects = controller.effects,
        lock = controller.hidStateLock,
    )

    val isHidAppRegistered: Boolean get() = recovery.isRegistered

    private fun closeCapturedProxy(old: BluetoothHidDevice?) {
        if (old == null) return
        controller.detachHidProxy(old)
        try { controller.btAdapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, old) }
        catch (e: SecurityException) { Log.w(TAG, "舊 HID proxy close 權限失效: ${e.message}") }
    }

    // The other write point: a change of the confirmed mode republishes hardware, so no
    // binder entry has to remember a publishHardware call.
    @Volatile private var confirmedPtp: Boolean? = null
        set(value) {
            if (field == value) return
            field = value
            controller.publishHardware()
        }
    val registeredPtpMode: Boolean? get() = if (isHidAppRegistered) confirmedPtp else null
    val isDesiredDescriptorRegistered: Boolean
        get() = registeredPtpMode == controller.touchpadPtpMode

    /** Only a current registration callback may supply this registration's captured mode. */
    fun markRegistered(ptp: Boolean) {
        confirmedPtp = ptp
        recovery.markRegistered()
    }
    fun markUnregistered() {
        confirmedPtp = null
        recovery.markUnregistered()
    }
    fun cancelRegistrationRecovery() = recovery.cancel()

    fun handleServiceConnected(proxy: BluetoothHidDevice) {
        controller.attachHidProxy(proxy)
        if (CrashMarker.needsPlatformRecovery) {
            try {
                val ghosts = proxy.connectedDevices ?: emptyList()
                if (ghosts.isNotEmpty()) Log.w(TAG, "平台釋放未確認：軟清理 ${ghosts.size} 個殘留 HID 連線")
                ghosts.forEach { dev ->
                    try { proxy.disconnect(dev) }
                    catch (e: SecurityException) { Log.w(TAG, "舊 HID disconnect 權限失效: ${e.message}") }
                }
            } catch (e: SecurityException) {
                Log.w(TAG, "平台殘留連線查詢權限失效: ${e.message}")
            }
        }
        recovery.proxyConnected()
    }

    fun handleServiceDisconnected() {
        Log.w(TAG, "HID profile proxy 已斷開，重新取得 proxy")
        controller.onHidProfileServiceLost()
        recovery.proxyDisconnected()
    }

    fun handleAppStatusChanged(registered: Boolean, ptp: Boolean) {
        confirmedPtp = if (registered) ptp else null
        Log.d(TAG, "HID App 註冊結果: $registered (captured PTP=$ptp, desired=${controller.touchpadPtpMode})")
        recovery.appStatusChanged(registered)
    }

    /** A pending old-mode registration finishes first; its callback applies the latest intent. */
    fun ensureDesiredDescriptor() {
        if (isDesiredDescriptorRegistered) return
        if (isHidAppRegistered) reRegisterHidApp() else ensureRegistration()
    }

    /** Compatibility interval is retained; repeated requests only change the chosen descriptor. */
    fun reRegisterHidApp() {
        if (controller.hidProxy != null) recovery.reregister()
    }

    fun ensureRegistration() = recovery.ensureRegistration()

    private companion object {
        const val TAG = "BluetoothController"
    }
}
