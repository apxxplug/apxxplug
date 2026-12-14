# Protocols

This page describes the two protocols APxxPlug speaks, so that other apps can interoperate with the toy or with APxxPlug rooms.

- [Toy: XMoment broadcast over BLE advertising](#toy-xmoment-broadcast-over-ble-advertising)
- [Remote rooms: encrypted MQTT](#remote-rooms-encrypted-mqtt)
- [Intiface](#intiface)

## Toy: XMoment broadcast over BLE advertising

The AP81 never accepts a connection and never transmits.
The phone sends each command as BLE advertisement manufacturer data, and the toy listens passively.
The encoding matches the independent implementation in [S0nna/XmomentBridge](https://github.com/S0nna/XmomentBridge), which was tested on an AP69.
A unit test checks that both give the same bytes for every counter and level.

```
manufacturer data: company id 0x5A53, data = 4A 54 AA | 14-byte frame

plain frame:  addr  counter  cmd  p1  p2  00 x8  checksum
byte:         0     1        2    3   4   5..12  13
```

- `addr`: `0xFF` addresses every toy in range. Any other value addresses the toy with that device id.
- `counter`: goes up by 1 on every new command and wraps from 255 to 0. The toy uses it to tell a new command from a repeat.
- Obfuscation: `key = addr ^ 0x68`. XOR bytes 1..12 with `key`. Byte 13 is the low byte of the sum of bytes 0..12, after the XOR.

| cmd | Meaning | Parameters |
|---|---|---|
| `0x33` | vibrate | `p1` = motor A 0..100, `p2` = motor B 0..100. Single-motor toys get the same value in both. |
| `0x20` | start | sent once when a controller starts |
| `0x10` | battery or presence query | the AP81 does not answer |
| `0x21` | power off | the AP81 ignores it |
| `0x50` | lamp or heater toggle | only toys that have one |

The AP81 has one motor that vibrates and rotates at the same time. It ignores `p2`.
Below about 15 % the motor only hums; APxxPlug maps levels 1..100 onto `floor..100` (the start threshold, 15 by default).

Patterns are not part of the protocol: a controller plays a waveform by sending a new level many times per second.

### Smooth playback

Android's shortest legacy advertising interval is 100 ms, and the toy scans only part of the time.
With one advertising set, each frame is on air once or twice and the toy misses some of them, so patterns stutter.
APxxPlug runs 3 advertising sets with the same data, sends a new frame every 80 ms (adjustable from 30 to 200 ms), and reads the wanted level at the moment a frame goes out.
A steady level is repeated for 2 s and then the radio goes quiet until the level changes. The toy keeps its last level.

## Remote rooms: encrypted MQTT

The owner's phone and the controllers meet in a room on a public MQTT 3.1.1 broker, over a secure WebSocket (subprotocol `mqtt`), QoS 0.
Default brokers: `wss://broker.hivemq.com:8884/mqtt`, then `wss://broker.emqx.io:8084/mqtt`.

### Link

```
https://apxxplug.github.io/#r=<room>&k=<key>&b=<broker>
```

- `r`: room id, 16 characters of base64url (12 random bytes).
- `k`: room key, 43 characters of base64url (32 random bytes). Missing when the room has a password.
- `b`: broker URL, only when it is not the default one.

With a password, the key is `PBKDF2-HMAC-SHA256(password, salt = "apxxplug:" + room, 150000 iterations, 32 bytes)`.

### Topics

| Topic | Retained | Sender | Content |
|---|---|---|---|
| `apxxplug/v1/<room>/i` | yes | owner | info: `title`, `desc`, `cap` (power limit), `presets` (list of patterns) |
| `apxxplug/v1/<room>/s` | yes | owner | state: `level`, `out`, `speed`, `source`, `pattern`, `controllers`, `online`, `now` |
| `apxxplug/v1/<room>/c` | no | controllers | commands |
| `apxxplug/v1/pub/<room>` | yes | owner | public list entry, plain JSON (see below) |

Every payload on the room topics is `iv (12 bytes) | AES-256-GCM ciphertext and tag`, with the topic string as additional authenticated data.
A message copied to another topic does not decrypt.

The owner's MQTT last will sets the state to `{"online": false}`.

### Commands

Every command carries `id` (controller id), `seq` (increasing per controller) and `ts` (milliseconds, owner's clock: controllers correct their clock with the `now` field of the state).
The owner drops commands that are older than 60 s or not newer than the last `seq` of that controller.

| `type` | Fields | Effect |
|---|---|---|
| `hello` | | keep-alive, every 5 s. A controller that is silent for 20 s is gone. |
| `level` | `level` 0..100 | main power |
| `speed` | `speed` 0.1..10 | pattern tempo |
| `pattern` | `pattern`, `restart` | play a pattern; `restart: false` keeps its phase (live tweaks) |
| `stop` | | level 0 |

When the last controller is gone while remote control is active, the owner's app stops the toy.

### Pattern object

```json
{"name": "Wave", "shape": "SINE", "period": 4, "low": 0.2, "high": 1, "duty": 0.5, "steps": 4,
 "envelope": "NONE", "envelopePeriod": 30, "depth": 0.5, "jitter": 0}
```

`shape` is one of `CONSTANT SINE TRIANGLE SQUARE SAW_UP SAW_DOWN PULSE HEARTBEAT STAIRS RANDOM_SMOOTH RANDOM_STEP`,
`envelope` one of `NONE WAVE BUILD RANDOM`. The waveform math is in [Patterns.kt](../app/src/main/java/io/github/apxxplug/toy/Patterns.kt).

### Public list

An owner who opts in publishes a retained plain JSON entry:

```json
{"title": "…", "desc": "…", "ts": 1765000000000, "k": "<key, only without a password>"}
```

It is republished every 60 s; viewers hide entries older than 5 minutes. An empty retained payload removes the entry.
Anyone can write to these topics, so viewers validate the room id and key format and show the text as plain text.

## Intiface

APxxPlug connects to Intiface Central's Device Websocket Server (default `ws://127.0.0.1:54817`) and sends the handshake

```json
{"identifier": "AP81", "address": "<random 12 hex digits, fixed per install>", "version": 0}
```

Intiface's device configuration maps that identifier to the `omobo` protocol, so Intiface sends binary frames `a1 04 04 01 <level 0..100> ff 55`.
