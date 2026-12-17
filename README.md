<p align="center">
  <img src="docs/assets/logo.svg" width="112" alt="APxxPlug logo">
</p>

<h1 align="center">APxxPlug</h1>

<p align="center">
  <b>Free, open-source Android app and long-distance remote control for the XMoment AP81 Bluetooth plug.</b><br>
  No account. No cloud. Works offline, with Intiface / buttplug.io, and over the internet with end-to-end encryption.
</p>

<p align="center">
<a href="https://github.com/apxxplug/apxxplug/releases/latest/download/APxxPlug.apk"><b>Download the APK</b></a> ·
<a href="https://apxxplug.github.io/"><b>Web controller</b></a>
</p>

<p align="center">
  <a href="https://github.com/apxxplug/apxxplug/releases/latest"><img alt="Latest release" src="https://img.shields.io/github/v/release/apxxplug/apxxplug?color=ec407a"></a>
  <a href="https://github.com/apxxplug/apxxplug/actions/workflows/ci.yml"><img alt="CI" src="https://github.com/apxxplug/apxxplug/actions/workflows/ci.yml/badge.svg"></a>
  <a href="LICENSE"><img alt="License: ISC" src="https://img.shields.io/badge/license-ISC-blue"></a>
  <img alt="Android 10+" src="https://img.shields.io/badge/Android-10%2B-3ddc84">
</p>

<p align="center">
  <img src="docs/screenshots/my-toy.png" width="200" alt="Toy screen with sliders">
  <img src="docs/screenshots/ball.png" width="200" alt="Lovense-style ball control">
  <img src="docs/screenshots/share.png" width="200" alt="Share your toy over the internet">
  <img src="docs/screenshots/web-control.png" width="200" alt="Web controller in a browser">
</p>

---

