# Zshare

ZYVORA Share is an Android local file-transfer app prototype built with Kotlin and XML.

## Features
- Select and send files using Android's document picker.
- Receive files over a local TCP connection.
- Wi-Fi Direct discovery and connection requests.
- Local-only hotspot support.
- GitHub Actions builds a debug APK; Android Studio is not required.

## Build
Push to GitHub and open **Actions → Android Debug APK**. Download the `app-debug` artifact after the workflow completes.

## Current limitations
This is an early prototype. Wi-Fi Direct peer-role negotiation and automatic receiver-IP discovery are not complete. For hotspot transfers, connect both devices to the same local network and enter the receiver IP manually. Transfers are not encrypted and should only be used on trusted networks.

## Requirements
- Android 8.0 (API 26) or newer
- JDK 17 (provided by GitHub Actions)
