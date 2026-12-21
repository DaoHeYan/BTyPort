package io.github.daoheyan.btyport

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import androidx.core.app.NotificationCompat
import io.github.daoheyan.btyport.connection.ConnectionCommands
import io.github.daoheyan.btyport.connection.ConnectionStatus
import io.github.daoheyan.btyport.state.ConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Thin Android Foreground Service shell hosting notification updates and the idle timeout while
 * [BluetoothRuntime] owns process-wide connection lifecycle and shutdown sequencing.
 */
class BluetoothService : Service(), BluetoothRuntime.ServiceHost {

    private val notificationManager by lazy { getSystemService(NotificationManager::class.java) }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val subscriptions = mutableListOf<AutoCloseable>()
    private var foregroundStarted = false
    private var lastRenderedNotificationText: String? = null
    @Volatile private var destroyed = false
    @Volatile override var stoppedByRuntime: Boolean = false
        private set

    private fun isRunning(): Boolean = BluetoothRuntime.isRunning()

    inner class LocalBinder : Binder() {
        val commands: ConnectionCommands get() = BluetoothRuntime.commands
    }
    private val binder = LocalBinder()

    override fun onBind(intent: Intent?): IBinder = binder

    private val idleHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val idleRunnable: Runnable = object : Runnable {
        override fun run() {
            // A preference change can race a callback already removed from the queue.
            if (!idleScheduler.canExpire()) return
            if (BTyPortApp.isForeground) {
                // 如果 APP 還在前台，代表使用者可能只是在看螢幕，不要斷線，重新計時
                resetIdleTimer()
                return
            }
            // 走到這條代表「真的要斷」。先把自己從 queue 清掉，
            // 避免清理路徑 race 上 resetIdleTimer 又把自己 post 回來重入。
            idleHandler.removeCallbacks(this)

            android.util.Log.w("BluetoothService", "已達閒置時間上限，準備自動斷線與清理")
            BluetoothRuntime.beginShutdown(applicationContext)
        }
    }
    private val idleScheduler = IdleTimeoutScheduler(
        handler = idleHandler,
        idleRunnable = idleRunnable,
        isRunning = ::isRunning,
        keepConnection = { KeepConnectionPreferences.isEnabled(this) },
    )

    private fun resetIdleTimer() {
        if (destroyed) return
        idleScheduler.reset()
    }

    override fun onInputActivity() = resetIdleTimer()

    override fun onRunningRequested(showForeground: Boolean): Boolean {
        if (destroyed || !hasBluetoothConnectPermission()) return false
        stoppedByRuntime = false
        if (showForeground) {
            if (!startForegroundServiceNotification()) return false
            // Idle timeout calls stopSelf() while Activities may still be bound. Re-issue a
            // started command on resume so a later unbind() (e.g. locale/theme recreation)
            // does not tear down the active connection.
            try {
                startForegroundService(Intent(this, BluetoothService::class.java).setAction(ACTION_KEEP_STARTED))
            } catch (e: IllegalStateException) {
                android.util.Log.w("BluetoothService", "恢復前景服務啟動狀態失敗: ${e.message}")
            } catch (e: SecurityException) {
                android.util.Log.w("BluetoothService", "恢復前景服務權限失效: ${e.message}")
            }
        }
        return true
    }

    override fun onRunningInitialized() {
        if (!destroyed) resetIdleTimer()
    }

    override fun onShutdownStarted() {
        idleHandler.removeCallbacks(idleRunnable)
    }

