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
With one advertising set, each frame is on air once or twice and the toy misses some of them, so patterns skip.
APxxPlug runs 3 advertising sets with the same data, sends a new frame every 80 ms, and reads the wanted level at the moment a frame goes out.

The toy accepts any frame whose counter differs from the last one it took, older counters included (tested on AP81: only an exact repeat is ignored).
So two different frames must never be on air at the same time, or the toy flips between them.
Sets cannot be updated at once, so every frame goes in three steps: pause all sets, write the new frame, resume them.
A resumed set sends its first packet at once, so each frame gets one packet per set right away.
80 ms is tuned to the 100 ms interval: at 100 ms and above, late repeats of the old frame mix in; well below 80 ms the switch steps (about 25 ms) eat the airtime.

After a level change, new frames keep going for 2 s, then no new frames are made until the level changes.
The sets keep sending the last frame the whole time, so a toy that missed it, or comes back into range, still gets it. The toy keeps its last level.

## Remote rooms: encrypted MQTT

The owner's phone and the controllers meet in a room on public MQTT 3.1.1 brokers, over a secure WebSocket (subprotocol `mqtt`), QoS 0.
Default brokers: `wss://broker.hivemq.com:8884/mqtt` and `wss://broker.emqx.io:8084/mqtt`.
The owner is in the room on every broker of its list at the same time; a controller uses one broker, tries it twice, then moves to the next.

### Link

```
https://apxxplug.github.io/#r=<room>&k=<key>&b=<broker>&d=1
https://apxxplug.github.io/#r=<room>&c=<check>            (password room)
```

- `r`: room id, 16 characters of base64url: the first 12 bytes of SHA-256 of the owner's public key (see Signatures).
- `k`: room key, 43 characters of base64url (32 random bytes). Missing when the room has a password.
- `b`: the owner's own broker. Missing when the owner uses the default brokers.
- `d=1`: with `b`, the owner is on the default brokers too. Controllers try `b` first, then the defaults.
- `c`: key check of a password room, 8 characters: base64url of the first 6 bytes of SHA-256(`"apxxplug-check\n"` + key).
  A controller compares it with the key from the typed password, so a wrong password shows at once.
  It allows offline guessing, but so does any message from the room; PBKDF2 slows both, and the app requires 8 characters.

With a password, the key is `PBKDF2-HMAC-SHA256(password, salt = "apxxplug:" + room, 150000 iterations, 32 bytes)`.
The web page accepts only `wss://` in `b` (an https page cannot open `ws://`); the app accepts both.

### Topics

| Topic | Sender | Content |
|---|---|---|
| `apxxplug/v1/<room>/i` | owner, signed | info: `title`, `desc`, `cap` (power limit), `presets` (list of patterns) |
| `apxxplug/v1/<room>/s` | owner, signed | state: `level`, `out`, `speed`, `source`, `pattern`, `paused`, `controllers`, `online`, `now`, and with a limit `slots` and `in` |
| `apxxplug/v1/<room>/c` | controllers, signed | commands |
| `apxxplug/v1/<room>/m` | owner, signed | chat line: `from` (controller id, empty for the owner), `name`, `text`, `now` |
| `apxxplug/v1/pub/<room>` | owner, signed | public list entry, plain JSON (see below) |
| `apxxplug/v1/ask` | list viewers | empty message: listed owners answer with their entry |

Nothing is retained: the broker keeps no data about a room, and a room exists only while its owner is online.
A controller sends `hello` with `want: true` until it has heard from the owner; the owner answers with `i` and `s`.
With no owner there is no answer, and the controller waits. On connect the owner sends `i` and `s` once for controllers already waiting,
and clears anything retained on its room topics.
The owner sends `s` only while at least one controller is in: on every change (at most about 6 per second) and every 10 s as a heartbeat.
A controller that hears no valid `s` for 25 s shows the owner as offline and, with more than one broker, moves to the next broker.

Every payload on the room topics is `iv (12 bytes) | AES-256-GCM ciphertext and tag`, with the topic string as additional authenticated data.
A message copied to another topic does not decrypt.

When the owner stops sharing, it sends `{"online": false}`: controllers in the room wait. There is no MQTT last will: a crashed owner
is noticed by silence. A controller drops an `s` whose `now` is not newer than the last one, or more than 10 minutes from its own clock:
that is a replay of an old message. So the controller's clock must be within 10 minutes of the owner's.
The owner's `now` never goes back, even when its clock is set back.

