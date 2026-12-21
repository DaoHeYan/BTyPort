package io.github.daoheyan.btyport.ui

import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.daoheyan.btyport.BluetoothRuntime
import io.github.daoheyan.btyport.R
import io.github.daoheyan.btyport.connection.BtServiceBinding

/**
 * 攔 back-press 改成顯示退出確認對話框；確認後把 HID/SPP 全部斷乾淨並停掉前台 Service。
 *
 * 必要的清理留在 [performFullExit]：否則 finish() 後 Service 仍存活，PC 端會看到 HID
 * 還連著、SPP 等心跳逾時才掉。Service 統一執行 SPP 關閉，再對捕獲的 HID 資源
 * disconnect / unregisterApp / closeProfileProxy；UI 只提交退出請求。
 */
class ExitController(
    private val activity: AppCompatActivity,
    private val serviceBinding: BtServiceBinding,
    private val sendAllKeysUp: () -> Unit,
) {
    private var dialog: AlertDialog? = null

    fun install() {
        activity.onBackPressedDispatcher.addCallback(activity, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = showConfirm()
        })
    }

    private fun showConfirm() {
        if (dialog?.isShowing == true) return
        dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.dlg_exit_title)
            .setMessage(R.string.dlg_exit_msg)
            .setPositiveButton(R.string.action_exit) { _, _ -> performFullExit() }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun performFullExit() {
        sendAllKeysUp()
        // SPP 比 HID 早關（RFCOMM 釋放後 ACL 才放得掉，否則系統頁卡「正在中斷連線」)。
        // Service 收到請求後走完整清理；API 接受不代表平台已確認釋放。
        val commands = serviceBinding.commands
        if (commands != null) {
            commands.shutdownConnection()
        } else {
            BluetoothRuntime.beginShutdown(activity.applicationContext)
        }

        // 讓 UI 立即消失；Service 等實際清理完成後自行 stopSelf，逾時不放行重啟。
        activity.finishAffinity()
    }

    fun dispose() {
        dialog?.dismiss()
        dialog = null
    }
}
