package io.github.daoheyan.btyport.connection

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * 系統層級藍牙廣播的入口：
 *  - [BluetoothDevice.ACTION_ACL_CONNECTED]：使用者從手機系統「藍牙設定」連線時,
 *    HID profile 的 onConnectionStateChanged 不會觸發，靠 ACL 廣播當 fallback。
 *  - [BluetoothAdapter.ACTION_STATE_CHANGED]：藍牙整個關掉/開啟時，proxy 失效要重抓。
 *
 * 只負責 Intent 的解碼與分派；判斷「這條 ACL 是不是我要的目標」、「藍牙關掉時要清哪些
 * state」等 domain logic 都丟回 [Callback]，由 [BluetoothController] 持有完整 state 的
 * 那邊統一處理。
 */
@SuppressLint("MissingPermission")
internal class BtSystemBroadcasts(
    private val context: Context,
    private val callback: Callback
) {

    interface Callback {
        fun onSystemAclConnected(device: BluetoothDevice)
        fun onBluetoothTurningOff() {}
        fun onBluetoothTurnedOff()
        fun onBluetoothTurnedOn()
    }

    private var aclReceiver: BroadcastReceiver? = null
    private var btStateReceiver: BroadcastReceiver? = null

    /** 內部 null guard，重複呼叫安全。與 [unregister] 互斥：緊急關閉可能在背景執行緒呼叫。 */
    @Synchronized
    fun register() {
        registerAcl()
        registerBtState()
    }

    /** 即使 unregisterReceiver 失敗也把參考清掉，否則 [register] 看到 != null 會直接 return。 */
    @Synchronized
    fun unregister() {
        val acl = aclReceiver
        aclReceiver = null
        if (acl != null) {
            try { context.unregisterReceiver(acl) }
            catch (e: IllegalArgumentException) { Log.w("BtSystemBroadcasts", "ACL receiver 已移除: ${e.message}") }
        }
        val btState = btStateReceiver
        btStateReceiver = null
        if (btState != null) {
            try { context.unregisterReceiver(btState) }
            catch (e: IllegalArgumentException) { Log.w("BtSystemBroadcasts", "Bluetooth receiver 已移除: ${e.message}") }
        }
    }

    private fun registerAcl() {
        if (aclReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
                val device: BluetoothDevice = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE) ?: return
                val bonded = try {
                    device.bondState == BluetoothDevice.BOND_BONDED
                } catch (e: SecurityException) {
                    Log.w("BtSystemBroadcasts", "讀取裝置配對狀態權限失效: ${e.message}")
                    return
                }
                if (!bonded) return
                callback.onSystemAclConnected(device)
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(BluetoothDevice.ACTION_ACL_CONNECTED),
            ContextCompat.RECEIVER_EXPORTED,
        )
        aclReceiver = receiver
    }

    private fun registerBtState() {
        if (btStateReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                when (state) {
                    BluetoothAdapter.STATE_TURNING_OFF -> callback.onBluetoothTurningOff()
                    BluetoothAdapter.STATE_OFF -> callback.onBluetoothTurnedOff()
                    BluetoothAdapter.STATE_ON -> callback.onBluetoothTurnedOn()
                }
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED,
        )
        btStateReceiver = receiver
    }
}
