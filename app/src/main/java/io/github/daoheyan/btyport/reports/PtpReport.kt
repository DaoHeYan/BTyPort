package io.github.daoheyan.btyport.reports

import io.github.daoheyan.btyport.DescriptorCollection

/** 一根手指的 PTP 狀態。x∈0..PTP_LOGICAL_MAX_X、y∈0..PTP_LOGICAL_MAX_Y、tip=是否貼著。 */
data class PtpContact(val id: Int, val x: Int, val y: Int, val tip: Boolean)

/**
 * Precision Touchpad（Report ID 4）報告 builder。版面與 [DescriptorCollection] 對齊：
 *  - 每 contact 6 bytes：byte0 = Tip(bit0)|Confidence(bit1)，byte1 = Contact Id，byte2..5 = X/Y(16-bit LE)
 *  - footer 2 bytes：Contact Count、Button(bit0)
 *
 * Scan Time 已移除（描述符縮短以壓進 Android SDP 上限）；libinput 改用封包到達時間估手勢速度。
 * 非執行緒安全，呼叫端需自行序列化（見 HidTouchpadSender）。
 */
class PtpReport {
    val bytes = ByteArray(DescriptorCollection.PTP_REPORT_LEN)

    /** 以目前 contacts 重建報告。多餘的 slot 清零；contacts 超過上限的部分忽略。 */
    fun set(contacts: List<PtpContact>, button: Boolean) {
        bytes.fill(0)
        val n = minOf(contacts.size, DescriptorCollection.PTP_CONTACT_COUNT)
        var o = 0
        for (i in 0 until DescriptorCollection.PTP_CONTACT_COUNT) {
            if (i < n) {
                val c = contacts[i]
                // bit0 Tip、bit1 Confidence。抬起的 contact 仍 confident（0x02），按下 0x03。
                bytes[o] = (if (c.tip) 0x03 else 0x02).toByte()
                bytes[o + 1] = c.id.coerceIn(0, 127).toByte()
                val x = c.x.coerceIn(0, DescriptorCollection.PTP_LOGICAL_MAX_X)
                val y = c.y.coerceIn(0, DescriptorCollection.PTP_LOGICAL_MAX_Y)
                bytes[o + 2] = (x and 0xFF).toByte()
                bytes[o + 3] = ((x shr 8) and 0xFF).toByte()
                bytes[o + 4] = (y and 0xFF).toByte()
                bytes[o + 5] = ((y shr 8) and 0xFF).toByte()
            }
            o += 6
        }
        bytes[o] = n.toByte()                    // Contact Count
        bytes[o + 1] = if (button) 0x01 else 0x00
    }
}
