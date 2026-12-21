package io.github.daoheyan.btyport.device

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import org.json.JSONException
import org.json.JSONArray
import org.json.JSONObject

data class SavedDevice(
    val name: String,
    val address: String,
)

/**
 * 已配對裝置歷史記錄（含使用者自訂名稱）。
 *
 * 記錄以有序 JSON 物件陣列保存，避免名稱與 MAC 靠字串分隔符切片。
 * 舊版資料只在首次遷移使用。最新格式與其備份同筆寫入，避免恢復已刪裝置。
 */
class DeviceHistoryRepository(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 取得全部記錄，最近成功連線的裝置在最前面。 */
    fun list(): List<SavedDevice> = synchronized(lock) {
        val encoded = prefs.getString(KEY_HISTORY_STRUCTURED, null)
        decodeHistory(encoded)?.let { records ->
            // Also upgrades installations that already have V3 but still retain legacy keys.
            if (prefs.getString(KEY_HISTORY_BACKUP, null) != encoded ||
                prefs.contains(KEY_HISTORY_ORDERED_V2) || prefs.contains(KEY_HISTORY)) {
                write(records)
            }
            return@synchronized records
        }
        decodeHistory(prefs.getString(KEY_HISTORY_BACKUP, null))?.let { records ->
            write(records)
            return@synchronized records
        }
        // Keep unreadable current data for diagnosis. Old formats are not an authoritative
        // backup after V3 exists: falling back could resurrect deleted devices or old names.
        if (prefs.contains(KEY_HISTORY_STRUCTURED) || prefs.contains(KEY_HISTORY_BACKUP)) {
            return@synchronized emptyList()
        }
        migrateHistory()
    }

    private fun decodeHistory(encoded: String?): List<SavedDevice>? {
        if (encoded == null) return null
        return try {
            val json = JSONArray(encoded)
            List(json.length()) { index ->
                val item = json.getJSONObject(index)
                SavedDevice(item.getString(FIELD_NAME), item.getString(FIELD_ADDRESS))
            }
        } catch (_: JSONException) {
            null
        }
    }

    /** 上次連線的裝置 MAC 位址。 */
    var lastConnectedMac: String?
        get() = synchronized(lock) { prefs.getString(KEY_LAST_MAC, null) }
        set(value) = synchronized(lock) { prefs.edit { putString(KEY_LAST_MAC, value) } }

    /** 記錄成功連線；同一 MAC 更新名稱並移到最前面。 */
    fun save(name: String, mac: String) = synchronized(lock) {
        val current = list().filterNot { it.address == mac }.toMutableList()
        current.add(0, SavedDevice(name.ifBlank { UNKNOWN_NAME }, mac))
        write(current)
    }

    /** 更新指定 MAC 的顯示名稱；找不到時補上一筆。 */
    fun rename(mac: String, newName: String) = synchronized(lock) {
        val current = list().toMutableList()
        val index = current.indexOfFirst { it.address == mac }
        val updated = SavedDevice(newName.ifBlank { UNKNOWN_NAME }, mac)
        if (index >= 0) current[index] = updated else current.add(updated)
        write(current)
    }

    /** 刪除指定 MAC 的記錄與裝置專屬設定。 */
    fun delete(mac: String) = synchronized(lock) {
        val current = list().filterNot { it.address == mac }
        val encoded = encodeHistory(current)
        val sppDisabled = prefs.getStringSet(KEY_SPP_DISABLED, emptySet())?.toMutableSet() ?: mutableSetOf()
        sppDisabled.remove(mac)
        val ptpEnabled = prefs.getStringSet(KEY_PTP_ENABLED, emptySet())?.toMutableSet() ?: mutableSetOf()
        ptpEnabled.remove(mac)
        val clearLastMac = prefs.getString(KEY_LAST_MAC, null) == mac
        prefs.edit {
            putString(KEY_HISTORY_STRUCTURED, encoded)
            putString(KEY_HISTORY_BACKUP, encoded)
            remove(KEY_HISTORY_ORDERED_V2)
            remove(KEY_HISTORY)
            if (clearLastMac) putString(KEY_LAST_MAC, null)
            putStringSet(KEY_SPP_DISABLED, sppDisabled)
            putStringSet(KEY_PTP_ENABLED, ptpEnabled)
        }
    }

    /** 取得 MAC 對應的自訂名稱；找不到時回 [defaultName] 或 [UNKNOWN_NAME]。 */
    fun customName(mac: String, defaultName: String?): String = synchronized(lock) {
        list().firstOrNull { it.address == mac }?.name ?: defaultName ?: UNKNOWN_NAME
    }

    /**
     * 該裝置是否啟用 SPP 副通道。預設 true——保留現況；使用者在裝置設定對話框
     * 取消勾選後才會把 MAC 記到 SPP_DISABLED 集合裡。
     *
     * 用「停用清單」而非「啟用清單」是因為大多數裝置（PC Helper）都支援 SPP，
     * 預設啟用比較自然，新增裝置時不用先勾起來；只有沒裝 Helper 的純 HID
     * 對端（電視盒 / 部分輸入設備）才需要明確標記停用以跳過自動 SPP 連線。
     */
    fun isSppEnabled(mac: String): Boolean = synchronized(lock) {
        val disabled = prefs.getStringSet(KEY_SPP_DISABLED, emptySet()) ?: emptySet()
        mac !in disabled
    }

    fun setSppEnabled(mac: String, enabled: Boolean) = synchronized(lock) {
        val disabled = prefs.getStringSet(KEY_SPP_DISABLED, emptySet())?.toMutableSet() ?: mutableSetOf()
        if (enabled) disabled.remove(mac) else disabled.add(mac)
        prefs.edit { putStringSet(KEY_SPP_DISABLED, disabled) }
    }

    /**
     * PTP（精密觸控板）模式是否對此裝置「有效」啟用。預設 **關**（一般滑鼠/鍵盤）；只有
     * 明確開啟的裝置才存進 enabled set。連線時據此決定 HID 註冊「鍵盤+PTP」還是一般 combo。
     *
     * **不變量（單一強制點）**：PTP ⊆ SPP——PTP 分流要靠 SPP 握手的 capability(touch bit)
     * 判斷走 PTP(Linux) 還是 SPP 接手觸控(Windows Helper)，SPP 關掉就無從分流。這條規則
     * 只在這裡 AND 一次，呼叫端一律拿「有效值」，不需要（也不應該）自己再判 SPP。
     */
    fun isPtpEnabled(mac: String): Boolean = synchronized(lock) {
        val enabled = prefs.getStringSet(KEY_PTP_ENABLED, emptySet()) ?: emptySet()
        mac in enabled && isSppEnabled(mac)
    }

    fun setPtpEnabled(mac: String, enabled: Boolean) = synchronized(lock) {
        val set = prefs.getStringSet(KEY_PTP_ENABLED, emptySet())?.toMutableSet() ?: mutableSetOf()
        if (enabled) set.add(mac) else set.remove(mac)
        prefs.edit { putStringSet(KEY_PTP_ENABLED, set) }
    }

    private fun migrateHistory(): List<SavedDevice> {
        val lastMac = lastConnectedMac
        val orderedV2 = prefs.getString(KEY_HISTORY_ORDERED_V2, null)?.let { encoded ->
            try {
                val json = JSONArray(encoded)
                List(json.length()) { index -> parseLegacyRecord(json.getString(index)) }
            } catch (_: JSONException) {
                null
            }
        }
        val source = orderedV2 ?: prefs.getStringSet(KEY_HISTORY, emptySet()).orEmpty()
            .map(::parseLegacyRecord)
            .sortedWith(
                compareByDescending<SavedDevice> { it.address == lastMac }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
                    .thenBy { it.address }
            )
        val migrated = source.distinctBy { it.address }
        write(migrated)
        return migrated
    }

    private fun encodeHistory(records: List<SavedDevice>): String {
        val json = JSONArray()
        records.forEach { device ->
            json.put(
                JSONObject()
                    .put(FIELD_NAME, device.name)
                    .put(FIELD_ADDRESS, device.address)
            )
        }
        return json.toString()
    }

    private fun write(records: List<SavedDevice>) {
        val encoded = encodeHistory(records)
        prefs.edit {
            // The backup is the latest accepted list, not the previous pre-delete revision.
            putString(KEY_HISTORY_STRUCTURED, encoded)
            putString(KEY_HISTORY_BACKUP, encoded)
            remove(KEY_HISTORY_ORDERED_V2)
            remove(KEY_HISTORY)
        }
    }

    private fun parseLegacyRecord(record: String): SavedDevice {
        return if ('\n' in record) {
            SavedDevice(record.substringBeforeLast('\n'), record.substringAfterLast('\n'))
        } else {
            SavedDevice(record.substringBeforeLast(" ("), record.substringAfterLast('(').substringBefore(')'))
        }
    }

    companion object {
        // Shared across all repository instances accessing PREFS_NAME in this process.
        private val lock = Any()
        private const val PREFS_NAME = "BT_RECORDS"
        private const val KEY_HISTORY = "HISTORY"
        private const val KEY_HISTORY_ORDERED_V2 = "HISTORY_ORDERED_V2"
        private const val KEY_HISTORY_STRUCTURED = "HISTORY_ORDERED_V3"
        private const val KEY_HISTORY_BACKUP = "HISTORY_ORDERED_V3_BACKUP"
        private const val KEY_LAST_MAC = "LAST_MAC"
        private const val KEY_SPP_DISABLED = "SPP_DISABLED"
        private const val KEY_PTP_ENABLED = "PTP_ENABLED"
        private const val FIELD_NAME = "name"
        private const val FIELD_ADDRESS = "address"
        const val UNKNOWN_NAME = "未知裝置"
    }
}
