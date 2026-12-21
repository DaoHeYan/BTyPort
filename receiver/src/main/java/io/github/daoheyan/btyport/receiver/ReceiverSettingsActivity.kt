package io.github.daoheyan.btyport.receiver

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.github.daoheyan.btyport.receiver.bluetooth.SppReceiverService
import io.github.daoheyan.btyport.receiver.bluetooth.ReceiverAllowList
import io.github.daoheyan.btyport.receiver.bluetooth.ReceiverListeningStore
import io.github.daoheyan.btyport.receiver.databinding.ActivityReceiverSettingsBinding
import io.github.daoheyan.btyport.receiver.ime.BTyPortReceiverImeService
import io.github.daoheyan.btyport.receiver.ime.ReceiverImeState
import io.github.daoheyan.btyport.receiver.state.ReceiverConnectionStatus
import io.github.daoheyan.btyport.receiver.state.EditorAvailability
import io.github.daoheyan.btyport.receiver.state.ReceiverStateStore
import io.github.daoheyan.btyport.receiver.state.ReceiverUiState
import java.util.Locale
import kotlinx.coroutines.launch
import org.xmlpull.v1.XmlPullParser

class ReceiverSettingsActivity : AppCompatActivity() {
    private lateinit var binding: ActivityReceiverSettingsBinding

    private val bluetoothPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        renderPermissionState()
        if (granted) {
            renderPairedDeviceState()
            SppReceiverService.startAutomaticallyIfConfigured(this)
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        renderPermissionState()
        if (granted) SppReceiverService.refreshNotification()
    }