`paused: true`: the owner pressed STOP. Every command but `chat` is ignored until the owner resumes.
`slots` is the most controllers at once, `in` the ids that are inside. A controller that is not in `in` while `in` is full waits.

### Signatures

The key alone does not prove who wrote a message: everyone with the link has it, and anyone can write any topic.
So the owner signs info, state and the list entry with ECDSA P-256 / SHA-256. Each room has its own key pair: a new link is a new identity.
Controllers sign their commands the same way, with a key pair made for each join.

```json
{"d": "<data as JSON text>", "pk": "<public key, raw 65 bytes, base64url>", "sig": "<raw r||s, 64 bytes, base64url>"}
```

The signature covers `<topic> + "\n" + d`. A reader checks that the first 12 bytes of SHA-256(`pk`) are the room id, then the signature.
For a command, the first 12 bytes of SHA-256(`pk`) are the controller id: nobody else can send in that controller's name,
so nobody can kick it out with a fake `bye` or block it with a high `seq`. A new key per join also means a controller cannot be
recognized across rooms.
On `i`, `s`, `c` and `m` this object is what gets encrypted.

Readers ignore anything that does not decrypt or does not verify. Answers to `want` go out at most once a second.
Someone with the room key can still make up new controller ids; a limit on controllers (`slots`) can be filled that way.

### Commands

Every command carries `seq` (increasing per controller) and `ts` (milliseconds, owner's clock: controllers correct their clock with the `now` field of the state).
The controller id comes from the signature. The owner drops commands that are older than 60 s or not newer than the last `seq` of that controller.
`want` is answered before the time check, so a controller with a wrong clock still gets `now`.

| `type` | Fields | Effect |
|---|---|---|
| `hello` | `want` | keep-alive, every 5 s. A controller that is silent for 15 s is gone. `want: true`: send `i` and `s`. |
| `bye` | | the controller left; its place is free at once |
| `level` | `level` 0..100 | main power |
| `speed` | `speed` 0.1..10 | pattern tempo |
| `pattern` | `pattern`, `restart` | play a pattern; `restart: false` keeps its phase (live tweaks) |
| `stop` | | level 0 |
| `chat` | `name`, `text` | chat line, sent on to everyone on `m` |

### Chat

A controller sends a line as a `chat` command; the owner sends it on to the room on `m`, signed, with the controller id in `from`.
So a line reaches controllers on every broker, and nobody can write in someone else's name. The owner writes on `m` directly,
and only while someone is in. Text is one line, control characters and runs of whitespace become one space, at most 500 characters;
names at most 32. The owner relays at most one line per 300 ms per controller. A reader drops a line whose `now` is not newer
than the last line's, or more than 10 minutes from its own clock (a replay). Nothing is stored: each app or page keeps
the lines in memory only while it is open.

When the last controller is gone while remote control is active, the owner's app stops the toy.

### Pattern object

```json
{"name": "Wave", "shape": "SINE", "period": 4, "low": 0.2, "high": 1, "duty": 0.5, "steps": 4,
 "envelope": "NONE", "envelopePeriod": 30, "depth": 0.5, "jitter": 0}
```

`shape` is one of `CONSTANT SINE TRIANGLE SQUARE SAW_UP SAW_DOWN PULSE HEARTBEAT STAIRS RANDOM_SMOOTH RANDOM_STEP`,
`envelope` one of `NONE WAVE BUILD RANDOM`. The waveform math is in [Patterns.kt](../app/src/main/java/io/github/apxxplug/toy/Patterns.kt).

### Public list

An owner who opts in sends an entry, signed as above (not encrypted), when a viewer asks on `apxxplug/v1/ask` and every 60 s. The signed data:

```json
{"title": "…", "desc": "…", "ts": 1765000000000, "k": "<key, only without a password>", "c": "<key check, only with a password>"}
```

An owner that never was on the list sends nothing on its list topic, not even an empty message, so its room id stays unknown.

The list lives on the default brokers. Viewers hide entries older than 5 minutes; an empty payload removes the entry. Viewers check the signature and the key format and show the text as plain text.

## Intiface

APxxPlug connects to Intiface Central's Device Websocket Server (default `ws://127.0.0.1:54817`) and sends the handshake

```json
{"identifier": "APxxPlug", "address": "<random 12 hex digits, fixed per install>", "version": 0}
```

Intiface's device configuration maps that identifier to the `omobo` protocol, so Intiface sends binary frames `a1 04 04 01 <level 0..100> ff 55`.
