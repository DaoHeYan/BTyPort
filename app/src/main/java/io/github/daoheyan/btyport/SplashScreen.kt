package io.github.daoheyan.btyport

import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.daoheyan.btyport.connection.BluetoothController
import io.github.daoheyan.btyport.connection.ConnectionStatus
import io.github.daoheyan.btyport.device.DeviceHistoryRepository
import io.github.daoheyan.btyport.state.ConnectionState
import kotlinx.coroutines.launch

class SplashScreen : AppCompatActivity() {

    private enum class PendingAction { NONE, REQUEST_PERMISSIONS, ENTER_MAIN }
    private enum class PermissionDialogKind { NONE, SETTINGS, RETRY }

    private val handler = Handler(Looper.getMainLooper())
    private var pendingAction = PendingAction.NONE
    private var mainStarted = false
    private var serviceStarted = false
    private var waitDeadlineMs = NO_DEADLINE
    private var minEnterAtMs = NO_DEADLINE
    private var autoConnectCandidate = false
    private var awaitingPermissionResult = false
    private var permissionDialogKind = PermissionDialogKind.NONE
    private var permissionDialog: AlertDialog? = null
    private val requestPermissionsRunnable = Runnable {
        if (pendingAction != PendingAction.REQUEST_PERMISSIONS || isFinishing || isDestroyed) return@Runnable
        pendingAction = PendingAction.NONE
        awaitingPermissionResult = true
        ActivityCompat.requestPermissions(this, BluetoothPermissions.requiredForUi(), REQ_CODE)
    }
    private val enterMainRunnable = Runnable {
        tryEnterMain()
    }

