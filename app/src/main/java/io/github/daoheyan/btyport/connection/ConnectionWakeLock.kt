package io.github.daoheyan.btyport.connection

import android.annotation.SuppressLint
import android.content.Context
import android.os.PowerManager
import android.util.Log

/**
 * 連線 WakeLock：HID host 存在時持有，消失時釋放。
 *
 * 唯一入口是 [follow]，由 [BluetoothController] 在每次 link 換手後、離開
 * `hidReportSessionLock` 之後呼叫，所以任何清掉 host 的路徑都會自動釋放，不需逐一補 release。
 * WakeLock 是 Binder IPC，不能在 HID 鎖內做；這裡用自己的 monitor（leaf）序列化，
 * 並在 monitor 內才讀最新 host，所以多執行緒（例如閃退 worker 的 prepareForShutdown）
 * 交錯呼叫時，最後一個執行的呼叫一定以最新狀態收斂。
 *
 * 用 `contextProvider` 取代直接傳 Context，讓 [BluetoothController.init] 之前
 * （appContext 仍是 null）的呼叫安全 no-op。
 */
internal class ConnectionWakeLock(private val contextProvider: () -> Context?) {

    private var wakeLock: PowerManager.WakeLock? = null

    /** The last decision of [follow]; tests observe it without a PowerManager. */
    @Volatile var wantsHeld = false
        private set

    /** Holds the lock exactly while [connected] reports a host; reads it under this monitor. */
    @Synchronized
    fun follow(connected: () -> Boolean) {
        wantsHeld = connected()
        if (wantsHeld) acquire() else release()
    }

    // 故意不傳 timeout：HID 是「整段連線期間都要持有」的工作，timeout 到期自動釋放會
    // 讓裝置進 doze，按鍵 / 滑鼠延遲飆升。
    @SuppressLint("WakelockTimeout")
    private fun acquire() {
        if (wakeLock?.isHeld == true) return
        val ctx = contextProvider() ?: return
        val powerManager = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "BTyPort:BluetoothConnection"
        ).apply {
            setReferenceCounted(false)
            acquire()
        }
        Log.d(TAG, "已取得連線 WakeLock")
    }

    private fun release() {
        wakeLock?.let {
            if (it.isHeld) {
                it.release()
                Log.d(TAG, "已釋放連線 WakeLock")
            }
        }
        wakeLock = null
    }

    private companion object {
        const val TAG = "BluetoothController"
    }
}
