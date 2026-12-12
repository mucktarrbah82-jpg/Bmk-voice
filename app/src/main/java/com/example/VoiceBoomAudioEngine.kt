package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt

class VoiceBoomAudioEngine(
    context: Context,
    private val bluetoothMonitor: BluetoothSpeakerMonitor
) {

    companion object {
        const val SAMPLE_RATE = 44100
        const val RECORDING_FILE_NAME = "bmk_voice.mp3"
        private const val AAC_BIT_RATE = 128_000
        private const val HIGH_PASS_CUTOFF_HZ = 85.0
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var liveEnabled = false

    @Volatile
    private var recordingEnabled = false

    @Volatile
    private var gainMultiplier = 1.0f

    private var captureJob: Job? = null
    private var timerJob: Job? = null
    private var standaloneRecorderJob: Job? = null
    private var encoderConsumerJob: Job? = null
    private var mediaPlayer: MediaPlayer? = null

    private val stateLock = Any()
    private var standaloneMediaRecorder: MediaRecorder? = null
    private var activePcmWriter: AacMp3FileWriter? = null
    private var pcmChannel: Channel<ByteArray>? = null
    private var pendingTempFile: File? = null

    private val _isLive = MutableStateFlow(false)
    val isLive: StateFlow<Boolean> = _isLive.asStateFlow()

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _isPlayingBack = MutableStateFlow(false)
    val isPlayingBack: StateFlow<Boolean> = _isPlayingBack.asStateFlow()

    private val _micLevel = MutableStateFlow(0f)
    val micLevel: StateFlow<Float> = _micLevel.asStateFlow()

    private val _recordingElapsedSec = MutableStateFlow(0L)
    val recordingElapsedSec: StateFlow<Long> = _recordingElapsedSec.asStateFlow()

    private val _savedFilePath = MutableStateFlow<String?>(null)
    val savedFilePath: StateFlow<String?> = _savedFilePath.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    init {
        val existing = getAppRecordingFile()
        if (existing.exists() && existing.length() > 0L) {
            _savedFilePath.value = existing.absolutePath
        }
    }

    fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun setGain(multiplier: Float) {
        gainMultiplier = multiplier.coerceIn(0.5f, 2.5f)
    }

    fun clearError() {
        _errorMessage.value = null
    }

    fun startLiveBoom() {
        if (!hasRecordAudioPermission()) {
            _errorMessage.value = appContext.getString(R.string.error_mic_init)
            return
        }
        val btOutput = bluetoothMonitor.findPreferredBluetoothOutput()
        if (btOutput == null) {
            _errorMessage.value = appContext.getString(R.string.error_bt_required_for_live)
            return
        }

        stopPlayback()
        synchronized(stateLock) {
            // If standalone MediaRecorder was running, hand off smoothly isn't supported concurrently on single MIC;
            // tell user or let standalone finish cleanly.
            if (standaloneMediaRecorder != null) {
                stopRecordingInternalLocked(discard = false)
            }
            liveEnabled = true
            _isLive.value = true
            ensureCaptureLoopRunningLocked()
        }
    }

    fun stopLiveBoom() {
        synchronized(stateLock) {
            liveEnabled = false
            _isLive.value = false
            stopCaptureLoopIfIdleLocked()
        }
    }

    fun startRecording() {
        if (!hasRecordAudioPermission()) {
            _errorMessage.value = appContext.getString(R.string.error_mic_init)
            return
        }
        stopPlayback()
        synchronized(stateLock) {
            if (recordingEnabled) return
            val tempFile = File(appContext.cacheDir, "temp_$RECORDING_FILE_NAME")
            if (tempFile.exists()) tempFile.delete()

            if (!liveEnabled) {
                // Standalone recording: use native MediaRecorder for clean OEM vocal capture
                startStandaloneMediaRecorderLocked(tempFile)
            } else {
                // Concurrent with Live Mic: tee PCM frames asynchronously via Channel
                startPcmTeeRecorderLocked(tempFile)
            }
        }
    }

    private fun startStandaloneMediaRecorderLocked(tempFile: File) {
        try {
            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(appContext)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            recorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioSamplingRate(SAMPLE_RATE)
                setAudioEncodingBitRate(AAC_BIT_RATE)
                setAudioChannels(1)
                setOutputFile(tempFile.absolutePath)
                prepare()
                start()
            }

            standaloneMediaRecorder = recorder
            pendingTempFile = tempFile
            recordingEnabled = true
            _isRecording.value = true
            _recordingElapsedSec.value = 0L
            startRecordingTimer()
            startStandaloneMeterLoop()
        } catch (e: Exception) {
            recordingEnabled = false
            _isRecording.value = false
            standaloneMediaRecorder = null
            _errorMessage.value = appContext.getString(
                R.string.error_record_failed,
                e.localizedMessage ?: "Recorder unavailable"
            )
        }
    }

    private fun startPcmTeeRecorderLocked(tempFile: File) {
        try {
            val writer = AacMp3FileWriter(tempFile, SAMPLE_RATE)
            writer.start()
            val channel = Channel<ByteArray>(capacity = 64)

            activePcmWriter = writer
            pcmChannel = channel
            pendingTempFile = tempFile
            recordingEnabled = true
            _isRecording.value = true
            _recordingElapsedSec.value = 0L
            startRecordingTimer()

            encoderConsumerJob = scope.launch {
                try {
                    for (chunk in channel) {
                        writer.writePcm(chunk, chunk.size)
                    }
                } finally {
                    writer.stopAndRelease()
                }
            }
            ensureCaptureLoopRunningLocked()
        } catch (e: Exception) {
            recordingEnabled = false
            _isRecording.value = false
            activePcmWriter = null
            pcmChannel = null
            _errorMessage.value = appContext.getString(
                R.string.error_record_failed,
                e.localizedMessage ?: "Encoder unavailable"
            )
        }
    }

    fun stopRecording() {
        synchronized(stateLock) {
            stopRecordingInternalLocked(discard = false)
        }
    }

    private fun stopRecordingInternalLocked(discard: Boolean) {
        if (!recordingEnabled) return
        recordingEnabled = false
        _isRecording.value = false
        timerJob?.cancel()
        timerJob = null
        standaloneRecorderJob?.cancel()
        standaloneRecorderJob = null

        val recorder = standaloneMediaRecorder
        standaloneMediaRecorder = null

        val channel = pcmChannel
        pcmChannel = null
        val consumerJob = encoderConsumerJob
        encoderConsumerJob = null
        activePcmWriter = null

        val tempFile = pendingTempFile
        pendingTempFile = null

        stopCaptureLoopIfIdleLocked()
        if (!liveEnabled) {
            _micLevel.value = 0f
        }

        scope.launch {
            try {
                if (recorder != null) {
                    try {
                        recorder.stop()
                    } catch (_: Exception) {
                    }
                    try {
                        recorder.release()
                    } catch (_: Exception) {
                    }
                }
                channel?.close()
                consumerJob?.join()

                val source = tempFile
                if (!discard && source != null && source.exists() && source.length() > 0L) {
                    val destFile = getAppRecordingFile()
                    destFile.parentFile?.mkdirs()
                    source.copyTo(destFile, overwrite = true)
                    source.delete()
                    exportToPublicMusicStore(destFile)
                    _savedFilePath.value = destFile.absolutePath
                } else {
                    source?.delete()
                }
            } catch (e: Exception) {
                _errorMessage.value = appContext.getString(
                    R.string.error_record_failed,
                    e.localizedMessage ?: "Save error"
                )
            }
        }
    }

    private fun startStandaloneMeterLoop() {
        standaloneRecorderJob?.cancel()
        standaloneRecorderJob = scope.launch {
            while (isActive && recordingEnabled && standaloneMediaRecorder != null) {
                val amp = try {
                    standaloneMediaRecorder?.maxAmplitude ?: 0
                } catch (_: Exception) {
                    0
                }
                _micLevel.value = (amp / 22000f).coerceIn(0f, 1f)
                delay(60L)
            }
            if (!liveEnabled) {
                _micLevel.value = 0f
            }
        }
    }

    fun playSavedRecording() {
        val file = getAppRecordingFile()
        if (!file.exists() || file.length() == 0L) return

        stopPlayback()
        try {
            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    _isPlayingBack.value = false
                    stopPlayback()
                }
                setOnErrorListener { _, _, _ ->
                    _isPlayingBack.value = false
                    stopPlayback()
                    true
                }
                prepare()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    bluetoothMonitor.findPreferredBluetoothOutput()?.let { btDevice ->
                        preferredDevice = btDevice
                    }
                }
                start()
            }
            mediaPlayer = player
            _isPlayingBack.value = true
        } catch (e: Exception) {
            _isPlayingBack.value = false
            _errorMessage.value = appContext.getString(
                R.string.error_record_failed,
                e.localizedMessage ?: "Playback failed"
            )
        }
    }

    fun stopPlayback() {
        try {
            mediaPlayer?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
        _isPlayingBack.value = false
    }

    fun getShareUri(): Uri? {
        val file = getAppRecordingFile()
        if (!file.exists() || file.length() == 0L) return null
        return FileProvider.getUriForFile(
            appContext,
            "${appContext.packageName}.fileprovider",
            file
        )
    }

    fun getAppRecordingFile(): File {
        val musicDir = appContext.getExternalFilesDir(Environment.DIRECTORY_MUSIC)
            ?: appContext.filesDir
        return File(musicDir, RECORDING_FILE_NAME)
    }

    private fun startRecordingTimer() {
        timerJob?.cancel()
        timerJob = scope.launch {
            val startMs = System.currentTimeMillis()
            while (isActive && recordingEnabled) {
                _recordingElapsedSec.value = (System.currentTimeMillis() - startMs) / 1000L
                delay(250L)
            }
        }
    }

    private fun ensureCaptureLoopRunningLocked() {
        if (captureJob?.isActive == true) return
        captureJob = scope.launch {
            runAudioLoop()
        }
    }

    private fun stopCaptureLoopIfIdleLocked() {
        if (!liveEnabled && !(recordingEnabled && standaloneMediaRecorder == null)) {
            captureJob?.cancel()
            captureJob = null
            _micLevel.value = 0f
        }
    }

    @SuppressLint("MissingPermission")
    private fun runAudioLoop() {
        val minRecBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val minPlayBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val frameShorts = 1024
        val recordBufBytes = maxOf(minRecBuf * 2, frameShorts * 4)
        val playBufBytes = maxOf(minPlayBuf * 2, 16384)

        var audioRecord: AudioRecord? = null
        var audioTrack: AudioTrack? = null
        var currentPreferredBt: AudioDeviceInfo? = null

        // Gentle 85 Hz high-pass filter cleans DC offset and low rumble while keeping natural voice warmth
        val rc = 1.0 / (2.0 * PI * HIGH_PASS_CUTOFF_HZ)
        val dt = 1.0 / SAMPLE_RATE.toDouble()
        val hpAlpha = rc / (rc + dt)
        var prevInput = 0.0
        var prevOutput = 0.0

        try {
            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                recordBufBytes
            )

            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                _errorMessage.value = appContext.getString(R.string.error_mic_init)
                resetActiveStatesOnFailure()
                return
            }

            audioRecord.startRecording()

            val shortBuffer = ShortArray(frameShorts)
            val processedShorts = ShortArray(frameShorts)

            while (scope.isActive && liveEnabled) {
                val readCount = audioRecord.read(shortBuffer, 0, shortBuffer.size)
                if (readCount <= 0) continue

                val vocalGain = gainMultiplier.toDouble()
                var sumSquares = 0.0

                for (i in 0 until readCount) {
                    val rawSample = shortBuffer[i].toDouble() / 32768.0
                    val filtered = hpAlpha * (prevOutput + rawSample - prevInput)
                    prevInput = rawSample
                    prevOutput = filtered

                    sumSquares += filtered * filtered

                    var scaled = filtered * vocalGain
                    val absScaled = abs(scaled)
                    if (absScaled > 0.92) {
                        val sign = if (scaled >= 0.0) 1.0 else -1.0
                        val excess = absScaled - 0.92
                        scaled = sign * (0.92 + 0.07 * (excess / (excess + 0.1)))
                    }
                    processedShorts[i] =
                        (scaled * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
                }

                val rms = sqrt(sumSquares / readCount)
                _micLevel.value = (rms * 4.0).toFloat().coerceIn(0f, 1f)

                val latestBt = bluetoothMonitor.findPreferredBluetoothOutput()
                if (latestBt == null) {
                    releaseAudioTrack(audioTrack)
                    audioTrack = null
                    currentPreferredBt = null
                    synchronized(stateLock) {
                        liveEnabled = false
                        _isLive.value = false
                    }
                    _errorMessage.value = appContext.getString(R.string.error_bt_required_for_live)
                    break
                }

                if (audioTrack == null) {
                    audioTrack = createBluetoothVocalTrack(playBufBytes)
                    currentPreferredBt = latestBt
                    audioTrack.preferredDevice = latestBt
                    audioTrack.play()
                } else if (latestBt.id != currentPreferredBt?.id) {
                    currentPreferredBt = latestBt
                    audioTrack.preferredDevice = latestBt
                }

                audioTrack.write(processedShorts, 0, readCount, AudioTrack.WRITE_BLOCKING)

                val channel = pcmChannel
                if (recordingEnabled && channel != null) {
                    val bytes = ByteArray(readCount * 2)
                    ByteBuffer.wrap(bytes)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .asShortBuffer()
                        .put(processedShorts, 0, readCount)
                    channel.trySend(bytes)
                }
            }
        } catch (e: Exception) {
            _errorMessage.value = e.localizedMessage ?: appContext.getString(R.string.error_mic_init)
            resetActiveStatesOnFailure()
        } finally {
            _micLevel.value = 0f
            try {
                audioRecord?.stop()
            } catch (_: Exception) {
            }
            try {
                audioRecord?.release()
            } catch (_: Exception) {
            }
            releaseAudioTrack(audioTrack)
        }
    }

    private fun createBluetoothVocalTrack(playBufBytes: Int): AudioTrack {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        return AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(playBufBytes)
            .build()
    }

    private fun releaseAudioTrack(track: AudioTrack?) {
        if (track == null) return
        try {
            track.pause()
            track.flush()
            track.stop()
        } catch (_: Exception) {
        }
        try {
            track.release()
        } catch (_: Exception) {
        }
    }

    private fun resetActiveStatesOnFailure() {
        synchronized(stateLock) {
            liveEnabled = false
            _isLive.value = false
            if (recordingEnabled && standaloneMediaRecorder == null) {
                stopRecordingInternalLocked(discard = true)
            }
        }
    }

    private fun exportToPublicMusicStore(sourceFile: File) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        try {
            val resolver = appContext.contentResolver
            val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

            resolver.delete(
                collection,
                "${MediaStore.Audio.Media.DISPLAY_NAME} = ?",
                arrayOf(RECORDING_FILE_NAME)
            )

            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, RECORDING_FILE_NAME)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/mpeg")
                put(
                    MediaStore.Audio.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_MUSIC}/BMK Voice"
                )
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }

            val uri = resolver.insert(collection, values) ?: return
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(sourceFile).use { input ->
                    input.copyTo(out)
                }
            }
            values.clear()
            values.put(MediaStore.Audio.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (_: Exception) {
            // App-specific Music/bmk_voice.mp3 remains saved and playable
        }
    }

    fun release() {
        stopLiveBoom()
        stopRecording()
        stopPlayback()
        scope.cancel()
    }

    private class AacMp3FileWriter(
        outputFile: File,
        private val sampleRate: Int
    ) {
        private var codec: MediaCodec? = null
        private var muxer: MediaMuxer? = null
        private var trackIndex = -1
        private var muxerStarted = false
        private var totalSamplesWritten = 0L
        private val bufferInfo = MediaCodec.BufferInfo()
        private val filePath = outputFile.absolutePath

        fun start() {
            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                sampleRate,
                1
            ).apply {
                setInteger(
                    MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC
                )
                setInteger(MediaFormat.KEY_BIT_RATE, AAC_BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }

            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
            muxer = MediaMuxer(filePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        }

        @Synchronized
        fun writePcm(data: ByteArray, length: Int) {
            val encoder = codec ?: return
            var offset = 0
            while (offset < length) {
                val inputIndex = encoder.dequeueInputBuffer(5_000L)
                if (inputIndex >= 0) {
                    val inputBuffer = encoder.getInputBuffer(inputIndex) ?: break
                    inputBuffer.clear()
                    val chunkSize = minOf(inputBuffer.remaining(), length - offset)
                    inputBuffer.put(data, offset, chunkSize)

                    val ptsUs = (totalSamplesWritten * 1_000_000L) / sampleRate
                    totalSamplesWritten += (chunkSize / 2)
                    encoder.queueInputBuffer(inputIndex, 0, chunkSize, ptsUs, 0)
                    offset += chunkSize
                }
                drainEncoder(endOfStream = false)
            }
        }

        @Synchronized
        fun stopAndRelease() {
            val encoder = codec
            if (encoder != null) {
                try {
                    val inputIndex = encoder.dequeueInputBuffer(10_000L)
                    if (inputIndex >= 0) {
                        val ptsUs = (totalSamplesWritten * 1_000_000L) / sampleRate
                        encoder.queueInputBuffer(
                            inputIndex,
                            0,
                            0,
                            ptsUs,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                    }
                    drainEncoder(endOfStream = true)
                } catch (_: Exception) {
                }
                try {
                    encoder.stop()
                } catch (_: Exception) {
                }
                try {
                    encoder.release()
                } catch (_: Exception) {
                }
                codec = null
            }

            val m = muxer
            if (m != null) {
                try {
                    if (muxerStarted) {
                        m.stop()
                    }
                } catch (_: Exception) {
                }
                try {
                    m.release()
                } catch (_: Exception) {
                }
                muxer = null
                muxerStarted = false
            }
        }

        private fun drainEncoder(endOfStream: Boolean) {
            val encoder = codec ?: return
            val m = muxer ?: return
            var eosRetries = 0
            val timeoutUs = if (endOfStream) 5_000L else 0L

            while (true) {
                val outputIndex = encoder.dequeueOutputBuffer(bufferInfo, timeoutUs)
                when {
                    outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!endOfStream || ++eosRetries > 40) break
                    }

                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxerStarted) {
                            trackIndex = m.addTrack(encoder.outputFormat)
                            m.start()
                            muxerStarted = true
                        }
                    }

                    outputIndex >= 0 -> {
                        val encodedData = encoder.getOutputBuffer(outputIndex)
                        if (encodedData != null && bufferInfo.size > 0 &&
                            (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                            muxerStarted
                        ) {
                            encodedData.position(bufferInfo.offset)
                            encodedData.limit(bufferInfo.offset + bufferInfo.size)
                            m.writeSampleData(trackIndex, encodedData, bufferInfo)
                        }
                        val eosReached = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        encoder.releaseOutputBuffer(outputIndex, false)
                        if (eosReached) break
                    }
                }
            }
        }
    }
}
