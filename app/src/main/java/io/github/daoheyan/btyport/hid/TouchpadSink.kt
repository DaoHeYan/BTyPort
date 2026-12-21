package io.github.daoheyan.btyport.hid

import io.github.daoheyan.btyport.reports.PtpContact

/**
 * Precision Touchpad 輸出口的抽象（對應 [MouseSink]，但輸出的是多點觸控 frame 而非相對位移）。
 * 每次 [frame] 描述「這一刻」所有貼著的手指 + 按鈕狀態，由實作端打包成 PTP 報告送出。
 */
interface TouchpadSink {
    fun captureSession(): TouchpadSink = this
    fun isCurrent(): Boolean = true
    fun releaseSession() { frame(emptyList(), button = false) }
    fun frame(contacts: List<PtpContact>, button: Boolean)
}
