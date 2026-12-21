package io.github.daoheyan.btyport


import io.github.daoheyan.btyport.util.KeyboardUtil
import io.github.daoheyan.btyport.ui.ExitController
import io.github.daoheyan.btyport.ui.JoystickPane
import io.github.daoheyan.btyport.ui.RemoteDpadView
import io.github.daoheyan.btyport.ui.SettingsActivity
import io.github.daoheyan.btyport.ui.TouchPadBinder
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import io.github.daoheyan.btyport.connection.ConnectionCoordinator
import io.github.daoheyan.btyport.connection.ConnectionStatus
import io.github.daoheyan.btyport.databinding.ActivityMainBinding
import io.github.daoheyan.btyport.input.InputModeController
import io.github.daoheyan.btyport.input.InputComponents
import io.github.daoheyan.btyport.reports.KeyboardReport
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.daoheyan.btyport.state.ConnectionState
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.combine
import io.github.daoheyan.btyport.input.InputRoutes


@SuppressLint("ClickableViewAccessibility", "MissingPermission", "SetTextI18n")
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private lateinit var deviceHistory: io.github.daoheyan.btyport.device.DeviceHistoryRepository
    private lateinit var inputMode: InputModeController
    private lateinit var coordinator: ConnectionCoordinator
    private lateinit var input: InputComponents
    private lateinit var joystickPane: JoystickPane
    private val routeBindingListener = object : io.github.daoheyan.btyport.connection.BtServiceBinding.Listener {
        override fun onServiceBindingChanged(bound: Boolean) {
            if (::joystickPane.isInitialized) joystickPane.refreshAvailability()
        }
    }
    private var resetTouchPads: (() -> Unit)? = null
    private var remoteDpad: RemoteDpadView? = null
    private var permissionDenied = false
    private lateinit var exitController: ExitController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        permissionDenied = savedInstanceState?.getBoolean(STATE_PERMISSION_DENIED, false) == true && !hasPermissions()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Dirty restart 提示——CrashMarker 在 BTyPort.onCreate 已讀完上次狀態。
        // 如果上次不是 graceful shutdown（force-stop / SIGKILL / crash），Toast 告訴
        // 使用者「連不上的話試試重啟藍牙」，避免等 30 秒 watchdog 才看到對話框。
        // savedInstanceState != null 表示 configChange 重建——不該重複提示同一次 dirty。
        // consumeDirtyToastSlot 確保整個 process 只提示一次：back-press 退出後重開,
        // 雖然 wasDirtyRestart 在 process 內仍為 true（process 沒死），但 Toast 已給過了。
        if (savedInstanceState == null && CrashMarker.consumeDirtyToastSlot()) {
            Toast.makeText(
                this,
                getString(R.string.toast_dirty_restart),
                Toast.LENGTH_LONG
            ).show()
        }

        // Controller.init 由 BluetoothService 負責。runtime permission 拿到後使用
        // startForegroundService 觸發 service 重跑 onStartCommand。
        deviceHistory = io.github.daoheyan.btyport.device.DeviceHistoryRepository(this)
        coordinator = ConnectionCoordinator(
            activity = this,
            binding = binding,
            deviceHistory = deviceHistory,
            onAllKeysUp = ::sendAllKeysUp,
            onHidConnected = { input.textInput.showKeyboard() },
        )
        inputMode = InputModeController(
            activity = this,
            serviceBinding = coordinator.serviceBinding,
            hidModeButton = binding.btnHidMode,
            sppToggle = binding.sppToggleSwitch,
            getConnectedDevice = { coordinator.connectedDevice },
            onInputModeChanged = {
                if (::input.isInitialized) input.textInput.resetInputContext()
            },
            isSppEnabledForCurrentDevice = {
                ConnectionStatus.connectedAddress?.let { deviceHistory.isSppEnabled(it) } ?: true
            },
        )
        coordinator.attach(inputMode)
        input = InputComponents(this, binding, coordinator.serviceBinding, mode = { inputMode.current })

        binding.btnKeyboardToggle.setColorFilter(ContextCompat.getColor(this, R.color.
        ui_accent))

        // targetSdk 36 / Android 14+ 在沒 BLUETOOTH_CONNECT 等 prerequisite 時直接
        // startForegroundService → service onStartCommand 會嘗試 startForeground
        // (type=connectedDevice) 並 crash (ForegroundServiceStartNotAllowedException)。
        // 沒權限時跳過，onRequestPermissionsResult 拿到權限後會補一次 startForegroundService。
        // BtServiceBinding.bind() 仍會建 service 但 service onCreate 不會 startForeground，
        // 所以單 bind 也安全 (見 BluetoothService.onCreate)。
        if (hasPermissions()) {
            startBluetoothForegroundService()
        }

        // StateFlow 觀察：在 coordinator.install() 之前訂閱；Activity 重建時可直接取得
        // process-wide 現況，不必等待 callback replay 才恢復畫面。
        observeConnectionState()

        setupFunctionKeys()
        setupArrowKeys()
        setupShortcutKeys()
        input.textInput.install()
        coordinator.install(deferInitialFailure = savedInstanceState == null)
        setupTouchPads()
        setupBackPressConfirm()

        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        val initialShowRemote = savedInstanceState?.getBoolean(STATE_REMOTE_VISIBLE, false) == true
        applyRemoteMode(initialShowRemote)
        binding.btnModeSwitch.setOnClickListener {
            applyRemoteMode(binding.layoutMainKeyboard.isVisible)
        }

        var remoteDirectionOwner: ((() -> Unit) -> Boolean)? = null
        remoteDpad = findViewById<RemoteDpadView>(R.id.remoteDpad).also { dpad ->
            dpad.onDirectionListener = { direction, isPressed ->
                val keyCode: Byte? = when (direction) {
                    RemoteDpadView.Direction.UP -> KeyboardUtil.KEY_UP
                    RemoteDpadView.Direction.DOWN -> KeyboardUtil.KEY_DOWN
                    RemoteDpadView.Direction.LEFT -> KeyboardUtil.KEY_LEFT
                    RemoteDpadView.Direction.RIGHT -> KeyboardUtil.KEY_RIGHT
                    RemoteDpadView.Direction.CENTER -> 0x28.toByte()
                    else -> null
                }
                if (keyCode != null) {
                    if (isPressed) {
                        input.textInput.prepareOrderedNavigation()
                        remoteDirectionOwner = input.keyboard.captureGesture()
                        remoteDirectionOwner?.invoke { input.keyboard.pressKey(keyCode) }
                    } else {
                        remoteDirectionOwner?.invoke { input.keyboard.releaseKey() }
                        remoteDirectionOwner = null
                    }
                }
            }
        }

        io.github.daoheyan.btyport.ui.RemoteKeyBinder.bind(
            root = binding.root,
            keyboard = input.keyboard,
            consumer = input.consumer,
            isPtp = { input.routes().hidPtpDescriptor },
            sendMedia = input::sendMedia,
            resetInputContext = { input.textInput.prepareOrderedNavigation() },
            captureMedia = input::captureMedia,
        )

        inputMode.install()

        if (!hasPermissions() && !permissionDenied) requestPermissions()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        coordinator.handleActivityResult(requestCode, resultCode, data)
    }

    /**
     * 把 process-wide ConnectionState 翻成 textStatus 的文字 + 顏色。
     * repeatOnLifecycle(STARTED) 確保 Activity 不在前台時暫停 collect，省 CPU。
     */
    private fun observeConnectionState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    ConnectionStatus.state,
                    ConnectionStatus.sppState,
                    coordinator.deferringInitialFailure,
                ) { state, _, deferring -> state to deferring }.collect { (state, deferring) ->
                    applyConnectionState(state, deferringInitialFailure = deferring)
                    if (::joystickPane.isInitialized) joystickPane.refreshAvailability()
                }
            }
        }
    }

    private fun applyConnectionState(
        state: ConnectionState,
        deferringInitialFailure: Boolean = coordinator.deferringInitialFailure.value,
    ) {
        // emoji 改成「色點 + 同色文字」：色點由 textStatus 的 drawableStart (ic_status_dot)
        // 依狀態 tint，比 emoji 在各裝置渲染一致、看起來更現代。
        // 連線中/切換中：基底文字不含點，由 startDotsAnim 動態補上跑動的「·」。
        val missingPermission = permissionDenied && !hasPermissions()
        val (text, colorRes) = if (missingPermission) {
            getString(R.string.status_bt_permission_missing) to R.color.status_error
        } else if (deferringInitialFailure && state is ConnectionState.Failed) {
            getString(R.string.status_connecting) to R.color.status_connecting
        } else when (state) {
            ConnectionState.Idle,
            is ConnectionState.Failed -> getString(R.string.status_idle) to R.color.status_idle
            is ConnectionState.Preparing,
            is ConnectionState.Connecting -> getString(R.string.status_connecting) to R.color.status_connecting
            is ConnectionState.Disconnecting -> {
                val text = if (state.nextTargetAddress == null) {
                    getString(R.string.status_idle)
                } else {
                    getString(R.string.status_switching)
                }
                text to R.color.status_connecting
            }
            is ConnectionState.Connected -> {
                state.displayName to R.color.status_connected
            }
        }
        val color = ContextCompat.getColor(this, colorRes)
        binding.textStatus.setTextColor(color)
        androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(
            binding.textStatus, android.content.res.ColorStateList.valueOf(color)
        )
        val animated = !missingPermission && (
            (deferringInitialFailure && state is ConnectionState.Failed) ||
                state is ConnectionState.Preparing ||
                state is ConnectionState.Connecting ||
                (state is ConnectionState.Disconnecting && state.nextTargetAddress != null)
            )
        if (animated) {
            startDotsAnim(text)        // 動畫負責設定文字（基底 + 跑動的點）
        } else {
            stopDotsAnim()
            binding.textStatus.text = text
        }
    }

    // 連線中跑動的點：連線中. → 連線中.. → 連線中... 循環。固定補滿 3 格（不足補空白）避免寬度抖動。
    private var dotsRunnable: Runnable? = null
    private var dotsBaseLabel: String = ""
    private var dotsCount = 0

    private fun startDotsAnim(baseLabel: String) {
        dotsBaseLabel = baseLabel
        if (dotsRunnable != null) return   // 已在跑，只更新基底文字
        dotsCount = 0
        val r = object : Runnable {
            override fun run() {
                dotsCount = dotsCount % 3 + 1
                binding.textStatus.text = dotsBaseLabel + ".".repeat(dotsCount) + " ".repeat(3 - dotsCount)
                binding.textStatus.postDelayed(this, 400)
            }
        }
        dotsRunnable = r
        binding.textStatus.post(r)
    }

    private fun stopDotsAnim() {
        dotsRunnable?.let { binding.textStatus.removeCallbacks(it) }
        dotsRunnable = null
    }

    private fun setupFunctionKeys() {
        io.github.daoheyan.btyport.keys.KeyButtonRow.addFunctionKeys(
            container = binding.functionKeyContainer,
            keyboard = input.keyboard,
            onInputContextInvalidated = { input.textInput.prepareOrderedNavigation() },
        )
    }

    private fun setupArrowKeys() {
        joystickPane = JoystickPane(this, input.keyboard, input.routingMouse,
            isPointerAvailable = { input.routes().relativePointerAvailable },
            onNavigation = { input.textInput.prepareOrderedNavigation() })
        joystickPane.install(binding.arrowKeyContainer)
        coordinator.serviceBinding.addListener(routeBindingListener)
    }

    private fun setupShortcutKeys() {
        io.github.daoheyan.btyport.keys.KeyButtonRow.addShortcutKeys(
            container = binding.shortcutKeyContainer,
            keyboard = input.keyboard,
            onInputContextInvalidated = { input.textInput.prepareOrderedNavigation() },
        )
    }

    private fun hasPermissions(): Boolean = BluetoothPermissions.hasUiPermissions(this)
    private fun requestPermissions() { ActivityCompat.requestPermissions(this, BluetoothPermissions.requiredForUi(), 101) }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != 101) return
        val allGranted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        if (!allGranted) {
            permissionDenied = true
            Toast.makeText(this, R.string.toast_bt_permission_required, Toast.LENGTH_LONG).show()
            applyConnectionState(ConnectionStatus.state.value)
        } else {
            permissionDenied = false
            applyConnectionState(ConnectionStatus.state.value)
            // 權限剛拿到，重啟 service 觸發 onStartCommand → BluetoothController.init
            // （沒權限時 service.onCreate 內的 init 被跳過了，這條路徑是補救）。
            startBluetoothForegroundService()
            if (::coordinator.isInitialized) {
                coordinator.onBluetoothPermissionGranted()
            }
        }
    }

    private fun startBluetoothForegroundService() {
        try {
            startForegroundService(Intent(this, BluetoothService::class.java))
        } catch (e: IllegalStateException) {
            Log.w("MainActivity", "啟動前景服務失敗: ${e.message}")
        } catch (e: SecurityException) {
            Log.w("MainActivity", "啟動前景服務權限失效: ${e.message}")
        }
    }

    // best-effort 立刻送出全 0 report（給 onDestroy / 斷線使用，
    // 不走 mutex 因為連線可能已經斷掉，避免阻塞）
    private fun sendAllKeysUp() {
        if (::joystickPane.isInitialized) joystickPane.resetInteraction()
        remoteDpad?.resetInteraction()
        resetTouchPads?.invoke()
        if (::input.isInitialized) input.resetImmediately()
    }

    private fun setupTouchPads() {
        resetTouchPads = TouchPadBinder.bind(
            binding = binding,
            routingMouse = input.routingMouse,
            isConnected = { ConnectionStatus.connectedAddress != null },
            scope = lifecycleScope,
            touchpadSink = input.touchpad,
            isPtpMode = { input.routes().pointer == InputRoutes.Pointer.HID_PTP },
        )
    }

    private fun setupBackPressConfirm() {
        exitController = ExitController(this, coordinator.serviceBinding, ::sendAllKeysUp)
        exitController.install()
    }

    override fun onPause() {
        // 進背景時強制把所有按鍵狀態送 0，避免使用者按著鍵時切走、
        // 系統收不到 UP 導致對端裝置「按住」直到使用者回來再放手。
        if (::joystickPane.isInitialized) joystickPane.setUiActive(false)
        if (::input.isInitialized) input.textInput.dismissKeyboard()
        sendAllKeysUp()
        super.onPause()
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        // Android 10+ 多視窗中的 Activity 可以同時維持 RESUMED；改以 top-resumed 判斷
        // 使用者是否切到另一個 App。不要用 window focus，否則輸入法候選／系統 popup
        // 造成的短暫失焦也會清掉 composing，英文候選詞便無法取代已輸出的字。
        if (!isTopResumedActivity && ::input.isInitialized) input.textInput.dismissKeyboard()
    }

    override fun onStop() {
        // Connection state collection also stops below STARTED. Stop its independently posted
        // animation here; when the Activity starts again, StateFlow replays the current state.
        stopDotsAnim()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_PERMISSION_DENIED, permissionDenied)
        if (::binding.isInitialized) {
            outState.putBoolean(STATE_REMOTE_VISIBLE, binding.layoutTVRemote.isVisible)
        }
    }

    override fun onResume() {
        super.onResume()
        if (hasPermissions() && permissionDenied) {
            permissionDenied = false
            applyConnectionState(ConnectionStatus.state.value)
        }
        if (::coordinator.isInitialized && BluetoothPermissions.hasConnectPermission(this)) {
            coordinator.onBluetoothPermissionGranted()
        }
        if (::joystickPane.isInitialized) joystickPane.setUiActive(true)
    }

    override fun onDestroy() {
        if (::coordinator.isInitialized) coordinator.serviceBinding.removeListener(routeBindingListener)
        // 清理要在 super.onDestroy() 之前——super 會取消 lifecycleScope，
        // 之後再用 lifecycleScope.launch 排的工作會被默默丟掉。
        if (::input.isInitialized) input.textInput.dispose()
        sendAllKeysUp()
        stopDotsAnim()
        if (::joystickPane.isInitialized) joystickPane.dispose()
        // 連線本體屬於 BluetoothService：正式退出由 ExitController → shutdownConnection 依序
        // 關閉 SPP/HID；Activity 重建或被系統回收時不碰 transport。

        // 避免 Singleton listener 造成 Activity Memory Leak（重建時也要解除，新 Activity 會重註冊）
        coordinator.teardown()
        inputMode.teardown()
        if (::exitController.isInitialized) exitController.dispose()
        super.onDestroy()
    }

    private fun applyRemoteMode(showRemote: Boolean) {
        binding.layoutMainKeyboard.isVisible = !showRemote
        binding.layoutTVRemote.isVisible = showRemote
        // showRemote==true → 即將切到遙控頁，按鈕之後代表「切回主控制頁」用滑鼠圖（不跟開鍵盤鍵混淆）；
        // showRemote==false → 即將切回主頁，按鈕之後代表「切到遙控頁」用遙控器圖。
        binding.btnModeSwitch.setImageResource(
            if (showRemote) R.drawable.ic_mouse else R.drawable.ic_switch_remote
        )
    }

    private companion object {
        const val STATE_PERMISSION_DENIED = "permission_denied"
        const val STATE_REMOTE_VISIBLE = "remote_visible"
    }
}
