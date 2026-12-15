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
  <img src="docs/screenshots/my-toy.png" width="200" alt="My toy tab with sliders">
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

**Your toy, on your phone**
- No account, no login, no tracking. Local control works with no internet at all.
- Four control styles: two sliders, two tall vertical sliders, a Lovense-style ball and a 2D pad (power up and down, tempo left and right).
- The ball can stay where you leave it or sink back to zero at a speed you choose (1 to 60 s from 100 %).
- The whole control is the touch target, the ball jumps to your finger, and the phone ticks every 10 %.
- A big STOP button that works as a safeword: it stops the toy and locks out everyone, you included, until you press **Resume**. Also in the notification.
- 17 built-in patterns: wave, breath, pulse, heartbeat, stairs, tide, build-up, tease, storm, edge and more.
- A pattern editor: 11 wave shapes, period, low and high level, duty, steps, a slow envelope and random wobble. Save your own patterns.
- Tempo from 0.25x to 4x for any pattern.
- Start threshold calibration, so the low end of the slider is not wasted on a motor that only hums.
- Keeps running with the screen off (foreground service). Stop and exit from the notification.

**Play together**
- Share your toy with one link. The other person controls it from the APxxPlug app or from any web browser, with no install.
- End-to-end encrypted (AES-256-GCM). The relay sees only random bytes.
- Optional password, a power limit for others, a limit on how many people control at once, a title and a description.
- Optional public list with search, so people can find your toy and play. A listed toy can still have a password.
- **Hand over control**: while someone controls remotely or Intiface is in control, the controls on your phone lock. STOP still works.
- No server of your own needed: the app uses free public MQTT brokers, or your own broker if you prefer.

**Works with everything that speaks buttplug.io**
- Connects to Intiface Central as a websocket device. Games, video and funscript players, XToys and other buttplug.io clients can drive the plug.

**Languages**: English and Polish. The app follows the phone language, or the per-app language setting on Android 13 and newer.

## Screenshots

| My toy | Ball | Pad | Patterns |
|:---:|:---:|:---:|:---:|
| <img src="docs/screenshots/my-toy.png" width="190"> | <img src="docs/screenshots/ball.png" width="190"> | <img src="docs/screenshots/pad.png" width="190"> | <img src="docs/screenshots/patterns.png" width="190"> |

| Pattern editor | Share | Join | Settings |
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
| **My toy** | Control your own plug. Turn the plug on and it reacts at once; there is no pairing step. |
| **Share** | Start sharing and send the link to someone. Set a title, a description, a power limit and an optional password. |
| **Join** | Paste a link from someone, or pick a toy from the public list, and control it. |
| **Settings** | Intiface, toy calibration, your own broker or web page, battery settings, and the app version. |

Links open the app directly when you tap them (Android may ask once which app to use), or you can share a link to APxxPlug from any messenger.

## Intiface Central and buttplug.io

APxxPlug connects to the **Device Websocket Server** of [Intiface Central](https://intiface.com/central/) and presents the plug as a simple vibrator.
Every buttplug.io client (games, video players, funscript players, XToys and others) can then drive it.

1. In Intiface Central, open **Settings** and turn on **Device Websocket Server** (port 54817).
2. In **Devices**, under **Add New Websocket Device**, set **Protocol Type** to `omobo` and **Device Address** to `APxxPlug` (this field is the device name), then tap **Add Websocket Device**. It shows in the list above the form.
3. Stop and start the server, so it loads the new device.
4. In APxxPlug, open **Settings**, enter the address and tap **Connect to Intiface**:
   - Intiface Central on the same phone: `ws://127.0.0.1:54817`
   - Intiface on a PC over USB: run `adb reverse tcp:54817 tcp:54817`, then use `ws://127.0.0.1:54817`
   - Intiface on a PC over Wi-Fi: `ws://<pc-address>:54817`. This connection is not encrypted: use a trusted network only.

The `omobo` protocol gives 101 power steps (0 to 100).
While Intiface is in control, the level in the app is blue. Touching a control in the app takes control back.

## Remote control and privacy

- Messages go through public MQTT brokers over a secure WebSocket: your phone is on `broker.hivemq.com` and `broker.emqx.io` at the same time, so the other person reaches you through whichever works. You can set your own broker in **Settings**, alone or together with the default ones.
- Every message is encrypted with AES-256-GCM. The key is random and travels only inside the link, after the `#`, which browsers never send to any server.
- With a password, the link has no key. The key comes from the password (PBKDF2-SHA256, 150 000 rounds) and the other person must type it. A short check value in the link tells at once whether the password is right.
- Commands carry a sequence number and a timestamp, so a recorded message cannot be replayed. Each controller signs its commands with a key made for that visit, so nobody can kick someone out or send in their name, and a controller cannot be recognized across rooms.
- Everything the owner publishes is signed with a key made for that link (ECDSA P-256), and the room id is the hash of that key. Nobody else can pass for the owner, and two links of the same owner cannot be linked. The brokers store nothing: a room exists only while you share it.
- If everybody leaves for about 20 seconds while they are in control, the toy stops. If the owner goes silent, controllers see it as offline within 25 seconds.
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
When Bluetooth is off, the app also locks like STOP, so nothing set meanwhile (by you, a controller or Intiface) starts when Bluetooth comes back: press **Resume**.

**Control from a browser stops when the tab is in the background.**
Browsers slow down hidden tabs, so after a few minutes the page cannot say "still here" often enough and the owner drops it: the toy stops when nobody else is in control. Keep the tab in front.

**Remote control stops with the screen off.**
Tap the button in the bar at the top of the app to turn off battery optimization for APxxPlug. Some phones also have their own app killer: see [dontkillmyapp.com](https://dontkillmyapp.com/) for your brand.

**Is it safe to share a link?**
Only the people who have the link (and the password, if you set one) can control the toy. Use the power limit, and use **New link** or **Stop sharing** whenever you want.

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
├── ControlService.kt      foreground service: owns the toy, mixes local, Intiface and remote control
├── toy/
│   ├── Protocol.kt        XMoment broadcast frame encoder
│   ├── ToyRadio.kt        BLE advertising: several sets, level sampled at send time
│   └── Patterns.kt        pattern model and waveform math
├── remote/
│   ├── Mqtt.kt            minimal MQTT 3.1.1 codec
│   ├── RemoteLink.kt      share your toy: room, encryption, public list entry
│   └── RemoteClient.kt    join someone's toy, browse the public list
├── intiface/
│   └── IntifaceLink.kt    Intiface Device Websocket client (omobo)
└── ui/
    ├── MainActivity.kt    the four tabs, built in code
    └── Pad.kt             slider, ball and 2D pad touch control
app/src/main/res/          strings (values = English, values-pl = Polish), icons
app/src/test/              protocol, crypto, pattern and translation tests
docs/                      protocol notes, screenshots, artwork
```

The app has one dependency (OkHttp for WebSockets) and no analytics.

## Contributing

Issues and pull requests are welcome, especially:
- reports from other XMoment broadcast toys (model, what works, what does not),
- translations: copy `app/src/main/res/values/strings.xml` to `values-<language>/` and translate it. The unit tests check that every language has every string.

Please keep the code small and readable, and run `./gradlew testDebugUnitTest` before you open a pull request.

## License

[ISC](LICENSE). The protocol was worked out for interoperability; this repository contains no code from the vendor app.
