package io.github.daoheyan.btyport.hid

import io.github.daoheyan.btyport.connection.BtServiceBinding
import io.github.daoheyan.btyport.connection.InputDestination

/**
 * HID 報文寫入口的抽象：sender 不再直接 reach `BluetoothController.hidProxy`,
 * 全部透過這個介面把 report bytes 丟出去。
 *
 * 目前唯一實作是 [ConnectionHidReportSink]。回傳值只代表平台是否接受這份報告，
 * 不代表主機上的目標程式已處理輸入。未連線或目的地失效時回 false。
 */
interface HidReportSink {
    fun send(reportId: Int, data: ByteArray): Boolean
    /** Also validates queued commands that use SPP without writing a HID report. */
    fun isCurrent(): Boolean = true
    /** Bind a queued keyboard operation to its original destination. */
    fun captureSession(): HidReportSink = this
}

/** Sends directly through the endpoint provided by the current binding. */
class ConnectionHidReportSink(private val binding: BtServiceBinding) : HidReportSink {
    override fun captureSession(): HidReportSink {
        val destination = InputDestination.capture(binding)
        return object : HidReportSink {
            override fun isCurrent(): Boolean = destination?.isCurrent() == true
            override fun send(reportId: Int, data: ByteArray): Boolean =
                destination?.sendHidReport(reportId, data) == true
        }
    }
    override fun send(reportId: Int, data: ByteArray): Boolean = binding.commands?.sendHidReport(reportId, data) == true
}
