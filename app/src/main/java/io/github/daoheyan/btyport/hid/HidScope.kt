package io.github.daoheyan.btyport.hid

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex

/**
 * 鍵盤與指標各自的序列化資源 + process-scoped CoroutineScope。
 *
 * - [KeyboardDispatcher] / [PointerDispatcher] 各限制同時執行的區段為一個，沒有 thread affinity，
 *   也不保證跨 suspension 的命令 FIFO；完整命令順序由 HidInputSession 維持。
 * - 兩個 mutex 保護各通道跨 sender／suspension 的互斥，滑鼠 move 可用 tryLock 做丟棄式節流。
 * - [scope] 是 process-scope 的 CoroutineScope，搭配 SupervisorJob 讓單一子 coroutine
 *   失敗不會炸掉整個 scope。
 *
 * 為什麼不用 Activity 的 lifecycleScope？
 * - 過去 HID sender 都接 lifecycleScope，Activity 銷毀時連帶取消「正在 release 鍵」的
 *   coroutine——對端會看到 key-down 後沒有 key-up，遊戲 / 桌面把鍵當成持續按住。
 * - Activity rotate / 被殺後 lifecycleScope 為 cancelled 狀態，下次事件 launch 進去
 *   會被默默丟掉（SppMouseSink 的歷史 bug：游標凍結）。
 * - HidScope.scope 不隨 Activity 銷毀取消，但 caller Job、reset 與目的地失效仍能中止工作。
 *   tap／文字／click 的失敗收尾只嘗試放開仍有效的原 ticket，不改送替換主機。
 */
@OptIn(ExperimentalCoroutinesApi::class)
object HidScope {
    val KeyboardDispatcher = Dispatchers.IO.limitedParallelism(1)
    val PointerDispatcher = Dispatchers.IO.limitedParallelism(1)

    val KeyboardMutex = Mutex()
    val ConsumerMutex = Mutex()
    val PointerMutex = Mutex()

    val scope = CoroutineScope(SupervisorJob())
}
