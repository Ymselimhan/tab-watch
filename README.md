[🇬🇧 English](README.md) | [🇹🇷 Türkçe](README.tr.md)

# TabWatch

**Version:** `v1.3.2` (Tablet `v1.3.2` / Wear `v1.3.1`)

A lightweight, low-latency **Bluetooth Low Energy (BLE) GATT** bridge between an **Android Tablet** and a **Wear OS Watch**—built without relying on Google Play Services Data Layer or cloud relays. Control your tablet, mirror and reply to notifications, manage media and volume with the rotary bezel, send voice or text memos, and monitor tablet status right from your wrist.

---

## Key Features

- **Direct BLE GATT Bridge:** The Android Tablet runs a BLE GATT server (`TabletBleServerService`) and the Wear OS Watch connects as a BLE GATT client (`WatchBleClientService`), using MTU negotiation (up to 517 bytes), chunked JSON transport (`BleChunker`), and HMAC-SHA256 signed commands (`TabWatchProtocol`).
- **Two-Sided BLE Device Selection & Approval:**
  - **Watch side:** Scans for nearby TabWatch tablets and lets you pick the target Android Tablet from a pairing list.
  - **Tablet side:** Incoming watch connections enter a pending-approval queue so you must explicitly **Approve** or **Reject** the watch before any data or commands are exchanged. Both sides support unpairing and resetting at any time.
- **Notification Mirroring & Direct Reply:** Mirrors active notifications from the Android Tablet to the watch, supports dismissing notifications remotely, and lets you send inline text/voice-dictated replies directly from the watch.
- **Media & Volume / Rotary Control:** Displays current media title, artist, and source app with Play/Pause, Next, and Previous controls. Adjust tablet volume smoothly via the watch's **rotary input** (crown/bezel) or on-screen controls, and cycle ringer modes (Normal / Vibrate / Silent).
- **Voice & Text Memos (Watch → Tablet):** Record voice memos or dictate/type quick text notes on the watch. Text notes are automatically copied to the tablet's clipboard, and voice memos can be played back directly from the tablet dashboard.
- **Quick App Launcher:** Launch pinned apps (or the tablet's default browser) remotely from the watch.
- **Remote Screen Lock, Wake & Ring:** Wake the tablet screen, lock it remotely via Android Accessibility Service, or trigger an audible ring to locate your tablet.
- **Wear OS Tile & Ongoing Activity (Now Bar):** Includes a glanceable Wear OS Tile showing connection state, battery level, temperature, and active media, plus an Ongoing Activity indicator for quick access from the watch's active bar / Now Bar.

---

## Project Structure

```text
tab-watch/
├── tablet/   # Android Tablet app (com.tabwatch.tablet) — BLE GATT Server & Dashboard
├── wear/     # Wear OS Watch app (com.tabwatch.wear) — BLE GATT Client, Tile & Watch UI
└── shared/   # Shared BLE chunking & HMAC-signed JSON protocol sources
```

---

## Requirements

- **Build environment:** JDK 17+, Android SDK (Compile & Target SDK 36), `adb` (Android Platform Tools)
- **Android Tablet:** Android 11+ (API 30+) with Bluetooth Low Energy (BLE Peripheral advertising) support
- **Wear OS Watch:** Wear OS 3.0+ (API 30+) with Bluetooth Low Energy (BLE Central) support

---

## Build & Installation (From Scratch)

1. **Clone or open the repository** and navigate to the project root:
   ```bash
   cd tab-watch
   ```

2. **Build both release APKs** using the Gradle wrapper (both modules are configured with debug signing in release mode for direct sideloading, or you can configure your own release keystore):
   ```bash
   ./gradlew assembleRelease
   ```
   Generated APKs:
   - Tablet: `tablet/build/outputs/apk/release/tablet-release.apk`
   - Watch: `wear/build/outputs/apk/release/wear-release.apk`

3. **Install on the Android Tablet** (via USB or wireless ADB):
   ```bash
   adb -s <tablet-serial> install -r tablet/build/outputs/apk/release/tablet-release.apk
   ```

4. **Install on the Wear OS Watch** (enable ADB / Wireless Debugging on the watch first):
   ```bash
   adb -s <watch-serial> install -r wear/build/outputs/apk/release/wear-release.apk
   ```

---

## First Pairing & Permissions

### 1. Grant Runtime Permissions
- **On the Android Tablet:** Open **TabWatch Tablet** and allow **Bluetooth / Nearby Devices** (`BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT`, `BLUETOOTH_SCAN`) and **Notifications** (`POST_NOTIFICATIONS`) so the foreground BLE server can advertise continuously.
- **On the Wear OS Watch:** Open **TabWatch** and allow **Bluetooth / Nearby Devices**, **Location** (`ACCESS_FINE_LOCATION`, required by Android for BLE scanning), **Microphone** (`RECORD_AUDIO`, for voice memos), and **Notifications** (for the Ongoing Activity / Now Bar indicator).

### 2. Enable Special Tablet Services
From the Android Tablet dashboard, tap the status chips (or open System Settings) to enable:
- **Notification Access (`NotificationListenerService`):** Required to mirror tablet notifications to the watch, send replies, and read active media playback state/controls.
- **Accessibility Service (`AccessibilityService`):** Required for the remote **Lock Screen** command from the watch.

### 3. Pair & Approve Devices
1. Ensure Bluetooth is turned on on both devices and the **TabWatch Tablet** BLE server shows **BLE Advertising**.
2. On the **Wear OS Watch**, wait for the Android Tablet to appear on the pairing screen and tap it to initiate connection.
3. On the **Android Tablet**, review the incoming watch in the **Pending Approval** card and tap **Approve**.
4. Once approved, the watch and tablet remember each other and automatically reconnect whenever in BLE range.
