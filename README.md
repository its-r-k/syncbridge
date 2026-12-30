# SyncBridge

Link your Android phone and your PC over the same Wi-Fi: shared clipboard, phone camera as a
webcam, phone screen on the PC, the phone as a keyboard, and a voice link.

The project has two parts:

| Part | Folder | What it is |
|---|---|---|
| Android app | `app/` | Kotlin + Jetpack Compose, minSdk 26 (Android 8), targets Android 14 |
| PC companion | `pc/` | Python 3.9+ program for Windows, macOS or Linux |

## Quick start

1. **PC**: install Python 3, then
   ```
   cd pc
   pip install -r requirements.txt
   python syncbridge_server.py
   ```
   A window opens with a 6-digit **PIN** and the PC's address.
2. **Phone**: install the APK (see *Get the APK* below), open SyncBridge, tap the PC in
   *Found on this network* (or type its address), enter the PIN and tap **Connect**.
   The app remembers the PC and reconnects by itself next time.

Allow Python through the Windows firewall on *private* networks when Windows asks
(port 37400 TCP, and mDNS for auto-discovery).

### PC options

| Option | Effect |
|---|---|
| `--allow-keyboard` | let the phone type on this PC (off by default, for safety) |
| `--virtual-cam` | feed the phone camera into a virtual webcam (needs `pyvirtualcam`; on Windows install OBS for its Virtual Camera) |
| `--mic` | during the audio link, send the PC microphone to the phone |
| `--pin 123456` | use a fixed PIN instead of a new random one each start |
| `--no-gui` | console only |
| `--no-discovery` | don't advertise on the network |

## Features and limits

| Feature | Status |
|---|---|
| Clipboard PC → phone (text) | Works, also in the background |
| Clipboard phone → PC (text) | Works while the app is open. Android 10+ blocks background clipboard reading for normal apps; use *Send phone clipboard now* or just open the app after copying |
| Camera as webcam | Works: JPEG frames about 720p, shown in the PC window; virtual webcam with `--virtual-cam` |
| Screen mirror | Works, view only, half resolution, up to 15 fps. Android asks for consent each time |
| Phone as keyboard | Works with `--allow-keyboard` (text, Enter, Backspace) |
| Audio link | Experimental: phone mic → PC speakers and PC mic → phone. **Android does not let normal apps capture the other person's voice in a phone or WhatsApp call**, so true call transfer is not possible without root/system access |
| Mouse / touch control of the phone | Not implemented (would need an Accessibility service) |
| File transfer | Not implemented yet (message types are reserved) |

## Security

- The phone and PC agree on a fresh AES-256 key each connection (RSA-2048 OAEP), and all
  traffic after that is AES-256-GCM encrypted and tamper-checked.
- The PC accepts a phone only with the PIN it shows; 5 wrong PINs from one address lock it
  out for a minute. One phone at a time.
- Use it on your home Wi-Fi. The PIN check does not stop a skilled attacker who can sit
  between phone and PC on the same network, so avoid public Wi-Fi.

## Get the APK

Every push runs **Build SyncBridge Android APK** in GitHub Actions. The newest debug APK is
also put on the `apk-downloads` branch, so on the phone you can open
`https://github.com/its-r-k/syncbridge/raw/apk-downloads/SyncBridge-debug.apk`
(or open the run under the *Actions* tab and download **SyncBridge-debug-apk**). It is debug-signed with a key made on the
build machine, so if Android refuses an update, uninstall the old app first.

For a stable signed release, add these repository secrets (Settings → Secrets and variables →
Actions) and the workflow also uploads **SyncBridge-release-apk**:
`SIGNING_KEYSTORE_BASE64` (your keystore file, base64), `SIGNING_KEYSTORE_PASSWORD`,
`SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`. Never commit the keystore itself.

## Build locally

- Android: open the folder in Android Studio, or run `./gradlew assembleDebug`
  (JDK 17 and the Android SDK 34 are needed). Unit tests: `./gradlew testDebugUnitTest`.
- PC protocol test: `pip install cryptography && python pc/test_protocol.py`.

## Protocol (for developers)

TCP port 37400, discovery via mDNS `_syncbridge._tcp`. Each frame is a 4-byte big-endian
length followed by the body. Handshake: phone sends `Hello` with its RSA public key (DER,
base64); PC replies `SessionKey` with an AES key encrypted by RSA-OAEP (SHA-256/MGF1-SHA-256).
After that every frame is `nonce(12) || AES-GCM ciphertext+tag` of a JSON message
`{"type": ..., "payload": {...}, "ts": ...}`. The phone's first encrypted message is
`Auth {"pin": "..."}`. See `pc/protocol.py` and `app/.../core/SyncBridgeClient.kt`.
