# BMK Voice

BMK Voice sends clear live vocals from your Android device's built-in microphone directly to a connected Bluetooth speaker, with vocal-tuned filtering, echo suppression, and voice recording to `bmk_voice.mp3`.

## Features

- **LIVE MIC / STOP MIC**: Low-latency capture from your phone's built-in microphone routed strictly to your connected Bluetooth speaker (prevents local phone-speaker echo), with a 120 Hz vocal high-pass filter, hardware acoustic echo cancellation, noise suppression, and adjustable vocal gain (`0.5x` – `2.5x`).
- **Bluetooth Speaker Monitor**: Live status indicator (`Connected` / `Not Connected`) with quick speaker management and Bluetooth settings access.
- **RECORD VOICE / STOP RECORDING**: Records clean vocals to `bmk_voice.mp3` (saved in app Music storage and exported to `Music/BMK Voice/bmk_voice.mp3` on Android 10+), with built-in playback and share actions.
- **Dark Amber UI**: `#121212` matte black background, bold `#FFC107` title and accents, live vocal level meter, and custom `bmk_logo.png` branding.

## Permissions

- `RECORD_AUDIO` — Microphone capture and voice recording.
- `BLUETOOTH_CONNECT` & `BLUETOOTH_SCAN` (Android 12+) — Detecting and managing paired Bluetooth speakers.
- `MODIFY_AUDIO_SETTINGS` — Audio routing to Bluetooth output devices.

## Building

```bash
./gradlew assembleDebug
./gradlew :app:testDebugUnitTest
```

On push to `main`, GitHub Actions (`.github/workflows/android.yml`) automatically builds the debug APK, runs unit tests, and uploads the APK artifact.