    private val REQ_CODE = 1001

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        serviceStarted = savedInstanceState?.getBoolean(STATE_SERVICE_STARTED, false) == true
        waitDeadlineMs = savedInstanceState?.getLong(STATE_WAIT_DEADLINE_MS, NO_DEADLINE) ?: NO_DEADLINE
        minEnterAtMs = savedInstanceState?.getLong(STATE_MIN_ENTER_AT_MS, NO_DEADLINE) ?: NO_DEADLINE

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                cancelScheduledActions()
                if (serviceStarted && !mainStarted) {
                    BluetoothRuntime.beginShutdown(applicationContext)
                }
                finish()
            }
        })

        if (hasAllPermissions()) {
            permissionDialogKind = PermissionDialogKind.NONE
            awaitingPermissionResult = false
            beginEnterMainFlow()
        }

        setContentView(R.layout.activity_splash)
        animateUI()
        observeConnectionState()

        if (!hasAllPermissions()) {
            val savedDialog = savedInstanceState?.getString(STATE_PERMISSION_DIALOG)
                ?.let { name -> PermissionDialogKind.entries.firstOrNull { it.name == name } }
                ?: PermissionDialogKind.NONE
            awaitingPermissionResult = savedInstanceState?.getBoolean(STATE_AWAITING_PERMISSION, false) == true
            if (savedDialog != PermissionDialogKind.NONE) {
                pendingAction = PendingAction.NONE
                showPermissionDialog(savedDialog)
            } else if (awaitingPermissionResult) {
                pendingAction = PendingAction.NONE
            } else {
                pendingAction = PendingAction.REQUEST_PERMISSIONS
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_AWAITING_PERMISSION, awaitingPermissionResult)
        outState.putString(STATE_PERMISSION_DIALOG, permissionDialogKind.name)
        outState.putBoolean(STATE_SERVICE_STARTED, serviceStarted)
        outState.putLong(STATE_WAIT_DEADLINE_MS, waitDeadlineMs)
        outState.putLong(STATE_MIN_ENTER_AT_MS, minEnterAtMs)
    }

    override fun onStart() {
        super.onStart()
        schedulePendingAction()
    }

    override fun onStop() {
        cancelScheduledActions()
        super.onStop()
    }

    override fun onDestroy() {
        cancelScheduledActions()
        permissionDialog?.setOnDismissListener(null)
        permissionDialog?.dismiss()
        permissionDialog = null
        super.onDestroy()
    }

    private fun animateUI() {
        val ivLogo = findViewById<View>(R.id.ivLogo)
        val tvAppName = findViewById<View>(R.id.tvAppName)
        val tvSubtitle = findViewById<View>(R.id.tvSubtitle)
        val progressBar = findViewById<View>(R.id.progressBar)

        // Initial states
        ivLogo.translationY = 50f
        tvAppName.translationY = 50f
        tvSubtitle.translationY = 50f

        // Animations
        val interpolator = DecelerateInterpolator(1.5f)
        
        ivLogo.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(800)
            .setInterpolator(interpolator)
            .start()

        tvAppName.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(600)
            .setStartDelay(200)
            .setInterpolator(interpolator)
            .start()

        tvSubtitle.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(600)
            .setStartDelay(400)
            .setInterpolator(interpolator)
            .start()

        progressBar.animate()
            .alpha(1f)
            .setDuration(400)
            .setStartDelay(200)
            .start()
    }

    private fun hasAllPermissions(): Boolean = BluetoothPermissions.hasUiPermissions(this)

    private fun observeConnectionState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ConnectionStatus.state.collect { state ->
                    if (pendingAction == PendingAction.ENTER_MAIN && isTerminalStartupState(state)) {
                        tryEnterMain()
                    }
                }
            }
        }
    }

    private fun startBluetoothForegroundService(): Boolean = try {
        startForegroundService(Intent(this, BluetoothService::class.java))
        true
    } catch (e: IllegalStateException) {
        Log.w(TAG, "啟動前景服務失敗: ${e.message}")
        false
    } catch (e: SecurityException) {
        Log.w(TAG, "啟動前景服務權限失效: ${e.message}")
        false
    }

    private fun hasAutoConnectCandidate(): Boolean {
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return false
        if (!adapter.isEnabled) return false
        if (DeviceHistoryRepository(this).lastConnectedMac != null) return true
        val legacy = getSharedPreferences(BluetoothController.PREFS_NAME, MODE_PRIVATE)
            .getString(BluetoothController.KEY_LAST_ADDRESS, null)
        return legacy != null && BluetoothAdapter.checkBluetoothAddress(legacy)
    }

    /** Starts the service now; the splash stays at least [MIN_SPLASH_MS] so its animation can play. */
    private fun beginEnterMainFlow() {
        if (!serviceStarted) {
            serviceStarted = startBluetoothForegroundService()
        }
        autoConnectCandidate = hasAutoConnectCandidate()
        val nowMs = SystemClock.elapsedRealtime()
        if (minEnterAtMs == NO_DEADLINE) minEnterAtMs = nowMs + MIN_SPLASH_MS
        if (waitDeadlineMs == NO_DEADLINE) waitDeadlineMs = nowMs + MAX_SPLASH_WAIT_MS
        pendingAction = PendingAction.ENTER_MAIN
    }

    private fun tryEnterMain() {
        if (pendingAction != PendingAction.ENTER_MAIN) return
        handler.removeCallbacks(enterMainRunnable)
        val nowMs = SystemClock.elapsedRealtime()
        val minDelayMs = remainingWaitMs(nowMs, minEnterAtMs)
        if (minDelayMs > 0L) {
            handler.postDelayed(enterMainRunnable, minDelayMs)
            return
        }
        if (shouldEnterMainImmediately(
                state = ConnectionStatus.state.value,
                serviceStarted = serviceStarted,
                hasAutoConnectCandidate = autoConnectCandidate,
                nowMs = nowMs,
                waitDeadlineMs = waitDeadlineMs,
            )
        ) {
            enterMain()
        } else {
            handler.postDelayed(enterMainRunnable, remainingWaitMs(nowMs, waitDeadlineMs))
        }
    }

    private fun enterMain() {
        if (mainStarted || isFinishing || isDestroyed) return
        cancelScheduledActions()
        pendingAction = PendingAction.NONE
        mainStarted = true
        startActivity(Intent(this, MainActivity::class.java))
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        finish()
    }

    private fun schedulePendingAction() {
        cancelScheduledActions()
        when (pendingAction) {
            PendingAction.REQUEST_PERMISSIONS -> handler.postDelayed(requestPermissionsRunnable, REQUEST_PERMISSIONS_DELAY_MS)
            PendingAction.ENTER_MAIN -> tryEnterMain()
            PendingAction.NONE -> Unit
        }
    }

    private fun cancelScheduledActions() {
        handler.removeCallbacks(requestPermissionsRunnable)
        handler.removeCallbacks(enterMainRunnable)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_CODE) return
        awaitingPermissionResult = false

        // 用實際權限狀態判斷，不信 grantResults：
        // 部分 OEM 在「鄰近裝置」群組授權後，grantResults 中的 ADVERTISE 仍會回 -1，
        // 導致誤判為拒絕並彈出「再試一次」對話框。
        if (hasAllPermissions()) {
            permissionDialogKind = PermissionDialogKind.NONE
            permissionDialog?.dismiss()
            permissionDialog = null
            beginEnterMainFlow()
            schedulePendingAction()
            return
        }

        // 區分「這次拒絕」與「已勾選不再詢問」
        val permanentlyDenied = permissions.any { perm ->
            ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED &&
                !ActivityCompat.shouldShowRequestPermissionRationale(this, perm)
        }

        showPermissionDialog(
            if (permanentlyDenied) PermissionDialogKind.SETTINGS else PermissionDialogKind.RETRY
        )
    }

    private fun showPermissionDialog(kind: PermissionDialogKind) {
        if (isFinishing || isDestroyed) return
        permissionDialog?.setOnDismissListener(null)
        permissionDialog?.dismiss()
        permissionDialogKind = kind
        permissionDialog = when (kind) {
            PermissionDialogKind.SETTINGS -> MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dlg_nearby_perm_title)
                .setMessage(R.string.dlg_nearby_perm_msg)
                .setCancelable(false)
                .setPositiveButton(R.string.action_go_settings) { _, _ ->
                    permissionDialogKind = PermissionDialogKind.NONE
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", packageName, null)
                    }
                    startActivity(intent)
                    finish()
                }
                .setNegativeButton(R.string.action_exit) { _, _ ->
                    permissionDialogKind = PermissionDialogKind.NONE
                    finish()
                }
                .setOnDismissListener { permissionDialog = null }
                .show()
            PermissionDialogKind.RETRY -> MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dlg_nearby_perm_title)
                .setMessage(R.string.dlg_no_bt_perm_msg)
                .setCancelable(false)
                .setPositiveButton(R.string.action_retry) { _, _ ->
                    permissionDialogKind = PermissionDialogKind.NONE
                    awaitingPermissionResult = true
                    ActivityCompat.requestPermissions(this, BluetoothPermissions.requiredForUi(), REQ_CODE)
                }
                .setNegativeButton(R.string.action_exit) { _, _ ->
                    permissionDialogKind = PermissionDialogKind.NONE
                    finish()
                }
                .setOnDismissListener { permissionDialog = null }
                .show()
            PermissionDialogKind.NONE -> null
        }
    }

    internal companion object {
        const val TAG = "SplashScreen"
        const val REQUEST_PERMISSIONS_DELAY_MS = 500L
        const val MIN_SPLASH_MS = 1000L
        const val MAX_SPLASH_WAIT_MS = 1500L
        const val NO_DEADLINE = -1L
        const val STATE_AWAITING_PERMISSION = "awaiting_permission_result"
        const val STATE_PERMISSION_DIALOG = "permission_dialog_kind"
        const val STATE_SERVICE_STARTED = "service_started"
        const val STATE_WAIT_DEADLINE_MS = "wait_deadline_ms"
        const val STATE_MIN_ENTER_AT_MS = "min_enter_at_ms"

        fun isTerminalStartupState(state: ConnectionState): Boolean =
            state is ConnectionState.Connected || state is ConnectionState.Failed

        fun remainingWaitMs(nowMs: Long, deadlineMs: Long): Long =
            (deadlineMs - nowMs).coerceAtLeast(0L)

        fun shouldEnterMainImmediately(
            state: ConnectionState,
            serviceStarted: Boolean,
            hasAutoConnectCandidate: Boolean,
            nowMs: Long,
            waitDeadlineMs: Long?,
        ): Boolean =
            !serviceStarted ||
                !hasAutoConnectCandidate ||
                isTerminalStartupState(state) ||
                (waitDeadlineMs != null && nowMs >= waitDeadlineMs)
    }
}