    override fun onShutdownCompleted() {
        if (destroyed) return
        stoppedByRuntime = true
        foregroundStarted = false
        lastRenderedNotificationText = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        subscriptions += KeepConnectionPreferences.registerListener(this, ::resetIdleTimer)
        // 不在 onCreate 直接 startForeground：bindService 也會觸發 onCreate，
        // 在 targetSdk 36 / Android 14+ 上沒 BLUETOOTH_CONNECT 等 prerequisite 直接
        // 轉前台 (type=connectedDevice) 會丟 ForegroundServiceStartNotAllowedException。
        // 改成等 startForegroundService → onStartCommand 才轉前台，那條 path 由
        // MainActivity 在 hasPermissions() 通過後才觸發。
        subscribeForNotificationUpdates()
        BluetoothRuntime.attach(this, applicationContext)
        // 沒權限時不要 init，避免後續 getProfileProxy / registerReceiver 拋 SecurityException
        // MainActivity 拿到權限後會在 onRequestPermissionsResult 重新 init
        if (hasBluetoothConnectPermission()) {
            // ConnectionStatus.state is projected from BluetoothController.hardware; a host that
            // survived in this process is already reflected without a reconcile step.
            BluetoothRuntime.requestRunning(applicationContext)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            android.util.Log.w("BluetoothService", "onStartCommand 收到空 intent，略過重啟")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // 走到這條路徑代表呼叫端 (MainActivity) 已用 hasPermissions() 確認權限後才送
        // startForegroundService。多一道內部 guard 是防呼叫端忘記檢查或權限被撤銷的 race。
        return when (
            resolveStartCommand(
                action = intent.action,
                hasPermission = hasBluetoothConnectPermission(),
                isAcceptingCommands = BluetoothRuntime.lifecycle.isAcceptingCommands(),
                isClosing = BluetoothRuntime.lifecycle.isClosing(),
            )
        ) {
            StartCommandDecision.START_RUNTIME -> {
                stoppedByRuntime = false
                BluetoothRuntime.attach(this, applicationContext)
                if (!startForegroundServiceNotification()) {
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                BluetoothRuntime.requestRunning(applicationContext)
                START_NOT_STICKY
            }
            StartCommandDecision.KEEP_STARTED -> {
                stoppedByRuntime = false
                BluetoothRuntime.attach(this, applicationContext)
                if (!startForegroundServiceNotification()) {
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                START_NOT_STICKY
            }
            StartCommandDecision.KEEP_DURING_SHUTDOWN -> {
                startForegroundServiceNotification()
                START_NOT_STICKY
            }
            StartCommandDecision.STOP_STALE_KEEP -> {
                // Satisfy the startForegroundService() contract before stopping a stale intent.
                startForegroundServiceNotification()
                foregroundStarted = false
                lastRenderedNotificationText = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
                START_NOT_STICKY
            }
            StartCommandDecision.STOP_MISSING_PERMISSION -> {
                // 權限已撤銷：不能 startForeground (會 crash),
                // 也不能不 startForeground (5 秒後 ForegroundServiceDidNotStartInTimeException)。
                // 唯一安全動作是 stopSelf + NOT_STICKY，等 MainActivity 拿回權限後再重啟。
                android.util.Log.w("BluetoothService", "onStartCommand 進入時無 BLUETOOTH_CONNECT 權限，stopSelf")
                stopSelf(startId)
                START_NOT_STICKY
            }
        }
    }

    private fun hasBluetoothConnectPermission(): Boolean =
        BluetoothPermissions.hasConnectPermission(this)

    /** Observes [ConnectionStatus.state] so notifications reflect the same state as the UI. */
    private fun subscribeForNotificationUpdates() {
        // 通知文字走 AppLocales：API < 33 時 Service 的 resources 不跟 per-app 語言走。
        serviceScope.launch {
            ConnectionStatus.state.collect { state ->
                if (!foregroundStarted) return@collect
                val text = notificationTextFor(state)
                if (text != lastRenderedNotificationText) {
                    lastRenderedNotificationText = text
                    updateNotification(text)
                }
            }
        }
    }

    private fun notificationTextFor(state: ConnectionState): String = when (state) {
        is ConnectionState.Connected -> AppLocales.getString(this, R.string.notif_connected, state.displayName)
        is ConnectionState.Failed -> AppLocales.getString(this, R.string.notif_connection_error)
        ConnectionState.Idle,
        is ConnectionState.Preparing,
        is ConnectionState.Connecting,
        is ConnectionState.Disconnecting -> AppLocales.getString(this, R.string.notif_waiting)
    }

    private fun ensureNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            AppLocales.getString(this, R.string.notif_channel_bluetooth),
            NotificationManager.IMPORTANCE_LOW
        )
        notificationManager.createNotificationChannel(channel)
    }

    private fun startForegroundServiceNotification(): Boolean {
        ensureNotificationChannel()

        val text = notificationTextFor(ConnectionStatus.state.value)
        lastRenderedNotificationText = text
        return try {
            startForeground(NOTIFICATION_ID, buildNotification(text))
            foregroundStarted = true
            true
        } catch (e: SecurityException) {
            foregroundStarted = false
            android.util.Log.w("BluetoothService", "啟動前景服務權限失效: ${e.message}")
            false
        } catch (e: IllegalStateException) {
            foregroundStarted = false
            android.util.Log.w("BluetoothService", "目前不允許啟動前景服務: ${e.message}")
            false
        }
    }

    private fun refreshNotificationForCurrentLocale() {
        if (destroyed || !foregroundStarted) return
        ensureNotificationChannel()
        val text = notificationTextFor(ConnectionStatus.state.value)
        lastRenderedNotificationText = text
        updateNotification(text)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshNotificationForCurrentLocale()
    }

    private fun updateNotification(contentText: String) {
        try {
            notificationManager.notify(NOTIFICATION_ID, buildNotification(contentText))
        } catch (e: SecurityException) {
            // 預期通知權限失效不該影響連線邏輯；未知實作錯誤仍需可見。
            android.util.Log.w("BluetoothService", "通知更新失敗: ${e.message}")
        }
    }

    private fun buildNotification(contentText: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("BTyPort")
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_stat_btyport)
            .setOnlyAlertOnce(true)
            .build()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Task removal is controllable shutdown; SPP must close before HID teardown.
        BluetoothRuntime.onTaskRemoved(applicationContext)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        destroyed = true
        val wasForeground = foregroundStarted
        foregroundStarted = false
        if (activeInstance === this) {
            activeInstance = null
            if (wasForeground) {
                try { notificationManager.cancel(NOTIFICATION_ID) }
                catch (e: SecurityException) { android.util.Log.w("BluetoothService", "取消通知權限失效: ${e.message}") }
            }
        }
        idleHandler.removeCallbacks(idleRunnable)
        serviceScope.cancel()
        subscriptions.forEach { it.close() }
        subscriptions.clear()
        BluetoothRuntime.onServiceDestroyed(this, applicationContext)
        super.onDestroy()
    }

