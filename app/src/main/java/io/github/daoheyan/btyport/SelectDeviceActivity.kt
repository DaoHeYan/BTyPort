package io.github.daoheyan.btyport

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

@SuppressLint("MissingPermission")
class SelectDeviceActivity : AppCompatActivity() {

    private val btAdapter = BluetoothAdapter.getDefaultAdapter()

    // UI 元件
    private lateinit var btnScan: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var listPaired: ListView
    private lateinit var listAvailable: ListView
    private lateinit var textAvailable: TextView

    private sealed class DeviceListItem(val label: CharSequence) {
        class Device(val bluetoothDevice: BluetoothDevice, label: CharSequence) : DeviceListItem(label)
        class Empty(label: CharSequence) : DeviceListItem(label)
    }

    // 資料清單
    private val pairedDevicesList = ArrayList<DeviceListItem>()
    private val availableDevicesList = ArrayList<DeviceListItem>()

    private lateinit var pairedAdapter: ArrayAdapter<DeviceListItem>
    private lateinit var availableAdapter: ArrayAdapter<DeviceListItem>

    // 正在配對的裝置位址；非 null 表示按鈕鎖定中
    private var pendingPairAddress: String? = null
    private var discoveryActive = false

    // 追蹤 receiver 註冊狀態，避免 onDestroy 對未註冊 receiver 呼叫 unregister
    private var receiverRegistered = false
    private val advertisePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // Discoverability is optional for scanning and existing paired connections.
        beginDiscovery(granted)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_select_device)

        // 缺少藍牙硬體 / 權限被使用者撤銷時，避免後續 bondedDevices 觸發 SecurityException
        if (btAdapter == null) {
            Toast.makeText(this, R.string.toast_bt_not_supported, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (!hasBluetoothPermissions()) {
            Toast.makeText(this, R.string.toast_bt_permission_missing, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        // 初始化 UI
        btnScan = findViewById(R.id.btnScan)
        progressBar = findViewById(R.id.progressBar)
        listPaired = findViewById(R.id.listPaired)
        listAvailable = findViewById(R.id.listAvailable)
        textAvailable = findViewById(R.id.textAvailable)

        // 設定 Adapter
        pairedAdapter = deviceAdapter(pairedDevicesList)
        listPaired.adapter = pairedAdapter

        availableAdapter = deviceAdapter(availableDevicesList)
        listAvailable.adapter = availableAdapter

        // 顯示已配對裝置
        showPairedDevices()

        // 按鈕：開始掃描
        btnScan.setOnClickListener {
            startDiscovery()
        }

        // 點擊事件：已配對裝置 (直接連線)
        listPaired.setOnItemClickListener { _, _, position, _ ->
            val item = pairedDevicesList[position]
            if (item !is DeviceListItem.Device) {
                Toast.makeText(this, R.string.toast_no_paired_devices, Toast.LENGTH_SHORT).show()
                return@setOnItemClickListener
            }
            val address = item.bluetoothDevice.address
            // 選定後立即停止掃描，省電並避免 SDP 衝突
            safeCancelDiscovery()
            returnResult(address)
        }

        // 點擊事件：新裝置 (進行配對)
        listAvailable.setOnItemClickListener { _, _, position, _ ->
            if (pendingPairAddress != null) {
                Toast.makeText(this, R.string.toast_pairing_in_progress, Toast.LENGTH_SHORT).show()
                return@setOnItemClickListener
            }
            val item = availableDevicesList[position] as? DeviceListItem.Device
                ?: return@setOnItemClickListener
            val device = item.bluetoothDevice
            val address = device.address

            // 配對前先停止掃描，避免干擾 SDP / page scan
            safeCancelDiscovery()
            val targetLabel = safeDeviceName(device)?.takeIf { it.isNotEmpty() } ?: address
            Toast.makeText(this, getString(R.string.toast_pairing_with, targetLabel), Toast.LENGTH_SHORT).show()
            setPairingUi(true, address)
            try {
                if (!device.createBond()) {
                    Toast.makeText(this, R.string.toast_cannot_start_pairing, Toast.LENGTH_SHORT).show()
                    setPairingUi(false, null)
                }
            } catch (e: SecurityException) {
                Toast.makeText(this, getString(R.string.toast_pairing_failed_reason, e.message), Toast.LENGTH_SHORT).show()
                setPairingUi(false, null)
            }
        }

        // 註冊廣播接收器 (監聽掃描結果 & 配對狀態)
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        }
        try {
            ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            receiverRegistered = true
        } catch (e: SecurityException) {
            Toast.makeText(this, getString(R.string.toast_register_events_failed, e.message), Toast.LENGTH_SHORT).show()
        }
        restoreSelectionState(savedInstanceState)
    }

    private fun hasBluetoothPermissions(): Boolean = BluetoothPermissions.hasUiPermissions(this)

    private fun safeIsDiscovering(): Boolean = try {
        btAdapter?.isDiscovering == true
    } catch (_: SecurityException) {
        false
    }

    private fun safeCancelDiscovery() {
        try {
            if (btAdapter?.isDiscovering == true) btAdapter.cancelDiscovery()
        } catch (e: SecurityException) {
            Log.w("SelectDeviceActivity", "Cancel discovery permission revoked", e)
        }
    }

    private fun safeDeviceName(device: BluetoothDevice): String? = try {
        device.name
    } catch (_: SecurityException) {
        null
    }

    private fun safeBondState(device: BluetoothDevice): Int? = try {
        device.bondState
    } catch (_: SecurityException) {
        null
    }

    private fun safeDeviceClass(device: BluetoothDevice): Int? = try {
        device.bluetoothClass?.deviceClass
    } catch (_: SecurityException) {
        null
    }

    private fun showPairedDevices() {
        pairedDevicesList.clear()
        val pairedDevices = try {
            btAdapter?.bondedDevices
        } catch (e: SecurityException) {
            Log.w("SelectDeviceActivity", "Bonded devices permission revoked", e)
            Toast.makeText(this, R.string.toast_bt_permission_missing, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (!pairedDevices.isNullOrEmpty()) {
            for (device in pairedDevices) {
                pairedDevicesList.add(DeviceListItem.Device(device, formatDeviceLabel(safeDeviceName(device), device.address)))
            }
        } else {
            pairedDevicesList.add(DeviceListItem.Empty(getString(R.string.toast_no_paired_devices)))
        }
        pairedAdapter.notifyDataSetChanged()
    }

    private fun deviceAdapter(items: ArrayList<DeviceListItem>): ArrayAdapter<DeviceListItem> =
        object : ArrayAdapter<DeviceListItem>(this, android.R.layout.simple_list_item_1, items) {
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                return super.getView(position, convertView, parent).also { view ->
                    (view as TextView).text = getItem(position)?.label ?: ""
                }
            }
        }

    private fun formatDeviceLabel(name: String?, address: String): CharSequence {
        val displayName = if (name.isNullOrEmpty()) getString(R.string.device_unknown) else name
        val sb = SpannableStringBuilder()
        val nameStart = sb.length
        sb.append(displayName)
        sb.setSpan(
            ForegroundColorSpan(ContextCompat.getColor(this, R.color.ui_text_primary)),
            nameStart, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        sb.append("\n")
        val addrStart = sb.length
        sb.append(address)
        sb.setSpan(
            ForegroundColorSpan(ContextCompat.getColor(this, R.color.start_gradient)),
            addrStart, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        return sb
    }

    private fun startDiscovery() {
        // 1. 確保藍牙開啟
        val enabled = try { btAdapter?.isEnabled == true }
        catch (e: SecurityException) { false }
        if (!enabled) {
            Toast.makeText(this, R.string.toast_enable_bluetooth_first, Toast.LENGTH_SHORT).show()
            return
        }

        // 2. 確保有權限
        if (!hasBluetoothPermissions()) {
            Toast.makeText(this, R.string.toast_scan_permission_missing, Toast.LENGTH_SHORT).show()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED) {
            advertisePermission.launch(Manifest.permission.BLUETOOTH_ADVERTISE)
            return
        }
        beginDiscovery(true)
    }

    private fun beginDiscovery(discoverable: Boolean) {
        if (!hasBluetoothPermissions()) return
        // 3. ✅ 讓手機可被發現 (這對 HID 配對非常重要！)
        //    當電腦要配對手機時，需要手機處於可被發現狀態
        val discoverableIntent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
            putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 60)
        }
        if (discoverable) {
            try { startActivity(discoverableIntent) }
            catch (e: SecurityException) { Log.w("SelectDevice", "Discoverability permission revoked", e) }
            catch (e: ActivityNotFoundException) { Log.w("SelectDevice", "Discoverability unavailable", e) }
        }

        // 4. 停止舊的掃描
        // 5. 清空舊的搜尋結果
        availableDevicesList.clear()
        availableAdapter.notifyDataSetChanged()

        // 6. 開始新的掃描
        val started = try {
            if (btAdapter?.isDiscovering == true) btAdapter.cancelDiscovery()
            btAdapter?.startDiscovery() == true
        }
        catch (e: SecurityException) {
            Log.w("SelectDevice", "Scan permission revoked", e)
            false
        }
        if (!started) {
            discoveryActive = false
            updateSelectionUi()
            Toast.makeText(this, R.string.toast_scan_failed, Toast.LENGTH_SHORT).show()
            return
        }

        // 7. 更新 UI
        discoveryActive = true
        updateSelectionUi()
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    val device: BluetoothDevice? = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    device?.let {
                        val bondState = safeBondState(it) ?: return@let
                        // 過濾掉已配對的
                        if (bondState != BluetoothDevice.BOND_BONDED) {
                            val address = it.address
                            // 避免重複加入
                            if (availableDevicesList.none { item ->
                                    item is DeviceListItem.Device && item.bluetoothDevice.address == address
                                }
                            ) {
                                availableDevicesList.add(DeviceListItem.Device(it, formatDeviceLabel(safeDeviceName(it), address)))
                                availableAdapter.notifyDataSetChanged()
                            }
                        }
                    }
                }
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                    val wasDiscovering = discoveryActive
                    discoveryActive = false
                    updateSelectionUi()
                    if (wasDiscovering && availableDevicesList.isEmpty()) {
                        Toast.makeText(context, R.string.toast_no_new_devices, Toast.LENGTH_SHORT).show()
                    }
                }
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val device: BluetoothDevice? = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)

                    when (pairingEventAction(pendingPairAddress, device?.address, state, device?.let(::safeDeviceClass))) {
                        PairingEventAction.COMPLETE -> completePairing(requireNotNull(device))
                        PairingEventAction.REFRESH -> showPairedDevices()
                        PairingEventAction.CANCEL -> {
                            Toast.makeText(context, R.string.toast_pairing_failed_cancelled, Toast.LENGTH_SHORT).show()
                            setPairingUi(false, null)
                        }
                        PairingEventAction.IGNORE -> Unit
                    }
                }
            }
        }
    }

    private fun setPairingUi(pairing: Boolean, address: String?) {
        pendingPairAddress = if (pairing) address else null
        if (pairing) discoveryActive = false
        updateSelectionUi()
    }

    private fun updateSelectionUi() {
        val pairing = pendingPairAddress != null
        listAvailable.isEnabled = !pairing
        listPaired.isEnabled = !pairing
        btnScan.isEnabled = !pairing && !discoveryActive
        progressBar.visibility = if (pairing || discoveryActive) View.VISIBLE else View.GONE
        btnScan.setText(when {
            pairing -> R.string.status_pairing
            discoveryActive -> R.string.status_scanning
            else -> R.string.action_scan_devices
        })
        textAvailable.setText(if (pairing) R.string.status_pairing_pin else R.string.title_available_devices)
    }

    private fun completePairing(device: BluetoothDevice) {
        val targetLabel = safeDeviceName(device)?.takeIf { it.isNotEmpty() } ?: device.address
        Toast.makeText(this, getString(R.string.toast_pairing_success, targetLabel), Toast.LENGTH_LONG).show()
        showPairedDevices()
        returnResult(device.address)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PENDING_PAIR, pendingPairAddress)
        outState.putStringArrayList(STATE_FOUND_DEVICES, ArrayList(availableDevicesList.mapNotNull {
            (it as? DeviceListItem.Device)?.bluetoothDevice?.address
        }))
        outState.putBoolean(STATE_DISCOVERY_ACTIVE, discoveryActive)
    }

    private fun restoreSelectionState(savedState: Bundle?) {
        if (savedState == null) return
        savedState.getStringArrayList(STATE_FOUND_DEVICES).orEmpty().distinct().forEach { address ->
            val device = try { btAdapter?.getRemoteDevice(address) }
            catch (e: IllegalArgumentException) { null }
            if (device != null) {
                availableDevicesList.add(DeviceListItem.Device(device, formatDeviceLabel(safeDeviceName(device), address)))
            }
        }
        availableAdapter.notifyDataSetChanged()

        val pending = savedState.getString(STATE_PENDING_PAIR)
        if (pending != null) {
            val device = try { btAdapter?.getRemoteDevice(pending) }
            catch (e: IllegalArgumentException) { null }
            val bondState = device?.let(::safeBondState)
            if (bondState != null) {
                when (restoredPairingAction(bondState)) {
                    RestoredPairingAction.COMPLETE -> { completePairing(device); return }
                    RestoredPairingAction.WAIT -> { setPairingUi(true, pending); return }
                    RestoredPairingAction.CANCEL -> {
                        Toast.makeText(this, R.string.toast_pairing_failed_cancelled, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        discoveryActive = restoreDiscovery(
            savedState.getBoolean(STATE_DISCOVERY_ACTIVE),
            safeIsDiscovering(),
            pendingPairing = false,
        )
        updateSelectionUi()
    }

    private fun returnResult(address: String) {
        // 停止掃描
        safeCancelDiscovery()
        val resultIntent = Intent()
        resultIntent.putExtra("DEVICE_ADDRESS", address)
        setResult(RESULT_OK, resultIntent)
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        // Leaving without a selection returns to an immediate reconnect; an ongoing
        // discovery would compete with its page scan for up to ~12 seconds.
        if (!isChangingConfigurations) {
            safeCancelDiscovery()
        }
        if (receiverRegistered) {
            try {
                unregisterReceiver(receiver)
            } catch (e: IllegalArgumentException) {
                Log.w("SelectDeviceActivity", "Bluetooth receiver 已解除註冊", e)
            }
            receiverRegistered = false
        }
    }

    private companion object {
        const val STATE_PENDING_PAIR = "pending_pair_address"
        const val STATE_FOUND_DEVICES = "found_device_addresses"
        const val STATE_DISCOVERY_ACTIVE = "discovery_active"
    }
}
