package io.github.daoheyan.btyport.spp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * 專屬於 SPP 的 Coroutine Scope。
 * 不與 HidScope 共用，避免高頻觸控事件卡到 HID 鍵盤滑鼠。
 */
object SppScope {
    // BluetoothSocket 的 connect/read/write/close 都可能長時間阻塞。Dispatchers.IO
    // 會為阻塞工作彈性補充執行緒，避免固定池被 reader/writer 佔滿後連 timeout、close
    // 與 reconnect 都無法執行。SupervisorJob 仍讓單一 session 的錯誤不會殺掉整個 scope。
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
}