    internal enum class StartCommandDecision {
        START_RUNTIME,
        KEEP_STARTED,
        KEEP_DURING_SHUTDOWN,
        STOP_STALE_KEEP,
        STOP_MISSING_PERMISSION,
    }

    companion object {
        private const val CHANNEL_ID = "BTyPortChannel"
        private const val NOTIFICATION_ID = 1
        internal const val ACTION_KEEP_STARTED = "io.github.daoheyan.btyport.action.KEEP_STARTED"
        @Volatile private var activeInstance: BluetoothService? = null

        /** App 內切換語言後立即重繪前景通知與頻道名稱，不必等連線狀態改變。 */
        fun refreshNotificationLocale() {
            val service = activeInstance ?: return
            service.idleHandler.post { service.refreshNotificationForCurrentLocale() }
        }

        internal fun resolveStartCommand(
            action: String?,
            hasPermission: Boolean,
            isAcceptingCommands: Boolean,
            isClosing: Boolean,
        ): StartCommandDecision {
            if (!hasPermission) return StartCommandDecision.STOP_MISSING_PERMISSION
            if (action != ACTION_KEEP_STARTED) return StartCommandDecision.START_RUNTIME
            return when {
                isAcceptingCommands -> StartCommandDecision.KEEP_STARTED
                isClosing -> StartCommandDecision.KEEP_DURING_SHUTDOWN
                else -> StartCommandDecision.STOP_STALE_KEEP
            }
        }
    }
}
