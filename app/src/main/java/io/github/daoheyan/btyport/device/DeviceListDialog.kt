package io.github.daoheyan.btyport.device

import android.app.Activity
import android.app.AlertDialog
import android.graphics.drawable.ColorDrawable
import android.text.InputFilter
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListPopupWindow
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.daoheyan.btyport.R

/**
 * 已配對裝置選擇與管理對話框。
 *
 * UI 邏輯獨立於 MainActivity；callback 把使用者意圖回傳，
 * 讓 Activity 自己決定如何連線。
 */
object DeviceListDialog {

    private var activeEditDialog: androidx.appcompat.app.AlertDialog? = null

    fun dismissEditDialog() {
        val dialog = activeEditDialog
        activeEditDialog = null
        try {
            dialog?.takeIf { it.isShowing }?.dismiss()
        } catch (_: IllegalArgumentException) {
            // Window already removed with Activity.
        }
    }

    private sealed class ListEntry(val label: String) {
        class Device(val device: SavedDevice) : ListEntry(device.name)
        class AddNewAction(label: String) : ListEntry(label)
    }

    /**
     * 顯示已配對裝置 popup。
     *
     * @param onSelectMac 使用者點選裝置 → 回傳 MAC
     * @param onAddNew 使用者點「新增/管理裝置」
     */
    fun showList(
        activity: Activity,
        anchor: View,
        repo: DeviceHistoryRepository,
        onSelectMac: (String) -> Unit,
        onAddNew: () -> Unit,
        onRecordUpdated: ((SavedDevice) -> Unit)? = null,
        onRecordDeleted: ((SavedDevice) -> Unit)? = null,
    ): ListPopupWindow? {
        if (activity.isFinishing || activity.isDestroyed) return null
        val items = repo.list().mapTo(mutableListOf<ListEntry>()) { ListEntry.Device(it) }
            .apply { add(ListEntry.AddNewAction(activity.getString(R.string.action_add_manage_device))) }
        val adapter = object : ArrayAdapter<ListEntry>(activity, io.github.daoheyan.btyport.R.layout.item_device_popup, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent) as TextView
                view.text = getItem(position)?.label ?: ""
                return view
            }
        }
        val promptView = TextView(activity).apply {
            text = activity.getString(R.string.device_list_long_press_hint)
            textSize = 12f
            val dp = resources.displayMetrics.density
            val padH = (12 * dp).toInt()
            // 上下不對稱：上方留多一點不要貼著 popup 邊緣，下方夠跟第一個項目隔開即可。
            setPadding(padH, (10 * dp).toInt(), padH, (4 * dp).toInt())
            setTextColor(ContextCompat.getColor(activity, R.color.ui_text_tertiary))
            gravity = android.view.Gravity.CENTER
        }
        val popup = ListPopupWindow(activity).apply {
            this.anchorView = anchor
            setAdapter(adapter)
            setBackgroundDrawable(ContextCompat.getDrawable(activity, io.github.daoheyan.btyport.R.drawable.bg_surface_panel))
            setPromptView(promptView)
            setPromptPosition(ListPopupWindow.POSITION_PROMPT_ABOVE)
            // popup 寬度鎖跟 anchor 一樣寬，避免長裝置名（特別是某些語言寬字）把 popup 撐到全螢幕。
            // anchor 在 popup show() 前必須已 layout，否則 width=0；MainActivity 用 binding 拿
            // anchor 視圖時 onCreate 結束前 layout pass 還沒跑，但 popup 是使用者點按後才開,
            // 此時 anchor 早就有實際尺寸。
            width = anchor.width.takeIf { it > 0 } ?: ListPopupWindow.WRAP_CONTENT
        }

        popup.setOnItemClickListener { _, _, position, _ ->
            val item = items[position]
            popup.dismiss()
            when (item) {
                is ListEntry.AddNewAction -> onAddNew()
                is ListEntry.Device -> onSelectMac(item.device.address)
            }
        }

        popup.show()

        // 用主題 accent 色畫項目間分隔線。listView 在 show() 後才會存在,
        // dividerHeight 與 dp 比例對齊（1dp 細線）。
        popup.listView?.let { lv ->
            val accent = androidx.core.content.ContextCompat.getColor(activity, io.github.daoheyan.btyport.R.color.ui_accent)
            lv.divider = ColorDrawable(accent)
            lv.dividerHeight = (1 * activity.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        }

        popup.listView?.setOnItemLongClickListener { _, _, position, _ ->
            val item = items[position]
            if (item is ListEntry.Device) {
                popup.dismiss()
                showEditDelete(
                    activity, repo, item.device,
                    onUpdated = { updated -> onRecordUpdated?.invoke(updated) },
                    onDeleted = { onRecordDeleted?.invoke(item.device) },
                )
            }
            true
        }
        
        return popup
    }

    /**
     * 顯示編輯/刪除單一裝置的對話框。
     *
     * @param onUpdated 名稱變更後回傳型別化裝置，讓 Activity 更新 UI（例如狀態列）
     * @param onDeleted 刪除後回呼
     */
    fun showEditDelete(
        activity: Activity,
        repo: DeviceHistoryRepository,
        device: SavedDevice,
        onUpdated: ((SavedDevice) -> Unit)? = null,
        onDeleted: (() -> Unit)? = null,
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        dismissEditDialog()
        val mac = device.address
        val oldName = device.name
        val dp = activity.resources.displayMetrics.density
        val sidePad = (24 * dp).toInt()
        val gapPad = (16 * dp).toInt()

        val input = EditText(activity).apply {
            setText(oldName)
            setSelection(oldName.length)
            hint = activity.getString(R.string.device_name_hint)
            // 裝置名只允許單行：避免 enter 換行造成 popup 顯示亂掉。
            isSingleLine = true
            // 硬上限 64 字：純防呆，不讓使用者貼整段歌詞把 prefs 撐爆;
            // 顯示寬度由 popup 端 ellipsis 處理，不在輸入層強制。
            filters = arrayOf<InputFilter>(InputFilter.LengthFilter(64))
            // 用系統的 underline EditText 預設樣式：背景不要清掉，讓底線出來呼應主題色。
        }

        val descIndent = (32 * dp).toInt()
        fun makeOptionSubtitle(textRes: Int) = TextView(activity).apply {
            setText(textRes)
            textSize = 12f
            setTextColor(ContextCompat.getColor(activity, R.color.ui_text_tertiary))
            setPadding(descIndent, 0, 0, 0)
        }

        // 沒裝 SPP Helper 的純 HID 對端（電視盒 / 純 HID 鍵鼠）取消勾選後,
        // 連線時跳過自動 SPP 嘗試，免得 8s timeout 拖慢使用體驗。
        // MaterialCheckBox 比 MaterialSwitch 小一半，跟單行文字高度匹配。
        // 不另外加 setPadding——CheckBox 內部已有適當的觸控區與 drawablePadding,
        // 直接讓 box 對齊 container 左緣即可（與 EditText 同一條垂直線）。
        val sppCheck = MaterialCheckBox(activity).apply {
            setText(R.string.dlg_device_enable_spp)
            isChecked = repo.isSppEnabled(mac)
        }
        val sppSubtitle = makeOptionSubtitle(R.string.dlg_device_enable_spp_desc)

        // PTP（精密觸控板）模式：開啟後此裝置改用「鍵盤 + 精密觸控板」HID 描述符，觸控板區
        // 變成真實多指觸控板（取代滑鼠，pinch/兩指捲動交給對端原生處理）。切換需在對端重新配對。
        // PTP 是 SPP 的下級開關：要靠 SPP 握手的 capability(touch bit) 才能判斷該走 PTP(Linux)
        // 還是讓 SPP 接手觸控(Windows Helper)。沒開 SPP 就拿不到這個訊號，PTP 也無從分流，故 gate
        // 在 SPP 之下——SPP 取消勾選時 PTP 一併 disable 並取消勾選。
        val ptpCheck = MaterialCheckBox(activity).apply {
            setText(R.string.dlg_device_enable_ptp)
            // isPtpEnabled 已是含「PTP ⊆ SPP」不變量的有效值，不需再 AND sppCheck
            isChecked = repo.isPtpEnabled(mac)
            isEnabled = sppCheck.isChecked
        }
        val ptpSubtitle = makeOptionSubtitle(R.string.dlg_device_enable_ptp_desc).apply {
            alpha = if (sppCheck.isChecked) 1f else 0.45f
        }
        sppCheck.setOnCheckedChangeListener { _, checked ->
            ptpCheck.isEnabled = checked
            ptpSubtitle.alpha = if (checked) 1f else 0.45f
            if (!checked) ptpCheck.isChecked = false
        }

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(sidePad, gapPad / 2, sidePad, 0)
            addView(input)
            addView(sppCheck, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = gapPad / 2 })
            addView(sppSubtitle, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
            addView(ptpCheck, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = gapPad / 2 })
            addView(ptpSubtitle, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
        }

        // MaterialAlertDialogBuilder 跟主題色綁定（colorPrimary = ui_accent），按鈕跟標題
        // 都會自動配色，跟原本 AlertDialog 走系統色不一樣。
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.dlg_edit_delete_title)
            .setMessage("MAC: $mac")
            .setView(container)
            .setPositiveButton(R.string.action_save) { _, _ ->
                // 「PTP ⊆ SPP」由 repo.isPtpEnabled 統一強制，這裡存原始勾選即可
                // （UI 已在 SPP 取消時連動取消 PTP 勾選）。變更偵測比較「有效值」，
                // 必須在寫入前先取舊值。
                val sppWasEnabled = repo.isSppEnabled(mac)
                val ptpWasEnabled = repo.isPtpEnabled(mac)
                repo.setSppEnabled(mac, sppCheck.isChecked)
                repo.setPtpEnabled(mac, ptpCheck.isChecked)
                val sppChanged = repo.isSppEnabled(mac) != sppWasEnabled
                val ptpChanged = repo.isPtpEnabled(mac) != ptpWasEnabled
                if (ptpChanged) {
                    android.widget.Toast.makeText(
                        activity,
                        R.string.toast_ptp_changed,
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                }
                val newName = input.text.toString().trim()
                val nameChanged = newName.isNotEmpty() && newName != oldName
                if (nameChanged) {
                    repo.rename(mac, newName)
                }
                if (nameChanged || sppChanged || ptpChanged) {
                    onUpdated?.invoke(SavedDevice(if (nameChanged) newName else oldName, mac))
                }
            }
            .setNeutralButton(R.string.action_delete) { _, _ ->
                repo.delete(mac)
                onDeleted?.invoke()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .create()

        dialog.setOnDismissListener {
            if (activeEditDialog === dialog) activeEditDialog = null
        }
        activeEditDialog = dialog
        dialog.show()

        // Neutral button 預設拿 colorPrimary（藍），刪除是破壞性動作，染成 ui_danger。
        // 必須在 show() 之後拿，dialog 還沒 inflate 之前 getButton 回 null。
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(
            ContextCompat.getColor(activity, R.color.ui_danger)
        )
    }
}
