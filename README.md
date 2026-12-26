# VoAny

VoAny is an Android app for IMS calls and messaging. It uses Shizuku to perform AKA authentication with the selected SIM, establish an ePDG tunnel, and register with IMS.

## Features

- **Material 3 UI & System Call Integration**: Dark-mode-ready dialpad, contacts, messaging, and settings screens; full Android `TelecomManager` / `ConnectionService` integration (lock-screen incoming calls, Bluetooth/earpiece/speaker routing, and native system Call Log entries); single unified foreground service notification.
- **In-Call Controls**: Mute, collapsible DTMF keypad (RFC 4733 telephone-event + local tone feedback), audio route switcher, and call Hold / Resume (mid-call `re-INVITE`).
- **3GPP LTE / VoLTE / VoWiFi Compliance**: `100rel` PRACK (RFC 3262), `UPDATE` (RFC 3311), segmented QoS preconditions (RFC 3312), Session Timers with `422 Min-SE` retry (RFC 4028), `reg` event package parsing (RFC 3680), multi-IP ePDG failover (TS 24.302), and IPv4/IPv6 userspace ESP fragment reassembly.
- **HD Voice & Audio Pipeline**: Wideband `>=16 kHz` VoIP audio HAL (native 16 kHz AMR-WB), hardware AEC/NS/AGC, 15-tap half-band FIR resampling, adaptive RTP jitter buffer with sequence reordering, smooth PLC, and AMR-WB DTX silence fill, plus RFC 3550 RTCP SR+SDES.
- **Hardened MOBIKE & Network Mobility**: Debounced path tracking and state snapshots designed for unstable Wi-Fi ↔ cellular handovers, packet loss, and Android 14+ scheduling restrictions; selectable lwIP userspace or Android VPN backend with IPv4 / IPv6 support.
- **SOCKS5 Tunnel Egress**: Optionally route the ePDG IKE/ESP tunnel (and therefore AKA and all IMS traffic carried inside it) through an upstream SOCKS5 proxy with optional RFC 1929 username/password authentication. The ePDG host name is resolved through the proxy using a configurable DNS server (default `1.1.1.1`). Configure it under **Advanced** settings; it requires the lwIP backend and a proxy that supports UDP ASSOCIATE.
- **SMS over IMS**: 3GPP TS 24.341 `MESSAGE` (`application/vnd.3gpp.sms`) with SIM `EF_PSISMSC` (`0x6FE5`) lookup and custom SMSC / gateway overrides (MO SMS over IP availability depends on carrier IMS provisioning).
- **Phone Info Shortcut**: Direct shortcut in **Settings** to Android's hidden Radio Info (`*#*#4636#*#*`) screen for toggling Mobile Radio Power and preferred RAT.

Availability depends on the SIM and core network. Emergency calling is not supported.

## Project Structure

- `VoAnyApp`: application UI and Android Telecom integration.
- `VoAnyLib`: SIM authentication, ePDG, IMS, SIP, messaging, and audio components.
- [APP-ARCH.md](APP-ARCH.md): architecture and implementation details.

## Building

Requirements: JDK 17, Android SDK 36, NDK `27.1.12297006`, Git, and Python 3.9 or later. The current build supports `arm64-v8a` and `x86_64` devices running Android 12 (API 31) or later.

### CI Releases (GitHub Actions)

Pushing a git tag (or publishing a GitHub Release with a new tag) triggers [`.github/workflows/release.yml`](.github/workflows/release.yml), which builds OpenSSL 3.5.4 and the NDK libraries for both `arm64-v8a` and `x86_64`, runs unit tests, signs the release APKs using repository secrets (`VOANY_KEYSTORE_BASE64`, `VOANY_KEYSTORE_PASSWORD`, `VOANY_KEY_ALIAS`, `VOANY_KEY_PASSWORD`), verifies signatures with `apksigner`, and attaches `arm64-v8a`, `x86_64`, and `universal` APKs plus `SHA256SUMS.txt` to the GitHub Release.

Set the Android SDK path in `local.properties`, for example:

```properties
sdk.dir=C:/Users/your-name/AppData/Local/Android/Sdk
```

Gradle runs `VoAnyLib/prepare-upstreams.py` to fetch the pinned strongSwan and lwIP revisions from `upstream.lock.json` and apply the required project patch. The first build requires network access.

