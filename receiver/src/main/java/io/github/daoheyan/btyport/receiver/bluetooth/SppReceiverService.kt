package io.github.daoheyan.btyport.receiver.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.daoheyan.btyport.receiver.R
import io.github.daoheyan.btyport.receiver.ReceiverLocales
import io.github.daoheyan.btyport.receiver.ReceiverSettingsActivity
import io.github.daoheyan.btyport.receiver.ime.ReceiverImeState
import io.github.daoheyan.btyport.receiver.state.ReceiverConnectionStatus
import io.github.daoheyan.btyport.receiver.state.ReceiverStateStore

class SppReceiverService : Service() {
    private val runtimeLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var listeningStore: ReceiverListeningStore
    private var runtimeGeneration = 0L
    private var runtime: SppServerRuntime? = null
    private var latestStartId = 0
    @Volatile private var foregroundStarted = false
    @Volatile private var preserveStateOnDestroy = false

    private val recoveryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val signal = when (intent?.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(
                        BluetoothAdapter.EXTRA_STATE,
                        BluetoothAdapter.ERROR,
                    )
                    if (state != BluetoothAdapter.STATE_ON) return
                    ReceiverRecoveryPolicy.Signal.BLUETOOTH_READY
                }

                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val state = intent.getIntExtra(
                        BluetoothDevice.EXTRA_BOND_STATE,
                        BluetoothDevice.ERROR,
                    )
                    if (state != BluetoothDevice.BOND_BONDED) return
                    ReceiverRecoveryPolicy.Signal.BONDED_DEVICE_AVAILABLE
                }

                Intent.ACTION_INPUT_METHOD_CHANGED -> {
                    if (
                        listeningStore.requested &&
                        !ReceiverImeState.isCurrent(this@SppReceiverService) &&
                        latestStartId != 0
                    ) {
                        stopRuntime()
                        stopForMissingInputMethod(latestStartId)
                    }
                    return
                }

                else -> return
            }
            val shouldRestart = ReceiverRecoveryPolicy.shouldRestart(
                listeningRequested = listeningStore.requested,
                status = ReceiverStateStore.state.value.connectionStatus,
                signal = signal,
            )
            if (shouldRestart && latestStartId != 0) startReceiver(latestStartId)
        }
    }

    override fun onCreate() {
        super.onCreate()
        listeningStore = ReceiverListeningStore(this)
        createNotificationChannel()
        ContextCompat.registerReceiver(
            this,
            recoveryReceiver,
            IntentFilter().apply {
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                addAction(Intent.ACTION_INPUT_METHOD_CHANGED)
            },
            // Bluetooth broadcasts can originate from a privileged Bluetooth app
            // rather than the system UID. The filter contains only protected actions.
            ContextCompat.RECEIVER_EXPORTED,
        )
        serviceCreated = true
        activeService = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val startedForeground = intent?.getBooleanExtra(EXTRA_STARTED_FOREGROUND, false) == true
        if (intent?.action == ACTION_STOP) {
            listeningStore.requested = false
            stopRuntime()
            ReceiverStateStore.updateConnection(ReceiverConnectionStatus.STOPPED)
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
            stopSelfResult(startId)
            return START_NOT_STICKY
        }

        if (intent == null || !listeningStore.requested) {
            if (startedForeground && hasBluetoothPermission()) {
                try {
                    ensureForeground(ReceiverConnectionStatus.STOPPED)
                } catch (_: SecurityException) {
                } catch (_: IllegalStateException) {
                }
            }
            if (foregroundStarted) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                foregroundStarted = false
            }
            stopSelfResult(startId)
            return START_NOT_STICKY
        }

        startReceiver(startId, startedForeground)
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun startReceiver(startId: Int, startedForeground: Boolean = false) {
        preserveStateOnDestroy = false
        stopRuntime()

        if (!hasBluetoothPermission()) {
            stopForMissingPermission(startId)
            return
        }
        if (!ReceiverImeState.isCurrent(this)) {
            if (startedForeground && !foregroundStarted) {
                try {
                    ensureForeground(ReceiverConnectionStatus.NEEDS_INPUT_METHOD)
                } catch (_: SecurityException) {
                } catch (_: IllegalStateException) {
                }
            }
            stopForMissingInputMethod(startId)
            return
        }

        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null) {
            if (startedForeground && !foregroundStarted) {
                try {
                    ensureForeground(ReceiverConnectionStatus.BLUETOOTH_UNAVAILABLE)
                } catch (_: SecurityException) {
                } catch (_: IllegalStateException) {
                }
            }
            stopForUnavailableBluetooth(startId)
            return
        }

        try {
            ensureForeground(ReceiverConnectionStatus.STARTING)
        } catch (_: SecurityException) {
            stopForMissingPermission(startId)
            return
        } catch (_: IllegalStateException) {
            preserveStateOnDestroy = true
            ReceiverStateStore.updateConnection(ReceiverConnectionStatus.STOPPED)
            stopSelfResult(startId)
            return
        }
        val bluetoothEnabled = try {
            adapter.isEnabled
        } catch (_: SecurityException) {
            stopForMissingPermission(startId)
            return
        }
        if (!bluetoothEnabled) {
            publishDirect(ReceiverConnectionStatus.NEEDS_BLUETOOTH)
            return
        }

        val hasBondedDevice = try {
            adapter.bondedDevices.isNotEmpty()
        } catch (_: SecurityException) {
            stopForMissingPermission(startId)
            return
        }
        if (!hasBondedDevice) {
            publishDirect(ReceiverConnectionStatus.NEEDS_PAIRED_DEVICE)
            return
        }

        publishDirect(ReceiverConnectionStatus.STARTING)
        installAndStartRuntime(adapter)
    }

    private fun installAndStartRuntime(adapter: BluetoothAdapter) {
        val generation = synchronized(runtimeLock) {
            runtimeGeneration += 1
            runtimeGeneration
        }
        val created = SppServerRuntime(
            context = this,
            adapter = adapter,
            stateSink = { status, peerLabel ->
                publishRuntimeState(generation, status, peerLabel)
            },
        )
        val installed = synchronized(runtimeLock) {
            if (runtimeGeneration != generation || runtime != null) {
                false
            } else {
                runtime = created
                true
            }
        }
        if (!installed) {
            created.stop()
            return
        }

        try {
            created.start()
        } catch (_: RuntimeException) {
            stopRuntime()
            publishDirect(ReceiverConnectionStatus.ERROR)
        }
    }

    private fun publishRuntimeState(
        generation: Long,
        status: ReceiverConnectionStatus,
        peerLabel: String?,
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { publishRuntimeState(generation, status, peerLabel) }
            return
        }
        val current = synchronized(runtimeLock) {
            runtimeGeneration == generation && runtime != null
        }
        if (!current) return
        if (!listeningStore.requested) return
        if (
            status == ReceiverConnectionStatus.NEEDS_BLUETOOTH ||
            status == ReceiverConnectionStatus.NEEDS_PAIRED_DEVICE
        ) {
            handleDeferredBluetoothPrerequisite(status)
            return
        }
        if (status == ReceiverConnectionStatus.NEEDS_PERMISSION) {
            stopRuntime()
            stopForMissingPermission(latestStartId)
            return
        }
        if (status == ReceiverConnectionStatus.NEEDS_INPUT_METHOD) {
            stopRuntime()
            stopForMissingInputMethod(latestStartId)
            return
        }
        ReceiverStateStore.updateConnection(status, peerLabel)
        updateNotification(status, peerLabel)
    }

    @SuppressLint("MissingPermission")
    private fun handleDeferredBluetoothPrerequisite(status: ReceiverConnectionStatus) {
        if (!hasBluetoothPermission()) {
            stopRuntime()
            stopForMissingPermission(latestStartId)
            return
        }
        if (!ReceiverImeState.isCurrent(this)) {
            stopRuntime()
            stopForMissingInputMethod(latestStartId)
            return
        }
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null) {
            stopRuntime()
            stopForUnavailableBluetooth(latestStartId)
            return
        }
        val resolvedStatus = try {
            resolveDeferredBluetoothStatus(
                status = status,
                bluetoothEnabled = adapter.isEnabled,
                hasBondedDevice = if (status == ReceiverConnectionStatus.NEEDS_PAIRED_DEVICE) {
                    adapter.bondedDevices.isNotEmpty()
                } else {
                    false
                },
            )
        } catch (_: SecurityException) {
            stopRuntime()
            stopForMissingPermission(latestStartId)
            return
        }
        if (resolvedStatus == null) {
            if (latestStartId != 0) startReceiver(latestStartId) else stopRuntime()
            return
        }
        stopRuntime()
        ReceiverStateStore.updateConnection(resolvedStatus)
        updateNotification(resolvedStatus, null)
    }

    private fun stopForMissingPermission(startId: Int) {
        stopPreservingState(startId, ReceiverConnectionStatus.NEEDS_PERMISSION)
    }

    private fun stopForMissingInputMethod(startId: Int) {
        stopPreservingState(startId, ReceiverConnectionStatus.NEEDS_INPUT_METHOD)
    }

    private fun stopForUnavailableBluetooth(startId: Int) {
        stopPreservingState(startId, ReceiverConnectionStatus.BLUETOOTH_UNAVAILABLE)
    }

    private fun stopPreservingState(startId: Int, status: ReceiverConnectionStatus) {
        preserveStateOnDestroy = true
        ReceiverStateStore.updateConnection(status)
        if (foregroundStarted) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
        }
        stopSelfResult(startId)
    }

    private fun publishDirect(
        status: ReceiverConnectionStatus,
        peerLabel: String? = null,
    ) {
        ReceiverStateStore.updateConnection(status, peerLabel)
        updateNotification(status, peerLabel)
    }

    private fun stopRuntime() {
        val stopped = synchronized(runtimeLock) {
            runtimeGeneration += 1
            runtime.also { runtime = null }
        }
        stopped?.stop()
    }

    private fun ensureForeground(status: ReceiverConnectionStatus) {
        val notification = buildNotification(status, null)
        startForegroundCompat(notification)
        foregroundStarted = true
    }

    private fun updateNotification(
        status: ReceiverConnectionStatus,
        peerLabel: String?,
    ) {
        if (!foregroundStarted) return
        // Updating through startForeground keeps the connected-device type attached
        // and does not require POST_NOTIFICATIONS merely to run the FGS.
        try {
            startForegroundCompat(buildNotification(status, peerLabel))
        } catch (_: SecurityException) {
            stopRuntime()
            stopForMissingPermission(latestStartId)
        } catch (_: IllegalStateException) {
            stopRuntime()
            preserveStateOnDestroy = true
            foregroundStarted = false
            stopSelfResult(latestStartId)
        }
    }

    private fun buildNotification(
        status: ReceiverConnectionStatus,
        peerLabel: String?,
    ): Notification {
        val localized = ReceiverLocales.localizedContext(this)
        val contentText = when (status) {
            ReceiverConnectionStatus.LISTENING -> localized.getString(R.string.notification_listening)
            ReceiverConnectionStatus.CONNECTED -> localized.getString(
                R.string.notification_connected,
                peerLabel.orEmpty(),
            )
            ReceiverConnectionStatus.STARTING,
            ReceiverConnectionStatus.HANDSHAKING,
            -> localized.getString(R.string.notification_starting)
            ReceiverConnectionStatus.STOPPED -> localized.getString(R.string.receiver_stopped)
            else -> localized.getString(R.string.notification_needs_action)
        }
        val settingsIntent = PendingIntent.getActivity(
            this,
            REQUEST_OPEN_SETTINGS,
            Intent(this, ReceiverSettingsActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            REQUEST_STOP,
            Intent(this, SppReceiverService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_receiver_notification)
            .setContentTitle(localized.getString(R.string.app_name))
            .setContentText(contentText)
            .setContentIntent(settingsIntent)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(
                R.drawable.ic_receiver_notification,
                localized.getString(R.string.action_stop),
                stopIntent,
            )
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                ReceiverLocales.getString(this, R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        createNotificationChannel()
        if (foregroundStarted) {
            val state = ReceiverStateStore.state.value
            updateNotification(state.connectionStatus, state.peerLabel)
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun hasBluetoothPermission(): Boolean = hasBluetoothPermission(this)

    override fun onDestroy() {
        serviceCreated = false
        if (activeService === this) activeService = null
        try {
            unregisterReceiver(recoveryReceiver)
        } catch (_: IllegalArgumentException) {
            // Registration either failed during startup or was already removed.
        }
        stopRuntime()
        if (!preserveStateOnDestroy) {
            ReceiverStateStore.updateConnection(ReceiverConnectionStatus.STOPPED)
        }
        if (foregroundStarted) stopForeground(STOP_FOREGROUND_REMOVE)
        foregroundStarted = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val ACTION_START =
            "io.github.daoheyan.btyport.receiver.action.START_SPP_RECEIVER"
        private const val ACTION_STOP =
            "io.github.daoheyan.btyport.receiver.action.STOP_SPP_RECEIVER"
        private const val EXTRA_STARTED_FOREGROUND = "started_foreground"
        private const val NOTIFICATION_CHANNEL_ID = "spp_receiver"
        private const val NOTIFICATION_ID = 2101
        private const val REQUEST_OPEN_SETTINGS = 2102
        private const val REQUEST_STOP = 2103

        private fun hasBluetoothPermission(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_CONNECT,
                ) == PackageManager.PERMISSION_GRANTED

        internal fun resolveDeferredBluetoothStatus(
            status: ReceiverConnectionStatus,
            bluetoothEnabled: Boolean,
            hasBondedDevice: Boolean,
        ): ReceiverConnectionStatus? = when (status) {
            ReceiverConnectionStatus.NEEDS_BLUETOOTH ->
                if (bluetoothEnabled) null else ReceiverConnectionStatus.NEEDS_BLUETOOTH

            ReceiverConnectionStatus.NEEDS_PAIRED_DEVICE -> when {
                !bluetoothEnabled -> ReceiverConnectionStatus.NEEDS_BLUETOOTH
                hasBondedDevice -> null
                else -> ReceiverConnectionStatus.NEEDS_PAIRED_DEVICE
            }

            else -> status
        }

        fun start(context: Context) {
            ReceiverListeningStore(context).requested = true
            if (!hasBluetoothPermission(context)) {
                ReceiverStateStore.updateConnection(ReceiverConnectionStatus.NEEDS_PERMISSION)
                return
            }
            if (!ReceiverImeState.isCurrent(context)) {
                ReceiverStateStore.updateConnection(ReceiverConnectionStatus.NEEDS_INPUT_METHOD)
                return
            }
            if (context.getSystemService(BluetoothManager::class.java)?.adapter == null) {
                ReceiverStateStore.updateConnection(ReceiverConnectionStatus.BLUETOOTH_UNAVAILABLE)
                return
            }
            val intent = Intent(context, SppReceiverService::class.java).setAction(ACTION_START)
            if (context is android.app.Activity) {
                try {
                    context.startService(intent)
                } catch (e: IllegalStateException) {
                    Log.w("SppReceiverService", "啟動接收服務失敗: ${e.message}")
                } catch (e: SecurityException) {
                    Log.w("SppReceiverService", "啟動接收服務權限失效: ${e.message}")
                }
            } else {
                intent.putExtra(EXTRA_STARTED_FOREGROUND, true)
                try {
                    ContextCompat.startForegroundService(context, intent)
                } catch (e: IllegalStateException) {
                    Log.w("SppReceiverService", "背景啟動前景接收服務失敗: ${e.message}")
                } catch (e: SecurityException) {
                    Log.w("SppReceiverService", "背景啟動前景接收服務權限失效: ${e.message}")
                }
            }
        }

        /**
         * Enables listening as soon as the receiver is fully configured. Listening
         * before the sender finishes HID setup is intentional: the sender can then
         * open its SPP client immediately after HID connects without relying on a
         * hidden, OEM-specific HID Host status API on this device.
         */
        fun startAutomaticallyIfConfigured(context: Context) {
            if (!ReceiverImeState.isCurrent(context)) return
            if (!hasBluetoothPermission(context)) return
            val status = ReceiverStateStore.state.value.connectionStatus
            if (
                status == ReceiverConnectionStatus.BLUETOOTH_UNAVAILABLE &&
                context.getSystemService(BluetoothManager::class.java)?.adapter == null
            ) {
                return
            }
            val shouldStart = ReceiverRecoveryPolicy.shouldStartAutomatically(
                listeningAllowed = ReceiverListeningStore(context).automaticStartAllowed,
                serviceCreated = serviceCreated,
                status = status,
            )
            if (shouldStart) start(context)
        }

        fun stopIfInputMethodLost(context: Context) {
            if (ReceiverImeState.isCurrent(context)) return
            val service = activeService ?: return
            val stopAction = {
                if (
                    service === activeService &&
                    service.listeningStore.requested &&
                    !ReceiverImeState.isCurrent(service) &&
                    service.latestStartId != 0
                ) {
                    service.stopRuntime()
                    service.stopForMissingInputMethod(service.latestStartId)
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                stopAction()
            } else {
                service.mainHandler.post(stopAction)
            }
        }

        fun stop(context: Context) {
            ReceiverListeningStore(context).requested = false
            ReceiverStateStore.updateConnection(ReceiverConnectionStatus.STOPPED)
            context.stopService(Intent(context, SppReceiverService::class.java))
        }

        /** Re-enqueue the current FGS notification after POST_NOTIFICATIONS or locale changes. */
        fun refreshNotification() {
            val service = activeService ?: return
            service.mainHandler.post {
                service.createNotificationChannel()
                if (!service.foregroundStarted) return@post
                val state = ReceiverStateStore.state.value
                service.updateNotification(state.connectionStatus, state.peerLabel)
            }
        }

        @Volatile
        private var serviceCreated = false

        @Volatile
        private var activeService: SppReceiverService? = null
    }
}
