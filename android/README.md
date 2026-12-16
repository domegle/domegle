# Domegle Android

Just want the app? Download the APK from the latest release and read [how the app works](#how-the-app-works) and connecting it to your server. Everything from Prerequisites on is for building the app yourself.


>Domegle Android is the Kotlin/Jetpack Compose phone client for Domegle, a peer-to-peer random chat app. It uses iroh for peer discovery and signalling, and WebRTC for live camera, microphone, and data-channel media. Text chat can fall back to the iroh connection when the WebRTC data channel is unavailable.



## Features

- Find and pair with another user who is also searching.
- Live one-to-one video and audio chat, with a local preview.
- Camera and microphone controls, camera switching, Stop, and Next.
- Text chat over WebRTC when available, with iroh stream fallback.
- Start a search with the Start button or by tapping the stopped chat video area.
- Search-state overlays for "Looking for someone..." and "Not connected".
- App settings for display name, sharing the endpoint ticket, and adding bootstrap tickets.
- System picture-in-picture during a matched chat on Android 8.0 (API 26) and newer. On Android 7.x, camera capture pauses when the app is backgrounded and resumes when it returns.
- A branded launch screen and adaptive app icon.

>Camera and microphone are optional. Users can continue with text chat if they deny either permission or have no working camera or microphone.

## Requirements

- Windows, macOS, or Linux computer with Android Studio installed.
- JDK 21 (Temurin 21 LTS is a suitable distribution). Configure Android Studio's Gradle JDK to use JDK 21; this project's Kotlin build tooling does not work with JDK 26.
- Android SDK Platform 35.
- Android SDK Build-Tools 36.0.0, which is pinned in `app/build.gradle.kts`.
- Android SDK Platform-Tools (for `adb`) if installing from the command line.
- Android 7.0/API 24 or newer device or emulator. Android 8.0/API 26+ is needed for system picture-in-picture.
- Network access on the first Gradle sync/build so Gradle can download the wrapper distribution and Maven dependencies.

No separate NDK, Rust toolchain, or `cargo-ndk` setup is needed for the published dependencies. The iroh Android package and WebRTC package provide their native libraries.

## Open and run in Android Studio

1. Clone or download this repository.
2. In Android Studio, choose **Open** and select the repository's `android/` folder, not the repository root. That folder contains `settings.gradle.kts` and the Gradle wrapper.
3. If prompted, select JDK 21 for the Gradle JDK. You can change it under **Settings > Build, Execution, Deployment > Build Tools > Gradle > Gradle JDK**.
4. In **Tools > SDK Manager**, install **Android SDK Platform 35**, **Android SDK Build-Tools 36.0.0**, and **Android SDK Platform-Tools**.
5. Allow Gradle sync to finish. The first sync downloads the dependencies.
6. Select an emulator or connect a physical Android 7.0/API 24+ device, then click **Run**. For realistic camera testing, a physical device is recommended; an emulator must have a camera source configured.
7. Grant camera and microphone permissions when prompted if you want to send live media. Denying them leaves text chat available.

The Android project's `local.properties` is machine-specific and should not be copied as a universal SDK path or committed. Android Studio creates or updates it for the local SDK installation.

## Build and install an APK

From the repository root on Windows PowerShell:

```powershell
cd android
.\gradlew.bat :app:assembleDebug
```

On macOS or Linux:

```bash
cd android
./gradlew :app:assembleDebug
```

The debug APK is generated at:

```text
android/app/build/outputs/apk/debug/app-debug.apk
```

To install it on a connected device with USB debugging enabled:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Alternatively, copy the APK to the phone and open it. Android may ask you to allow installs from that file app.


## How the app works

1. **Start the local iroh endpoint.** The app starts an iroh endpoint with the Domegle lobby and signalling ALPNs. Its stable identity is derived from a 32-byte secret key stored in the app's private `SharedPreferences` (`domegle`, key `secret_key`). The node ID and endpoint ticket are created from that identity at runtime.
2. **Discover peers.** The app uses its built-in bootstrap ticket plus any tickets added by the user. Nodes exchange peer tickets through the `/domegle/lobby/1` iroh protocol; the peer directory is refreshed periodically so discovery can spread beyond the initial seed.
3. **Pair while searching.** When the user starts a search, the app selects a peer and sends a match request over `/domegle/signal/1`. A peer accepts only when it is also searching and not already in a chat. The code uses node IDs to resolve simultaneous attempts and cooldowns to avoid immediate repeat pairings.
4. **Signal WebRTC.** The paired iroh stream carries WebRTC session descriptions, ICE candidates, chat fallback messages, typing state, and session-end messages.
5. **Exchange media and chat.** A WebRTC peer connection carries audio and video, and normally carries text over its data channel. If that channel is not open, text uses the already-established iroh stream.

The project does not run a Domegle-owned central matchmaking server. A live bootstrap peer is needed to join an otherwise unknown peer group; after exchanging tickets, nodes can discover peers through the roster. The app's default bootstrap ticket is configured in `core/Wire.kt`.

## Project layout

| Path | Purpose |
| --- | --- |
| `android/app/src/main/java/net/domegle/android/MainActivity.kt` | Activity, launch flow, lifecycle, and picture-in-picture entry |
| `android/app/src/main/java/net/domegle/android/core/Config.kt` | Persistent settings, default bootstrap/ICE configuration, identity key |
| `android/app/src/main/java/net/domegle/android/core/DomegleCore.kt` | Discovery lifecycle, matchmaking, and session state |
| `android/app/src/main/java/net/domegle/android/net/` | Iroh endpoint, discovery, message formats, and stream framing |
| `android/app/src/main/java/net/domegle/android/rtc/WebRtcEngine.kt` | WebRTC peer connection, camera, microphone, and data channel |
| `android/app/src/main/java/net/domegle/android/rtc/CallAudioRouter.kt` | Routes call audio to a headset or the phone speaker |
| `android/app/src/main/java/net/domegle/android/ui/` | Compose screens, renderer, theme, and `MainViewModel` |
| `android/app/src/main/res/` | App icon, logo, splash screen, and Android resources |
| `android/gradle/libs.versions.toml` | Central dependency and plugin versions |

## Identity and settings storage

The full node ID is derived from the stored secret key; it is not saved as a separate preference. The app's UI shows a shortened ID in the online status and exposes the endpoint ticket in **Settings > Name, ticket and seeds**. Android stores preferences in the app-private sandbox (normally `/data/user/0/net.domegle.android/shared_prefs/domegle.xml`), which ordinary file managers cannot browse.

Do not share or edit `secret_key`. Clearing the app’s storage or uninstalling the app deletes it and causes the next installation to create a different node identity. The application disables Android backup for this data.

## Networking, privacy, and limitations

- Default ICE configuration uses public STUN servers. Some restrictive or symmetric NATs may prevent WebRTC media from connecting; a TURN server may be required for those networks. ICE settings are defined in `core/Config.kt` and persisted locally if changed by code.
- Text can continue over iroh when WebRTC media or its data channel cannot connect, but this does not guarantee that every network will establish video and audio.
- Direct WebRTC peer connections can expose network addressing information to the other peer. Users should treat this like other peer-to-peer video chat software.
- The app currently has no moderation, reporting, or content-filtering system.
- Picture-in-picture is attempted for a matched chat on Android 8.0+. Background execution after the app is fully closed or the device screen is off is not provided by a foreground service.

## Troubleshooting

- **Gradle says it cannot parse Java `26.x`:** switch the Gradle JDK to JDK 21, then sync and rebuild.
- **SDK component missing or SDK path error:** install Platform 35 and Build-Tools 36.0.0 in SDK Manager, and let Android Studio regenerate the local `android/local.properties` file.
- **No local video:** check Android app permissions and make sure no other app is holding the camera. Try the camera toggle or return to the app after backgrounding it.
- **No stranger video/audio:** confirm both users granted media permissions and test on different networks. Some NATs require TURN; text can still work over iroh.
- **No peers found:** check internet connectivity and verify that a bootstrap ticket is reachable. Add a known live ticket in the app's settings if needed.