### Prepare OpenSSL

OpenSSL static libraries and headers are excluded from version control and must be prepared for a fresh checkout. On Linux / WSL, install a Linux Android NDK and extract the OpenSSL 3.5.4 sources, then run these commands from the project root:

```bash
python3 VoAnyLib/prepare-upstreams.py
export ANDROID_NDK_ROOT=/path/to/android-ndk
export OPENSSL_SRC=/path/to/openssl-3.5.4
bash VoAnyLib/native/build-openssl.sh
```

The output is placed in `VoAnyLib/src/main/jni/openssl`. Windows builds can use these artifacts, but the OpenSSL build script requires Linux.

### Build the App and Library

Windows PowerShell:

```powershell
.\gradlew.bat :VoAnyApp:assembleDebug :VoAnyLib:assembleDebug
.\gradlew.bat :VoAnyLib:testDebugUnitTest :VoAnyApp:lintDebug
```

On Linux / macOS, use `./gradlew`. Add `-PvoanyPython=python3` if your Python command is `python3`. Once dependencies are cached, you can add `--offline`.

Outputs:

- APK: `VoAnyApp/build/outputs/apk/debug/VoAnyApp-debug.apk`
- AAR: `VoAnyLib/build/outputs/aar/VoAnyLib-debug.aar`

## Usage

1. Install and start [Shizuku](https://shizuku.rikka.app/), then open VoAny and grant Shizuku permission.
2. In **Settings**, tap **Refresh SIMs**, select the SIM to use, and grant microphone and notification permissions.
3. Ensure the selected SIM is not registered on a cellular network. You can open Android's **Phone Info** (`*#*#4636#*#*`) directly from **Settings** (or via [NetMonster](https://play.google.com/store/apps/details?id=cz.mroczis.netmonster)): select the correct SIM and set its network mode to **GSM Only** or **WCDMA Only**, or turn off **Mobile Radio Power**. Available options vary by device.
4. GSM / WCDMA Only may still allow cellular registration. Confirm that VoAny shows **Network: Unregistered** and that the SIM remains accessible. Keep an internet connection available, such as Wi-Fi.
5. Tap **Start service**. The Android VPN backend requires VPN consent; the lwIP backend does not.
6. Wait for ePDG Connected, SIP Registered, and the green status indicator. Use **DialPad** to make calls, answer incoming calls, or use **Messages** for SMS.

VoAny connects only when the selected SIM is confirmed to be unregistered on WWAN. If it registers on a HOME or ROAMING network, the service stops immediately. After returning to an unregistered state, tap **Start service** again. Red indicates unavailable, yellow indicates connecting, and green indicates ready for calls.

**Advanced settings** is hidden by default and provides ePDG overrides, backend selection, IPv6 preferences, P-Access-Network-Info country settings, and a stop-service control. Stop the service before changing the SIM or backend. After testing, restore the original network mode and Mobile Radio Power setting in Phone Info.

IMS `REGISTER` and the other SIP requests carry a `P-Access-Network-Info` header. Like a real VoWiFi handset, VoAny reports the Wi-Fi access type and the SIM's home country, for example `P-Access-Network-Info: IEEE-802.11;country=GB` (derived from the selected SIM's MCC). **Advanced settings → P-Access-Network-Info Country** can disable the country parameter or pin an ISO 3166-1 alpha-2 code explicitly; leave the field empty to derive it from the SIM MCC. Changes apply to the next service start.

Advanced settings also provides an optional upstream SOCKS5 proxy for the ePDG tunnel. The tunnel uses SOCKS5 UDP ASSOCIATE because IKE and ESP are UDP; the proxy must support it. The ePDG host name is resolved by sending DNS-over-TCP queries through the proxy (SOCKS5 CONNECT) to the configured DNS server (default `1.1.1.1`), so it does not use the local Wi-Fi/cellular DNS. The SOCKS5 proxy host name itself still uses the system resolver unless an IP address is configured. The tunnel uses a loopback relay on `127.0.0.2` with a dynamic high port rather than binding low IKE/NAT-T ports, disables MOBIKE in this mode, and rebuilds when the underlying network path changes. Stop the service before changing the proxy settings.