    private val appSettingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        renderPermissionState()
        renderPairedDeviceState()
        SppReceiverService.startAutomaticallyIfConfigured(this)
        if (hasNotificationPermission()) SppReceiverService.refreshNotification()
    }

    private val languageOptions: List<Pair<String, String>> by lazy {
        buildList {
            add("" to getString(R.string.language_system))
            localeConfigTags().forEach { tag -> add(tag to languageLabel(tag)) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityReceiverSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupLanguageSpinner()

        binding.buttonGrantPermission.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }
        binding.buttonOpenAppSettings.setOnClickListener {
            appSettingsLauncher.launch(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null),
                ),
            )
        }
        binding.buttonGrantNotificationPermission.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        binding.buttonOpenBluetoothSettings.setOnClickListener {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        }
        binding.buttonManageAllowlist.setOnClickListener { showAllowList() }
        binding.buttonStartReceiver.setOnClickListener { SppReceiverService.start(this) }
        binding.buttonOpenImeSettings.setOnClickListener {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }
        binding.buttonChooseIme.setOnClickListener {
            getSystemService(InputMethodManager::class.java).showInputMethodPicker()
        }
        binding.buttonSwitchIme.setOnClickListener {
            getSystemService(InputMethodManager::class.java).showInputMethodPicker()
        }
        binding.buttonFocusTestInput.setOnClickListener {
            focusTestInput()
        }
        binding.buttonClearTestInput.setOnClickListener {
            binding.testInput.text?.clear()
            focusTestInput()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ReceiverStateStore.state.collect(::renderReceiverState)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        renderPermissionState()
        renderImeState()
        renderPairedDeviceState()
        SppReceiverService.startAutomaticallyIfConfigured(this)
        if (hasNotificationPermission()) SppReceiverService.refreshNotification()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            renderImeState()
            SppReceiverService.startAutomaticallyIfConfigured(this)
        }
    }

    private fun hasBluetoothPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH_CONNECT,
            ) == PackageManager.PERMISSION_GRANTED

    private fun renderPermissionState() {
        val granted = hasBluetoothPermission()
        binding.permissionStatus.setText(
            if (granted) R.string.permission_granted else R.string.permission_missing,
        )
        binding.buttonGrantPermission.visibility = if (granted) View.GONE else View.VISIBLE
        val supportsNotificationPermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        val notificationGranted = hasNotificationPermission()
        binding.buttonOpenAppSettings.visibility =
            if (!granted || (supportsNotificationPermission && !notificationGranted)) {
                View.VISIBLE
            } else {
                View.GONE
            }
        binding.notificationPermissionStatus.visibility =
            if (supportsNotificationPermission) View.VISIBLE else View.GONE
        binding.notificationPermissionStatus.setText(
            if (notificationGranted) {
                R.string.notification_permission_granted
            } else {
                R.string.notification_permission_optional
            },
        )
        binding.buttonGrantNotificationPermission.visibility =
            if (supportsNotificationPermission && !notificationGranted) View.VISIBLE else View.GONE
    }

    private fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun showAllowList() {
        if (!hasBluetoothPermission()) return
        try {
            val devices = getSystemService(BluetoothManager::class.java).adapter
                ?.bondedDevices.orEmpty().sortedBy { it.address }
            val store = ReceiverAllowList(this)
            // Include saved but currently unpaired addresses so they can be revoked too.
            val names = devices.associate { it.address to (it.name ?: it.address) }
            val addresses = (names.keys + store.addresses()).sorted()
            val selected = store.addresses().toMutableSet()
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.action_manage_allowlist)
                .setMultiChoiceItems(
                    addresses.map { address ->
                        "${names[address] ?: getString(R.string.allowlist_unpaired)}\n$address"
                    }.toTypedArray(),
                    addresses.map(store::contains).toBooleanArray(),
                ) { _, index, checked ->
                    if (checked) selected.add(addresses[index]) else selected.remove(addresses[index])
                }
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    store.replace(selected)
                    renderPairedDeviceState()
                    SppReceiverService.startAutomaticallyIfConfigured(this)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        } catch (_: SecurityException) {
            renderPermissionState()
        }
    }

    @SuppressLint("MissingPermission")
    private fun renderPairedDeviceState() {
        binding.buttonManageAllowlist.isEnabled = hasBluetoothPermission()
        if (!hasBluetoothPermission()) {
            binding.pairedDevicePolicyStatus.setText(R.string.paired_device_permission_required)
            return
        }

        val adapter = getSystemService(BluetoothManager::class.java).adapter
        val bondedCount = try {
            adapter?.bondedDevices?.count { ReceiverAllowList(this).contains(it.address) } ?: 0
        } catch (_: SecurityException) {
            0
        }
        binding.pairedDevicePolicyStatus.text = if (bondedCount == 0) {
            getString(R.string.allowlist_empty)
        } else {
            getString(R.string.paired_device_count, bondedCount)
        }
    }

    private fun renderReceiverState(state: ReceiverUiState) {
        val explicitlyStopped = !ReceiverListeningStore(this).automaticStartAllowed
        binding.buttonStartReceiver.visibility = if (explicitlyStopped) View.VISIBLE else View.GONE
        binding.receiverStatus.text = when (state.connectionStatus) {
            ReceiverConnectionStatus.STOPPED -> getString(
                if (explicitlyStopped) R.string.receiver_paused else R.string.receiver_stopped,
            )
            ReceiverConnectionStatus.STARTING -> getString(R.string.receiver_starting)
            ReceiverConnectionStatus.NEEDS_PERMISSION -> getString(R.string.receiver_needs_permission)
            ReceiverConnectionStatus.NEEDS_BLUETOOTH -> getString(R.string.receiver_needs_bluetooth)
            ReceiverConnectionStatus.NEEDS_PAIRED_DEVICE -> getString(R.string.receiver_needs_paired_device)
            ReceiverConnectionStatus.NEEDS_INPUT_METHOD -> getString(R.string.receiver_needs_input_method)
            ReceiverConnectionStatus.BLUETOOTH_UNAVAILABLE -> getString(R.string.receiver_unavailable)
            ReceiverConnectionStatus.LISTENING -> getString(R.string.receiver_listening)
            ReceiverConnectionStatus.HANDSHAKING -> getString(
                R.string.receiver_handshaking,
                state.peerLabel.orEmpty(),
            )
            ReceiverConnectionStatus.CONNECTED -> getString(
                R.string.receiver_connected,
                state.peerLabel.orEmpty(),
            )
            ReceiverConnectionStatus.ERROR -> getString(R.string.receiver_error)
        }
        binding.connectedDeviceStatus.text = when (state.connectionStatus) {
            ReceiverConnectionStatus.HANDSHAKING -> getString(
                R.string.connected_device_handshaking,
                state.peerLabel.orEmpty(),
            )
            ReceiverConnectionStatus.CONNECTED -> getString(
                R.string.connected_device_connected,
                state.peerLabel.orEmpty(),
            )
            else -> getString(R.string.connected_device_none)
        }
        binding.editorStatus.setText(
            when (state.editorAvailability) {
                EditorAvailability.NONE -> R.string.editor_status_none
                EditorAvailability.READY -> R.string.editor_status_ready
                EditorAvailability.SENSITIVE -> R.string.editor_status_sensitive
            },
        )
    }

    private fun focusTestInput() {
        binding.testInput.requestFocus()
        binding.testInput.setSelection(binding.testInput.text?.length ?: 0)
        binding.testInput.post {
            getSystemService(InputMethodManager::class.java).showSoftInput(
                binding.testInput,
                InputMethodManager.SHOW_IMPLICIT,
            )
        }
    }

    private fun renderImeState() {
        val enabled = isReceiverImeEnabled()
        val current = isReceiverImeCurrent()

        binding.imeStatus.setText(
            when {
                current -> R.string.ime_status_current
                enabled -> R.string.ime_status_enabled
                else -> R.string.ime_status_disabled
            },
        )
    }

    private fun isReceiverImeEnabled(): Boolean {
        val receiverComponent = receiverImeComponent()
        return getSystemService(InputMethodManager::class.java).enabledInputMethodList.any { info ->
            ComponentName(info.packageName, info.serviceName) == receiverComponent
        }
    }

    private fun isReceiverImeCurrent(): Boolean {
        return ReceiverImeState.isCurrent(this)
    }

    private fun receiverImeComponent(): ComponentName =
        ComponentName(this, BTyPortReceiverImeService::class.java)

    private fun setupLanguageSpinner() {
        val labels = languageOptions.map { (_, label) -> label }
        binding.spinnerLanguage.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            labels,
        )
        val optionTags = languageOptions.map { it.first }
        val matchedIndex = ReceiverLocales.matchOptionIndex(currentAppliedTag(), optionTags)
        // Backfill cold-start preference for pre-API 33 users upgrading from older versions.
        ReceiverLocales.savePreferredTag(this, optionTags[matchedIndex])
        binding.spinnerLanguage.setSelection(matchedIndex, false)
        binding.spinnerLanguage.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position != ReceiverLocales.matchOptionIndex(currentAppliedTag(), optionTags)) {
                    val selectedTag = languageOptions[position].first
                    ReceiverLocales.savePreferredTag(this@ReceiverSettingsActivity, selectedTag)
                    val locales = if (selectedTag.isEmpty()) {
                        LocaleListCompat.getEmptyLocaleList()
                    } else {
                        LocaleListCompat.forLanguageTags(selectedTag)
                    }
                    AppCompatDelegate.setApplicationLocales(locales)
                    SppReceiverService.refreshNotification()
                    BTyPortReceiverImeService.refreshLocale()
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun currentAppliedTag(): String =
        AppCompatDelegate.getApplicationLocales()
            .takeUnless { it.isEmpty }?.get(0)?.toLanguageTag() ?: ""

    private fun localeConfigTags(): List<String> {
        val parser = resources.getXml(R.xml.locales_config)
        val tags = mutableListOf<String>()
        try {
            while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG && parser.name == "locale") {
                    parser.getAttributeValue(ANDROID_NS, "name")?.let(tags::add)
                }
                parser.next()
            }
        } finally {
            parser.close()
        }
        return tags
    }

    @SuppressLint("DiscouragedApi")
    private fun languageLabel(tag: String): String {
        val resName = "lang_" + tag.lowercase(Locale.ROOT).replace('-', '_')
        val id = resources.getIdentifier(resName, "string", packageName)
        if (id != 0) return getString(id)
        val locale = Locale.forLanguageTag(tag)
        return locale.getDisplayName(locale).replaceFirstChar { it.titlecase(locale) }
    }

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    }

}
