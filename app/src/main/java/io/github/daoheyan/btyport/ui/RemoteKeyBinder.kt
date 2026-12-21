package io.github.daoheyan.btyport.ui

import android.view.View
import io.github.daoheyan.btyport.R
import io.github.daoheyan.btyport.hid.HidConsumerSender
import io.github.daoheyan.btyport.hid.HidKeyboardSender

/** Remote button configuration; routing and held-key ownership remain in KeyButtonBinder. */
object RemoteKeyBinder {
    fun bind(
        root: View,
        keyboard: HidKeyboardSender,
        consumer: HidConsumerSender,
        isPtp: () -> Boolean,
        sendMedia: (String) -> Boolean,
        resetInputContext: () -> Unit,
        captureMedia: (String) -> (() -> Boolean)? = { null },
    ) {
        // 遙控鍵 mode-aware：PTP 模式無 Consumer collection → 改送鍵盤鍵（Linux 桌面近似對映）。
        // 一般（combo）模式仍走 Consumer（跨 OS、TV 適用）。kbdKey/kbdMod 見 KeyButtonBinder.bindRemoteKey。
        val cr = io.github.daoheyan.btyport.reports.ConsumerReport
        // 音量／媒體路由由同一 InputRoutes 快照選擇，與指標路由分開表達。
        // Helper 以 WELCOME bit 8 宣告 media control。
        // 送失敗（SPP 沒連等）回 false 走原 descriptor 的 HID 路徑。
        // Power/Home/Back 不帶 sppKey（走預設）：其鍵盤對映（Win+L / Win / Esc）在 Windows 本就有效。
        fun bindRemote(viewId: Int, kbdKey: Byte, kbdMod: Byte, consumerCode: Int,
                       sppKey: String? = null, invalidatesInput: Boolean = false) =
            io.github.daoheyan.btyport.keys.KeyButtonBinder.bindRemoteKey(
                view = root.findViewById(viewId),
                kbdKey = kbdKey,
                kbdMod = kbdMod,
                consumerCode = consumerCode,
                keyboard = keyboard,
                consumer = consumer,
                isPtp = isPtp,
                sppKey = sppKey,
                sppSend = sendMedia,
                onPress = { if (invalidatesInput) resetInputContext() },
                ordered = invalidatesInput,
                captureSppSend = captureMedia,
            )
        // Power → Super+L（鎖定螢幕）
        bindRemote(R.id.btnTvPower, 0x0F.toByte(), 0x08.toByte(), cr.POWER, invalidatesInput = true)
        // Home → Super（GNOME 活動概覽/啟動器）
        bindRemote(R.id.btnTvHome, 0x00.toByte(), 0x08.toByte(), cr.HOME, invalidatesInput = true)
        // Back → Esc
        bindRemote(R.id.btnTvBack, 0x29.toByte(), 0x00.toByte(), cr.BACK, invalidatesInput = true)
        // Play/Pause → Space（影片播放器通用；文字框會打空白）
        bindRemote(
            R.id.btnTvPlayPause,
            0x2C.toByte(),
            0x00.toByte(),
            cr.PLAY_PAUSE,
            sppKey = "play_pause",
            invalidatesInput = true,
        )
        // Vol+/Vol- → 鍵盤頁音量 0x80/0x81
        bindRemote(R.id.btnTvVolUp, 0x80.toByte(), 0x00.toByte(), cr.VOLUME_UP, sppKey = "volume_up")
        bindRemote(R.id.btnTvVolDown, 0x81.toByte(), 0x00.toByte(), cr.VOLUME_DOWN, sppKey = "volume_down")

    }
}
