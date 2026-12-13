# Platforms and installation

HentaiPark started as an app just for Android phones. **The Android phone app is still the only version I recommend for everyday use.** It’s the only one whose layout and interactions I’ve tested and fine-tuned on real devices. The Android tablet experience and every other client are still prototypes.

<a id="android"></a>

## Android phones

Install the APK on Android 7.0 or later. Most phones use `arm64-v8a`.

## Android tablets

Tablets use the same APKs as phones. Pick the one for your device’s architecture. The tablet layout and controls are still being tested.

<a id="ios"></a>

## iPhone

iOS 15 or later is required. Sign the IPA before installation. Files marked `unsigned` need to be re-signed. Installation depends on the provisioning profile. Use the same bundle ID and signing identity when upgrading to retain access to data and Keychain items. There is no in-app installation of updates.

iOS may suspend long downloads, recordings or translations in the background. Keep the app open for long tasks. Subscription checks are scheduled by the system; force-quitting can stop them. Offline HLS stays as a playlist with segments. HTML games require iOS 17 or later for isolated saves. Flash is unsupported; virtual keys may not reach cross-origin frames. The app lock hides the app-switcher preview. Screenshot blocking, volume-key page turns and manual refresh-rate selection are unavailable. Some sites may require verification that cannot be completed on iOS; playback and downloads depend on supported formats.

## iPad

On iPadOS 15 or later, use the same IPA as on iPhone. See the [iPhone section](#ios) for signing, background tasks and supported media formats.

## macOS

The universal preview ZIP for macOS 12 and later supports Apple silicon and Intel. It is ad hoc signed and has not been notarized by Apple.

## Windows

For Windows, choose the x64 or ARM64 installer or portable ZIP for your device. Portable ZIPs can be extracted and run directly. Files marked `unsigned` are not signed. Windows backups include reading notes, Tavern assets and conversations. Site sessions are optional. Keep the original file and check the restored passages and conversations.

## Linux

The GTK preview supports browsing, reading and downloads. It uses GStreamer for playback and WebKitGTK for site sign-in. Only a locally built `.deb` on Ubuntu 26.04 x86_64 has been tested. Other distributions, architectures and full desktop feature parity remain unverified. See [build instructions and limits](../../linux/DEVELOPMENT.md).

## Web

You can [host it yourself](../../../clients/web/DEPLOYMENT.md) for one user. Remote access requires an instance credential. Use HTTPS or connect over HTTP on a trusted private network. Clients do not sync automatically. Web supports JSON and `.parkbak`. The shared .parkbak sections carry collections, history, progress, notes, subscription targets, Tavern resources and conversations, shared settings and optional site sessions. Check the restore report for platform-specific items. Check collections and progress after import; save downloaded media separately.