APxxPlug is an alternative to the official XMoment app (`com.xmoment.toy`). That app needs an account and a login before it lets you touch the toy.
APxxPlug talks to the plug directly over Bluetooth, from your phone, and adds things the official app does not have:
precise control styles, custom patterns, [Intiface Central / buttplug.io](https://buttplug.io) support and private remote control for long-distance play.

> APxxPlug is an unofficial project. It is not affiliated with, endorsed by or connected to XMoment.

## Contents

- [Features](#features)
- [Screenshots](#screenshots)
- [Install](#install)
- [Use](#use)
- [Intiface Central and buttplug.io](#intiface-central-and-buttplugio)
- [Remote control and privacy](#remote-control-and-privacy)
- [Supported toys](#supported-toys)
- [FAQ](#faq)
- [Build from source](#build-from-source)
- [Project layout](#project-layout)
- [Contributing](#contributing)
- [License](#license)

## Features

**Your toys, on your phone**
- No account, no login, no tracking. Local control works with no internet at all.
- A list of your toys, each with one switch: on, or off. Off is the STOP: output 0 at once and everyone ignored, you included, until you turn it on. Also in the notification.
- Four control modes: Horizontal, Vertical, Mixed (tall power slider, tempo below) and Pad (power up and down, tempo left and right).
- Steady power, or falling power that sinks back to zero at a speed you choose (1 to 60 s from 100 %).
- The whole control is the touch target, the ball jumps to your finger, and the phone ticks every 10 %.
- 17 built-in patterns: wave, breath, pulse, heartbeat, stairs, tide, build-up, tease, storm, edge and more.
- A pattern editor: 11 wave shapes, period, minimum and maximum, duty, steps, a slow envelope and random wobble. Save your own patterns.
- Tempo from 0.25x to 4x for any pattern.
- Start threshold calibration, so the low end is not wasted on a motor that only hums.
- Keeps running with the screen off (foreground service). A Background operation section shows what could stop the app and opens the right settings screen, also on Xiaomi, Huawei, Honor, Oppo, Realme, OnePlus, Vivo, Samsung, Asus and Meizu.
- Material You design with light and dark themes, wallpaper colors or an accent color of your choice.

**Play together**
- Share your toys with one link or a QR code. The other person controls them from the APxxPlug app (scan the code, tap the link or paste it) or from any web browser, with no install.
- Choose which toys you share, each with its own power limit.
- End-to-end encrypted (AES-256-GCM). The relay sees only random bytes.
- Optional password, a limit on how many people control at once, your name and a description.
- Optional public list with search, so people can find your toys. A listed room can still have a password.
- Chat with the people in your room. Nothing is stored anywhere.
- Lock your own controls while others control: STOP still works.
- No server of your own needed: the app uses free public MQTT brokers, or your own servers if you prefer, optionally still listed on the public ones.

**Works with everything that speaks buttplug.io**
- Connects to Intiface Central as a websocket device. Games, video and funscript players, XToys and other buttplug.io clients can drive the plug.
- The room protocol models toys with Buttplug v4 device features, ready for more toy kinds.

**Languages**: English and Polish. The app follows the phone language, or the per-app language setting on Android 13 and newer.

## Screenshots

| Toy | Mixed | Pad | Patterns |
|:---:|:---:|:---:|:---:|
| <img src="docs/screenshots/my-toy.png" width="190"> | <img src="docs/screenshots/ball.png" width="190"> | <img src="docs/screenshots/pad.png" width="190"> | <img src="docs/screenshots/patterns.png" width="190"> |

| Pattern editor | Share | Control | Options |
|:---:|:---:|:---:|:---:|
| <img src="docs/screenshots/pattern-editor.png" width="190"> | <img src="docs/screenshots/share.png" width="190"> | <img src="docs/screenshots/join.png" width="190"> | <img src="docs/screenshots/settings.png" width="190"> |

| Web: public toys | Web: control |
|:---:|:---:|
| <img src="docs/screenshots/web-home.png" width="190"> | <img src="docs/screenshots/web-control.png" width="190"> |

## Install

1. Download **[APxxPlug.apk](https://github.com/apxxplug/apxxplug/releases/latest/download/APxxPlug.apk)** from the [latest release](https://github.com/apxxplug/apxxplug/releases/latest) on your phone.
2. Open it. Android asks you to allow installs from your browser or file manager: allow it once.
3. Start APxxPlug and allow Bluetooth ("Nearby devices") and notifications.
   A bar at the top of the app shows anything still missing (a permission, Bluetooth off, no internet while sharing, battery optimization) with a button that fixes it.

Requirements: Android 10 or newer, with Bluetooth LE advertising (almost every phone has it).
Every release APK is built from the tagged source by [GitHub Actions](.github/workflows/release.yml), and the release lists its SHA-256.

## Use

The app has four tabs.

| Tab | What it does |
|---|---|
| **Toys** | Your toys. Turn the plug on and it reacts at once; there is no pairing step. Tap a toy to control it. |
| **Share** | Start sharing and send the link or show the QR code. Pick the shared toys and their power limits, set your name, a description and an optional password. |
| **Control** | Scan a QR code, open or paste a link, or pick a room from the public list, and control the toys in it. |
| **Options** | Range, calibration, Intiface, connection (web page, MQTT servers), background operation, appearance and the app version. |

Room links open the app directly (`https://apxxplug.github.io/app…` links are verified for the app, `apxxplug://` links always open it), or share a link to APxxPlug from any messenger.

## Intiface Central and buttplug.io

APxxPlug connects to the **Device Websocket Server** of [Intiface Central](https://intiface.com/central/) and presents the plug as a simple vibrator.
Every buttplug.io client (games, video players, funscript players, XToys and others) can then drive it.

1. In Intiface Central, open **Settings** and turn on **Device Websocket Server** (port 54817).
2. In **Devices**, under **Add New Websocket Device**, set **Protocol Type** to `omobo` and **Device Address** to `APxxPlug` (this field is the device name), then tap **Add Websocket Device**. It shows in the list above the form.
3. Stop and start the server, so it loads the new device.
4. In APxxPlug, open **Options**, enter the address under **Intiface** and tap **Connect**:
   - Intiface Central on the same phone: `ws://127.0.0.1:54817`
   - Intiface on a PC over USB: run `adb reverse tcp:54817 tcp:54817`, then use `ws://127.0.0.1:54817`
   - Intiface on a PC over Wi-Fi: `ws://<pc-address>:54817`. This connection is not encrypted: use a trusted network only.

The `omobo` protocol gives 101 power steps (0 to 100).
While Intiface is in control, the toy screen says so. Touching a control in the app takes control back.

## Remote control and privacy

- Messages go through public MQTT brokers over a secure WebSocket: your phone is on `broker.hivemq.com` and `broker.emqx.io` at the same time, so the other person reaches you through whichever works. You can set your own servers in **Options → Connection**; they replace the default ones, and your public list entry can still be announced on the defaults.
- Every message is padded to a few fixed sizes and encrypted with AES-256-GCM. The key is random and travels only inside the link, after the `#`, which browsers never send to any server. The topics on the broker are derived from the key, so they look random.
- With a password, the link has no key. The key comes from the password (PBKDF2-SHA256, 600 000 rounds, salted with the room) and the other person must type it. Nothing in the link or the list checks the password: a wrong one simply hears nothing.
- Each controller gets its own key with the owner for every sharing session (ECDH), so other people with the link can't read or forge its commands, and past sessions stay secret. Commands carry a sequence number, so a recorded message cannot be replayed; no clocks are involved.
- Everything the owner publishes is signed with a key made for that link (ECDSA P-256), and the room id is the hash of that key. Nobody else can pass for the owner, and two links of the same owner cannot be linked. The brokers store nothing: a room exists only while you share it.
- When a controller leaves or goes silent for 15 seconds, what it was driving stops. If the owner loses every server for 15 seconds, remotely driven toys stop. Controllers see a silent owner as offline within 25 seconds.
- A controller's STOP sets the level to 0. Only the owner can turn a toy off.
- **New link** in the Share tab makes the old link stop working.
- The public list is opt-in. A listed room without a password is open to anyone who sees it, within your power limit. When you take it off the list, the app offers a new link, because someone may have kept the old one.

The full wire format is in [docs/PROTOCOL.md](docs/PROTOCOL.md).
The [web controller](https://apxxplug.github.io/) is a single static page; its source is in [apxxplug/apxxplug.github.io](https://github.com/apxxplug/apxxplug.github.io).
The app does not need the page: two phones with APxxPlug can play without it.

## Supported toys

APxxPlug drives the XMoment **broadcast** toys: 106 models of plugs, prostate massagers, cock rings, panty vibrators, eggs and more.
The full catalog with photos, protocol facts and a feature checklist is in **[docs/DEVICES.md](docs/DEVICES.md)**.

| Toys | Status |
|---|---|
| XMoment **AP81** | Tested. One motor that vibrates and rotates together. |
| The other 105 broadcast models (AP69, AP74, AP89, AP133, QL, SJH, CD, TD, GM series and more) | Same protocol, should work, not tested yet. Reports are welcome. |
| XMoment toys that pair over a Bluetooth connection (GATT) | Not supported. Details in [docs/GATT-DEVICES.md](docs/GATT-DEVICES.md). |

## FAQ

**Is this the official XMoment app?**
No. It is an independent open-source app that speaks the same Bluetooth protocol.

**Does the toy need to be paired?**
No. The plug only listens for Bluetooth advertisements, so there is nothing to pair. Turn it on and it follows the app.

**Can it show the battery level?**
No. The AP81 never transmits anything, so no app can read its battery.

**The toy keeps vibrating after the app was killed.**
The plug keeps the last level it heard. The app sends 0 when it closes, crashes or Bluetooth turns off, but if the system killed it outright the plug cannot hear that: press the button on the plug.
When Bluetooth goes off, the app turns the toy off like STOP, so nothing set meanwhile (by you, a controller or Intiface) starts when Bluetooth comes back: turn it on again.

**Control from a browser stops when the tab is in the background.**
Browsers slow down hidden tabs, so after a few minutes the page cannot say "still here" often enough and the owner drops it: the toy stops when nobody else is in control. Keep the tab in front.

**Remote control stops with the screen off.**
Open **Options → Background operation** and fix what is marked. Some phones also have their own app killer: the same section opens its settings where known, and [dontkillmyapp.com](https://dontkillmyapp.com/) has the details for your brand.

**Is it safe to share a link?**
Only the people who have the link or QR code (and the password, if you set one) can control the shared toys. Use the power limit, and use **New link** or **Stop sharing** whenever you want.

## Build from source

Requirements: JDK 21 and the Android SDK (compileSdk 37).

```sh
./gradlew testDebugUnitTest assembleRelease
adb install app/build/outputs/apk/release/app-release.apk
```

Without signing variables, release builds are signed with the debug key.
Official releases are signed in CI from repository secrets (`APXX_KEYSTORE`, `APXX_KEYSTORE_PASSWORD`, `APXX_KEY_ALIAS`, `APXX_KEY_PASSWORD`).

Release a new version:

```sh
git tag v1.2.3
git push origin v1.2.3
```

The [release workflow](.github/workflows/release.yml) checks that the tag is on `main`, runs the tests, builds the signed APK with version `1.2.3` and publishes it as `APxxPlug.apk`.

## Project layout

```
app/src/main/java/io/github/apxxplug/
├── ControlService.kt      foreground service: owns the toys, mixes local, Intiface and remote control
├── toy/
│   ├── Toy.kt             toy, features (Buttplug v4 types) and the driver interface
│   ├── Protocol.kt        XMoment broadcast frame encoder
│   ├── ToyRadio.kt        AP81 driver: BLE advertising, several sets, level sampled at send time
│   └── Patterns.kt        pattern model and waveform math
├── remote/
│   ├── Mqtt.kt            minimal MQTT 3.1.1 codec
│   ├── RemoteLink.kt      share your toys: room, encryption, public list entry, chat
│   └── RemoteClient.kt    join someone's room, browse the public list
├── intiface/
│   └── IntifaceLink.kt    Intiface Device Websocket client (omobo)
└── ui/                    Jetpack Compose + Material 3
    ├── MainActivity.kt    permissions, links, QR scan, warnings
    ├── App.kt             tabs, chat bar, warnings bar, Toys tab
    ├── ToyScreen.kt       one toy screen for own toys and toys in someone's room
    ├── ShareScreen.kt     Share tab, QR code
    ├── ControlScreen.kt   Control tab: lobby, public list, room
    ├── OptionsScreen.kt   Options tab, vendor autostart screens
    ├── Pad.kt             slider and 2D pad touch control
    ├── Theme.kt           light / dark, Material You, accent colors
    └── Widgets.kt         shared building blocks
app/src/main/res/          strings (values = English, values-pl = Polish), icons
app/src/test/              protocol, crypto, pattern and translation tests
docs/                      protocol notes, screenshots, artwork
```

Dependencies: Jetpack Compose with Material 3, material-kolor (color scheme from an accent color), ZXing (QR codes) and OkHttp (WebSockets). No analytics.

## Contributing

Issues and pull requests are welcome, especially:
- reports from other XMoment broadcast toys (model, what works, what does not),
- translations: copy `app/src/main/res/values/strings.xml` to `values-<language>/` and translate it. The unit tests check that every language has every string.

Please keep the code small and readable, and run `./gradlew testDebugUnitTest` before you open a pull request.

## License

[ISC](LICENSE). The protocol was worked out for interoperability; this repository contains no code from the vendor app.
