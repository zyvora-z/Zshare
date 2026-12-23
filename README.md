# Zshare

ZYVORA Share — Android local file transfer, built with Kotlin and XML.

## Implemented
- Pick any document through Android's Storage Access Framework (`*/*`), including photos, video, audio, APK, PDF and archives.
- Send and receive files over TCP on port 8988.
- Show transfer progress for files with a known size.
- Start a Wi-Fi Direct peer discovery session and choose a discovered device to connect.
- Read Wi-Fi Direct group-owner information; the client side fills the receiver IP automatically when Android reports it.
- Start an Android Local-Only Hotspot and display its SSID/password when the platform exposes them.
- Build a debug APK with GitHub Actions only. Android Studio is not required.

## Build
Open **Actions → Android Debug APK** and download the `zshare-debug-apk` artifact after a successful run.

## Important limitations
- Wi-Fi Direct group negotiation and file transfer depend on Android device/vendor behavior and still require testing on two physical devices.
- Local-Only Hotspot is not the same as the system tethering hotspot. On hotspot networks, the receiving device IP may need to be entered manually.
- Received files are currently saved in the app-specific Downloads directory, not the public Downloads folder.
- Transfers are plain TCP without encryption or peer authentication. Use only on a trusted local network.
- Background transfers, pause/resume, multi-file queues, QR pairing, and a transfer history are not implemented yet.

## Requirements
- Android 8.0 (API 26) or newer
- JDK 17 (provided by GitHub Actions)
