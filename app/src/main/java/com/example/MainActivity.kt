package com.example

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.databinding.ActivityMainBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: VoiceBoomViewModel by viewModels()

    private enum class PendingAction {
        NONE,
        START_LIVE_BOOM,
        START_RECORDING,
        OPEN_BLUETOOTH
    }

    private var pendingAction: PendingAction = PendingAction.NONE

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        viewModel.refreshBluetoothStatus()
        val action = pendingAction
        pendingAction = PendingAction.NONE

        when (action) {
            PendingAction.START_LIVE_BOOM -> {
                if (viewModel.hasRecordAudioPermission() && viewModel.hasBluetoothPermissions()) {
                    proceedWithLiveBoom()
                } else {
                    showPermissionDeniedSnackbar()
                }
            }

            PendingAction.START_RECORDING -> {
                if (viewModel.hasRecordAudioPermission()) {
                    viewModel.startRecording()
                } else {
                    showPermissionDeniedSnackbar()
                }
            }

            PendingAction.OPEN_BLUETOOTH -> {
                if (viewModel.hasBluetoothPermissions()) {
                    handleBluetoothButtonClick()
                } else {
                    showPermissionDeniedSnackbar()
                }
            }

            PendingAction.NONE -> Unit
        }
    }

    private val enableBluetoothLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        viewModel.refreshBluetoothStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyEdgeToEdgeInsets()
        setupControls()
        observeViewModel()
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshBluetoothStatus()
    }

    private fun applyEdgeToEdgeInsets() {
        val basePaddingStart = binding.rootContainer.paddingStart
        val basePaddingTop = binding.rootContainer.paddingTop
        val basePaddingEnd = binding.rootContainer.paddingEnd
        val basePaddingBottom = binding.rootContainer.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.rootContainer.updatePadding(
                left = basePaddingStart + systemBars.left,
                top = basePaddingTop + systemBars.top,
                right = basePaddingEnd + systemBars.right,
                bottom = basePaddingBottom + systemBars.bottom
            )
            insets
        }
    }

    private fun setupControls() {
        binding.txtGainValue.text = getString(R.string.gain_value_format, 1.0f)
        binding.sliderGain.addOnChangeListener { _, value, _ ->
            viewModel.setMicGain(value)
            binding.txtGainValue.text = getString(R.string.gain_value_format, value)
        }

        binding.btnBluetooth.setOnClickListener {
            handleBluetoothButtonClick()
        }

        binding.btnLive.setOnClickListener {
            if (viewModel.isLive.value) {
                viewModel.stopLiveBoom()
            } else {
                requestLiveBoomWithPermissions()
            }
        }

        binding.btnRecord.setOnClickListener {
            if (viewModel.isRecording.value) {
                viewModel.stopRecording()
            } else {
                requestRecordingWithPermissions()
            }
        }

        binding.btnPlayRecording.setOnClickListener {
            viewModel.togglePlayback()
        }

        binding.btnShareRecording.setOnClickListener {
            shareSavedRecording()
        }
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.bluetoothStatus.collect { status ->
                        renderBluetoothStatus(status)
                    }
                }
                launch {
                    viewModel.isLive.collect { isLive ->
                        renderLiveState(isLive, viewModel.bluetoothStatus.value)
                        updateKeepScreenOn()
                    }
                }
                launch {
                    viewModel.isRecording.collect { isRecording ->
                        renderRecordingState(isRecording, viewModel.recordingElapsedSec.value)
                        updateKeepScreenOn()
                    }
                }
                launch {
                    viewModel.recordingElapsedSec.collect { sec ->
                        if (viewModel.isRecording.value) {
                            renderRecordingState(true, sec)
                        }
                    }
                }
                launch {
                    viewModel.micLevel.collect { level ->
                        binding.progressMicLevel.setProgress((level * 100).toInt(), true)
                    }
                }
                launch {
                    viewModel.savedFilePath.collect { path ->
                        if (!path.isNullOrBlank()) {
                            binding.layoutPlaybackRow.visibility = View.VISIBLE
                            if (!viewModel.isRecording.value) {
                                binding.txtRecordInfo.text =
                                    getString(R.string.recording_saved, VoiceBoomAudioEngine.RECORDING_FILE_NAME)
                            }
                        } else {
                            binding.layoutPlaybackRow.visibility = View.GONE
                        }
                    }
                }
                launch {
                    viewModel.isPlayingBack.collect { playing ->
                        if (playing) {
                            binding.btnPlayRecording.text = getString(R.string.btn_stop_playback)
                            binding.btnPlayRecording.setIconResource(R.drawable.ic_stop)
                        } else {
                            binding.btnPlayRecording.text = getString(R.string.btn_play_recording)
                            binding.btnPlayRecording.setIconResource(R.drawable.ic_play)
                        }
                    }
                }
                launch {
                    viewModel.errorMessage.collect { message ->
                        if (!message.isNullOrBlank()) {
                            Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG).show()
                            viewModel.clearError()
                        }
                    }
                }
            }
        }
    }

    private fun updateKeepScreenOn() {
        binding.root.keepScreenOn = viewModel.isLive.value || viewModel.isRecording.value
    }

    private fun renderBluetoothStatus(status: BluetoothStatus) {
        val yellow = ContextCompat.getColor(this, R.color.boom_yellow)
        val green = ContextCompat.getColor(this, R.color.boom_green)
        val gray = ContextCompat.getColor(this, R.color.boom_text_secondary)
        val red = ContextCompat.getColor(this, R.color.boom_red)

        when (status) {
            is BluetoothStatus.Connected -> {
                binding.txtStatus.text = getString(R.string.status_connected_device, status.deviceName)
                binding.txtStatus.setTextColor(green)
                binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(green)
                binding.btnBluetooth.text = getString(R.string.btn_bluetooth_manage)
            }

            BluetoothStatus.NotConnected -> {
                binding.txtStatus.text = getString(R.string.status_not_connected)
                binding.txtStatus.setTextColor(ContextCompat.getColor(this, R.color.boom_text_primary))
                binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(gray)
                binding.btnBluetooth.text = getString(R.string.btn_bluetooth_connect)
            }

            BluetoothStatus.BluetoothOff -> {
                binding.txtStatus.text = getString(R.string.status_bluetooth_off)
                binding.txtStatus.setTextColor(yellow)
                binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(yellow)
                binding.btnBluetooth.text = getString(R.string.btn_bluetooth_connect)
            }

            BluetoothStatus.PermissionRequired -> {
                binding.txtStatus.text = getString(R.string.status_permission_needed)
                binding.txtStatus.setTextColor(yellow)
                binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(yellow)
                binding.btnBluetooth.text = getString(R.string.btn_bluetooth_connect)
            }

            BluetoothStatus.Unsupported -> {
                binding.txtStatus.text = getString(R.string.status_not_connected)
                binding.txtStatus.setTextColor(red)
                binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(red)
                binding.btnBluetooth.text = getString(R.string.btn_bluetooth_connect)
            }
        }

        renderLiveState(viewModel.isLive.value, status)
    }

    private fun renderLiveState(isLive: Boolean, btStatus: BluetoothStatus) {
        val yellow = ContextCompat.getColor(this, R.color.boom_yellow)
        val onYellow = ContextCompat.getColor(this, R.color.boom_on_yellow)
        val red = ContextCompat.getColor(this, R.color.boom_red)
        val white = ContextCompat.getColor(this, R.color.white)
        val strokeDefault = ContextCompat.getColor(this, R.color.boom_stroke)
        val secondary = ContextCompat.getColor(this, R.color.boom_text_secondary)

        if (isLive) {
            binding.btnLive.text = getString(R.string.btn_stop_boom)
            binding.btnLive.backgroundTintList = ColorStateList.valueOf(red)
            binding.btnLive.setTextColor(white)
            binding.btnLive.iconTint = ColorStateList.valueOf(white)
            binding.btnLive.setIconResource(R.drawable.ic_stop)
            binding.cardLiveBoom.strokeColor = red
            binding.txtLiveHint.setTextColor(yellow)
            binding.txtLiveHint.text = if (btStatus is BluetoothStatus.Connected) {
                getString(R.string.live_hint_active, btStatus.deviceName)
            } else {
                getString(R.string.live_hint_active_phone)
            }
        } else {
            binding.btnLive.text = getString(R.string.btn_live_boom)
            binding.btnLive.backgroundTintList = ColorStateList.valueOf(yellow)
            binding.btnLive.setTextColor(onYellow)
            binding.btnLive.iconTint = ColorStateList.valueOf(onYellow)
            binding.btnLive.setIconResource(R.drawable.ic_mic)
            binding.cardLiveBoom.strokeColor = strokeDefault
            binding.txtLiveHint.setTextColor(secondary)
            binding.txtLiveHint.text = getString(R.string.live_hint_ready)
        }
    }

    private fun renderRecordingState(isRecording: Boolean, elapsedSec: Long) {
        val red = ContextCompat.getColor(this, R.color.boom_red)
        val elevated = ContextCompat.getColor(this, R.color.boom_surface_elevated)
        val white = ContextCompat.getColor(this, R.color.white)
        val primaryText = ContextCompat.getColor(this, R.color.boom_text_primary)
        val secondary = ContextCompat.getColor(this, R.color.boom_text_secondary)
        val strokeDefault = ContextCompat.getColor(this, R.color.boom_stroke)

        if (isRecording) {
            binding.btnRecord.text = getString(R.string.btn_stop_record_boom)
            binding.btnRecord.backgroundTintList = ColorStateList.valueOf(red)
            binding.btnRecord.setTextColor(white)
            binding.btnRecord.iconTint = ColorStateList.valueOf(white)
            binding.btnRecord.setIconResource(R.drawable.ic_stop)
            binding.cardRecorder.strokeColor = red

            val mins = elapsedSec / 60L
            val secs = elapsedSec % 60L
            val timeStr = String.format(Locale.US, "%02d:%02d", mins, secs)
            binding.txtRecordInfo.text = getString(R.string.recording_active, timeStr)
            binding.txtRecordInfo.setTextColor(red)
        } else {
            binding.btnRecord.text = getString(R.string.btn_record_voice_boom)
            binding.btnRecord.backgroundTintList = ColorStateList.valueOf(elevated)
            binding.btnRecord.setTextColor(primaryText)
            binding.btnRecord.iconTint = ColorStateList.valueOf(red)
            binding.btnRecord.setIconResource(R.drawable.ic_record)
            binding.cardRecorder.strokeColor = strokeDefault

            val savedPath = viewModel.savedFilePath.value
            binding.txtRecordInfo.setTextColor(secondary)
            binding.txtRecordInfo.text = if (!savedPath.isNullOrBlank()) {
                getString(R.string.recording_saved, VoiceBoomAudioEngine.RECORDING_FILE_NAME)
            } else {
                getString(R.string.recording_ready)
            }
        }
    }

    private fun requestLiveBoomWithPermissions() {
        val needed = buildList {
            if (!viewModel.hasRecordAudioPermission()) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !viewModel.hasBluetoothPermissions()) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
                add(Manifest.permission.BLUETOOTH_SCAN)
            }
        }

        if (needed.isNotEmpty()) {
            pendingAction = PendingAction.START_LIVE_BOOM
            permissionLauncher.launch(needed.toTypedArray())
            return
        }

        proceedWithLiveBoom()
    }

    private fun proceedWithLiveBoom() {
        viewModel.refreshBluetoothStatus()
        if (viewModel.bluetoothStatus.value !is BluetoothStatus.Connected) {
            Snackbar.make(binding.root, R.string.error_bt_required_for_live, Snackbar.LENGTH_LONG)
                .setAction(R.string.btn_bluetooth_connect) {
                    handleBluetoothButtonClick()
                }
                .show()
            return
        }
        viewModel.startLiveBoom()
    }

    private fun requestRecordingWithPermissions() {
        if (!viewModel.hasRecordAudioPermission()) {
            pendingAction = PendingAction.START_RECORDING
            permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            return
        }
        viewModel.startRecording()
    }

    private fun handleBluetoothButtonClick() {
        if (!viewModel.isBluetoothSupported()) {
            Snackbar.make(binding.root, R.string.error_no_bluetooth, Snackbar.LENGTH_LONG).show()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !viewModel.hasBluetoothPermissions()) {
            pendingAction = PendingAction.OPEN_BLUETOOTH
            permissionLauncher.launch(
                arrayOf(
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_SCAN
                )
            )
            return
        }

        if (!viewModel.isBluetoothEnabled()) {
            val enableIntent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
            enableBluetoothLauncher.launch(enableIntent)
            return
        }

        showPairedSpeakersDialog()
    }

    private fun showPairedSpeakersDialog() {
        val speakers = viewModel.getPairedSpeakers()
        if (speakers.isEmpty()) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dialog_speakers_title)
                .setMessage(R.string.dialog_speakers_empty)
                .setPositiveButton(R.string.dialog_open_bt_settings) { _, _ ->
                    openBluetoothSettings()
                }
                .setNegativeButton(R.string.dialog_close, null)
                .show()
            return
        }

        val labels = speakers.map { speaker ->
            val tag = if (speaker.isConnected) {
                getString(R.string.speaker_connected_tag)
            } else {
                getString(R.string.speaker_paired_tag)
            }
            "${speaker.name}\n$tag"
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_speakers_title)
            .setItems(labels) { _, _ ->
                openBluetoothSettings()
            }
            .setPositiveButton(R.string.dialog_open_bt_settings) { _, _ ->
                openBluetoothSettings()
            }
            .setNegativeButton(R.string.dialog_close, null)
            .show()
    }

    private fun openBluetoothSettings() {
        startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
    }

    private fun shareSavedRecording() {
        val uri = viewModel.getShareUri() ?: return
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "audio/mpeg"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(shareIntent, getString(R.string.share_chooser_title)))
    }

    private fun showPermissionDeniedSnackbar() {
        Snackbar.make(binding.root, R.string.permission_denied, Snackbar.LENGTH_LONG)
            .setAction(R.string.action_app_settings) {
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", packageName, null)
                }
                startActivity(intent)
            }
            .show()
    }
}
