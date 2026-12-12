package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed class BluetoothStatus {
    data object Unsupported : BluetoothStatus()
    data object PermissionRequired : BluetoothStatus()
    data object BluetoothOff : BluetoothStatus()
    data object NotConnected : BluetoothStatus()
    data class Connected(
        val deviceName: String,
        val outputDevice: AudioDeviceInfo?
    ) : BluetoothStatus()
}

data class PairedSpeakerItem(
    val name: String,
    val address: String,
    val isConnected: Boolean
)

class BluetoothSpeakerMonitor(context: Context) {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val bluetoothManager =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter

    private var a2dpProxy: BluetoothA2dp? = null
    private var isStarted = false

    private val _status = MutableStateFlow<BluetoothStatus>(BluetoothStatus.NotConnected)
    val status: StateFlow<BluetoothStatus> = _status.asStateFlow()

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile == BluetoothProfile.A2DP) {
                a2dpProxy = proxy as? BluetoothA2dp
                refreshStatus()
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.A2DP) {
                a2dpProxy = null
                refreshStatus()
            }
        }
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refreshStatus()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refreshStatus()
        }
    }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshStatus()
        }
    }

    fun start() {
        if (isStarted) {
            refreshStatus()
            return
        }
        isStarted = true

        audioManager.registerAudioDeviceCallback(audioDeviceCallback, null)

        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(btReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            appContext.registerReceiver(btReceiver, filter)
        }

        try {
            bluetoothAdapter?.getProfileProxy(appContext, profileListener, BluetoothProfile.A2DP)
        } catch (_: SecurityException) {
            // Handled via permission status
        }

        refreshStatus()
    }

    fun stop() {
        if (!isStarted) return
        isStarted = false

        audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
        try {
            appContext.unregisterReceiver(btReceiver)
        } catch (_: IllegalArgumentException) {
            // Already unregistered
        }
        a2dpProxy?.let { proxy ->
            try {
                bluetoothAdapter?.closeProfileProxy(BluetoothProfile.A2DP, proxy)
            } catch (_: Exception) {
                // Ignore
            }
        }
        a2dpProxy = null
    }

    fun hasBluetoothPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun isBluetoothSupported(): Boolean = bluetoothAdapter != null

    fun isBluetoothEnabled(): Boolean = bluetoothAdapter?.isEnabled == true

    @SuppressLint("MissingPermission")
    fun refreshStatus() {
        val adapter = bluetoothAdapter
        if (adapter == null) {
            _status.value = BluetoothStatus.Unsupported
            return
        }

        if (!hasBluetoothPermissions()) {
            _status.value = BluetoothStatus.PermissionRequired
            return
        }

        if (!adapter.isEnabled) {
            _status.value = BluetoothStatus.BluetoothOff
            return
        }

        val btOutput = findPreferredBluetoothOutput()
        val a2dpDeviceName = try {
            a2dpProxy?.connectedDevices?.firstOrNull()?.name
        } catch (_: SecurityException) {
            null
        }

        val audioDeviceName = btOutput?.productName?.toString()?.takeIf { it.isNotBlank() }
        val connectedName = a2dpDeviceName ?: audioDeviceName

        if (btOutput != null || a2dpDeviceName != null) {
            _status.value = BluetoothStatus.Connected(
                deviceName = connectedName ?: "Bluetooth Speaker",
                outputDevice = btOutput
            )
        } else {
            _status.value = BluetoothStatus.NotConnected
        }
    }

    fun findPreferredBluetoothOutput(): AudioDeviceInfo? {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val priorityTypes = buildList {
            add(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(AudioDeviceInfo.TYPE_BLE_SPEAKER)
                add(AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
        }
        for (type in priorityTypes) {
            val match = outputs.firstOrNull { it.type == type }
            if (match != null) return match
        }
        return null
    }

    fun findBuiltInMic(): AudioDeviceInfo? {
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        return inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
    }

    @SuppressLint("MissingPermission")
    fun getPairedAudioDevices(): List<PairedSpeakerItem> {
        val adapter = bluetoothAdapter ?: return emptyList()
        if (!hasBluetoothPermissions() || !adapter.isEnabled) return emptyList()

        val connectedAddresses = try {
            a2dpProxy?.connectedDevices?.map { it.address }?.toSet().orEmpty()
        } catch (_: SecurityException) {
            emptySet()
        }

        val activeOutputName = findPreferredBluetoothOutput()?.productName?.toString()

        return try {
            adapter.bondedDevices.orEmpty().map { device ->
                val name = device.name?.takeIf { it.isNotBlank() } ?: device.address
                val isConnected = connectedAddresses.contains(device.address) ||
                    (activeOutputName != null && activeOutputName == name)
                PairedSpeakerItem(
                    name = name,
                    address = device.address,
                    isConnected = isConnected
                )
            }.sortedByDescending { it.isConnected }
        } catch (_: SecurityException) {
            emptyList()
        }
    }
}
