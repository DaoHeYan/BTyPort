package io.github.daoheyan.btyport

import android.annotation.SuppressLint
import android.content.Context
import androidx.core.content.edit
import io.github.daoheyan.btyport.connection.BluetoothController

/**
 * 分開記錄 App 是否有序結束，以及平台資源是否確認釋放。
 * 正常退出但未收到平台完成證據是 ORDERLY / UNKNOWN，不冒充 crash，也不跳過平台恢復。
 */
object CrashMarker {
    private const val LEGACY_KEY = "last_clean_exit"
    private const val APP_SHUTDOWN_KEY = "app_shutdown_v2"
    private const val PLATFORM_RELEASE_KEY = "platform_release_v2"
    private val lock = Any()
    private val owners = ExitRecordOwner()

    @Volatile
    var wasDirtyRestart: Boolean = false
        private set

    @Volatile
    var needsPlatformRecovery: Boolean = false
        private set

    // UI 提示只描述上一輪 App 未有序結束；平台 UNKNOWN 的恢復判斷另用 needsPlatformRecovery。
    @Volatile
    private var dirtyToastShown: Boolean = false

    /**
     * 啟動時呼叫一次。保守移轉舊 Boolean，並持久化本輪尚未完成的狀態。
     */
    fun recordSessionStart(ctx: Context) {
        synchronized(lock) {
            val prefs = ctx.getSharedPreferences(BluetoothController.PREFS_NAME, Context.MODE_PRIVATE)
            val previous = ExitRecord.restore(
                prefs.getString(APP_SHUTDOWN_KEY, null),
                prefs.getString(PLATFORM_RELEASE_KEY, null),
                if (prefs.contains(LEGACY_KEY)) prefs.getBoolean(LEGACY_KEY, false) else null,
            )
            wasDirtyRestart = previous.appShutdown != ExitRecord.AppShutdown.ORDERLY
            needsPlatformRecovery = previous.platformRelease != ExitRecord.PlatformRelease.RELEASED
            dirtyToastShown = false
        }
    }

    /** Same-process reopening must not leave the previous orderly marker in place. */
    internal fun recordRunningSession(ctx: Context): Long = synchronized(lock) {
        val owner = owners.beginRunning()
        persist(ctx, ExitRecord.active)
        owner
    }

    internal fun isCurrentSession(owner: Long): Boolean = synchronized(lock) { owners.isCurrent(owner) }

    /**
     * 嘗試「認領」本 process 唯一一次的 dirty restart Toast 顯示權。
     * 第一個呼叫者拿到 true（並標記為已顯示），之後同 process 內所有呼叫者拿到 false。
     * 用來避免 back-press-then-reopen 之類保留 process 的場景重複顯示 Toast。
     */
    fun consumeDirtyToastSlot(): Boolean {
        if (!wasDirtyRestart) return false
        if (dirtyToastShown) return false
        dirtyToastShown = true
        return true
    }

    /**
     * App 已完成有序收尾；平台 UNKNOWN 仍由下次啟動的實際狀態與 watchdog 核對。
     */
    @SuppressLint("ApplySharedPref")
    internal fun markOrderlyShutdown(ctx: Context, owner: Long, platformReleased: Boolean) = synchronized(lock) {
        owners.finishOrderly(owner, platformReleased)?.let { record ->
            needsPlatformRecovery = record.platformRelease != ExitRecord.PlatformRelease.RELEASED
            persist(ctx, record)
        }
    }

    /** Invalidates late orderly completions before best-effort crash cleanup starts. */
    internal fun markInterrupted(ctx: Context) = synchronized(lock) {
        owners.interrupt()
        needsPlatformRecovery = true
        persist(ctx, ExitRecord.active)
    }

    @SuppressLint("ApplySharedPref")
    private fun persist(ctx: Context, record: ExitRecord) {
        try {
            ctx.getSharedPreferences(BluetoothController.PREFS_NAME, Context.MODE_PRIVATE)
                .edit(commit = true) {
                    putString(APP_SHUTDOWN_KEY, record.appShutdown.name)
                    putString(PLATFORM_RELEASE_KEY, record.platformRelease.name)
                    remove(LEGACY_KEY)
                }
        } catch (_: Throwable) {
            // Persistence failure must not prevent cleanup or forwarding the fatal exception.
        }
    }
}
