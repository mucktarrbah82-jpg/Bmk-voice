package com.example

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.flow.StateFlow

class VoiceBoomViewModel(application: Application) : AndroidViewModel(application) {

    val bluetoothMonitor = BluetoothSpeakerMonitor(application)
    private val audioEngine = VoiceBoomAudioEngine(application, bluetoothMonitor)

    val bluetoothStatus: StateFlow<BluetoothStatus> = bluetoothMonitor.status
    val isLive: StateFlow<Boolean> = audioEngine.isLive
    val isRecording: StateFlow<Boolean> = audioEngine.isRecording
    val isPlayingBack: StateFlow<Boolean> = audioEngine.isPlayingBack
    val micLevel: StateFlow<Float> = audioEngine.micLevel
    val recordingElapsedSec: StateFlow<Long> = audioEngine.recordingElapsedSec
    val savedFilePath: StateFlow<String?> = audioEngine.savedFilePath
    val errorMessage: StateFlow<String?> = audioEngine.errorMessage

    init {
        bluetoothMonitor.start()
    }

    fun refreshBluetoothStatus() {
        bluetoothMonitor.refreshStatus()
    }

    fun getPairedSpeakers(): List<PairedSpeakerItem> = bluetoothMonitor.getPairedAudioDevices()

    fun hasRecordAudioPermission(): Boolean = audioEngine.hasRecordAudioPermission()

    fun hasBluetoothPermissions(): Boolean = bluetoothMonitor.hasBluetoothPermissions()

    fun isBluetoothSupported(): Boolean = bluetoothMonitor.isBluetoothSupported()

    fun isBluetoothEnabled(): Boolean = bluetoothMonitor.isBluetoothEnabled()

    fun toggleLiveBoom() {
        if (isLive.value) {
            audioEngine.stopLiveBoom()
        } else {
            audioEngine.startLiveBoom()
        }
    }

    fun startLiveBoom() = audioEngine.startLiveBoom()

    fun stopLiveBoom() = audioEngine.stopLiveBoom()

    fun toggleRecording() {
        if (isRecording.value) {
            audioEngine.stopRecording()
        } else {
            audioEngine.startRecording()
        }
    }

    fun startRecording() = audioEngine.startRecording()

    fun stopRecording() = audioEngine.stopRecording()

    fun togglePlayback() {
        if (isPlayingBack.value) {
            audioEngine.stopPlayback()
        } else {
            audioEngine.playSavedRecording()
        }
    }

    fun setMicGain(multiplier: Float) = audioEngine.setGain(multiplier)

    fun getShareUri(): Uri? = audioEngine.getShareUri()

    fun clearError() = audioEngine.clearError()

    override fun onCleared() {
        super.onCleared()
        audioEngine.release()
        bluetoothMonitor.stop()
    }
}
