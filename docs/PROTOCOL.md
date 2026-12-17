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

The owner's phone and the controllers meet in a room on MQTT 3.1.1 brokers, over a WebSocket (subprotocol `mqtt`), QoS 0, nothing retained.
Default brokers: `wss://broker.hivemq.com:8884/mqtt` and `wss://broker.emqx.io:8084/mqtt`.
The owner is in the room on every broker of its list at the same time; a controller uses one broker, tries it twice, then moves to the next.
The protocol is `v1` (topic prefix `apxxplug/v1/`). Readers ignore fields and types they do not know.

### Brokers

- The owner's **MQTT servers** setting is a list of at most 8 URLs matching `^wss?://[^\s#"<>\\]{1,200}$`. Empty = the default brokers.
- Own servers **replace** the defaults: the room lives only there, and the app browses the public list there.
- **Also announce on default servers**: the owner also connects to the default brokers, but only to send its public list entry
  and answer `ask` there; no room topics. The entry carries `b` (the owner's servers), so viewers on the defaults join through those.
- A controller joins through the `b` list of the link or the entry, in order, and the default brokers when there is none.
  An entry without `b` found on own servers is joined through those same servers.
  The web page (https) can only use `wss://` servers.

### Link

```
https://apxxplug.github.io/app#r=<room>&k=<key>&b=<server>&b=<server>
https://apxxplug.github.io/app#r=<room>&c=<check>                       (password room)
apxxplug://join#r=<room>&k=<key>                                        (always opens the app)
```

- `r`: room id, 16 characters of base64url: the first 12 bytes of SHA-256 of the owner's public key (see Signatures).
- `k`: room key, 43 characters of base64url (32 random bytes). Missing when the room has a password.
- `b`: one per own server of the owner, in order, each URL-encoded. Missing when the owner uses the default brokers.
- Exactly one of `k` and `c`. At most 8 `b`, each must be a valid server (see Brokers): a link with a bad one is rejected
  as a whole, never joined through the defaults instead.
- `c`: key check of a password room, 8 characters: base64url of the first 6 bytes of SHA-256(`"apxxplug-check\n"` + key).
  A controller compares it with the key from the typed password, so a wrong password shows at once.
  It allows offline guessing, but so does any message from the room; PBKDF2 slows both, and the app requires 8 characters.

With a password, the key is `PBKDF2-HMAC-SHA256(password, salt = "apxxplug:" + room, 150000 iterations, 32 bytes)`.
The page part is free: any URL whose fragment parses as a room is a room link, whatever the scheme and host, so own frontends work.
The app opens `https://apxxplug.github.io/app…` links as verified App Links, `apxxplug://` links, shared text, scanned QR codes and pasted links.

### Topics

| Topic | Sender | Content |
|---|---|---|
| `apxxplug/v1/<room>/i` | owner, signed | info (see Toys and features) |
| `apxxplug/v1/<room>/s` | owner, signed | state (see Toys and features) |
| `apxxplug/v1/<room>/c` | controllers, signed | commands |
| `apxxplug/v1/<room>/m` | owner, signed | chat line: `from` (controller id, empty for the owner), `name`, `text`, `now`; or a join/leave line: `event` instead of `text` |
| `apxxplug/v1/pub/<room>` | owner, signed | public list entry, plain JSON (see below) |
| `apxxplug/v1/ask` | list viewers | empty message: listed owners answer with their entry |

The broker keeps no data about a room, and a room exists only while its owner is online.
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
The same rule holds for `i` and `m`, each with its own last `now` (reset on every join).
A validly signed `s` dropped only for the 10 minute gap means the controller's clock is off: it says "Check your device clock".
A controller keeps `want: true` in its `hello` until it has both heard from the owner and has an `i`.
The owner's `now` never goes back, even when its clock is set back.

### Toys and features

A room carries many toys. Each toy has features named after [Buttplug spec v4](https://buttplug.io) device features
(`buttplug_core`, `DeviceFeatureOutput` / `DeviceFeatureInput`), in snake_case, so any buttplug device maps 1:1.

- Output types: `vibrate`, `rotate`, `oscillate`, `constrict`, `temperature`, `led`, `position`, `hw_position_with_duration`, `spray`.
- Input types: `battery`, `rssi`, `button`, `pressure`, `depth`, `position`.

Readers ignore types they do not know. Info `i`:

```json
{"name": "Lunar Pixel 73", "desc": "", "now": 1765000000000, "presets": [<pattern>, ...],
 "toys": [{"id": "apxx", "name": "APxx", "kind": "ap81", "cap": 100,
           "features": [{"i": 0, "out": "vibrate", "steps": 100, "desc": ""}],
           "inputs": []}]}
```

Controllers trim what the owner sends before use: `name` to 80 characters, `desc` to 2000, toy names to 80, `kind` to 32,
at most 32 toys with an `id` of 1 to 64 characters, `cap` to 0..100, and in the state non-finite numbers dropped or replaced,
`level` to 0..100, `speed` to 0.1..10, `out` to -1..1.

- `name`: the owner's name ("Your name" in the app), also used in chat.
- `id`: stable, unique in the room. `kind`: free string for icons and labels (`ap81` today).
- `features[].i`: index used in commands. `steps`: resolution; values travel as floats 0..1 and the owner quantizes.
  `rotate` takes -1..1 (the sign is the direction, as buttplug's signed rotate value), `hw_position_with_duration` takes a value 0..1 plus `ms`.
- `cap`: power limit for remote control, 0..100 %, applied by the owner to every output of the toy.

State `s`:

```json
{"online": true, "now": 1765000000000, "controllers": 2, "slots": 0, "in": ["<id>"],
 "toys": [{"id": "apxx", "on": true, "source": "remote", "by": "<controller id>",
           "level": 40, "speed": 1.0, "pattern": <pattern>, "out": [0.32], "inputs": {"battery": 0.8}}]}
```

- `on: false`: the owner turned the toy off (its STOP). Commands for it are ignored until the owner turns it on.
- `source`: `local`, `intiface` or `remote`; `by`: the controller id when `remote` (a controller shows "You" for its own id).
- `out`: output per feature now, 0..1 (after the power limit, before the toy's own calibration).
- `slots` is the most controllers at once (with a limit), `in` the ids that are inside. A controller that is not in `in` while `in` is full waits.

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
Toy commands carry `toy` (an id from info); unknown or unshared ids are ignored. The owner applies `cap` and the toy's on/off to all of them.

| `type` | Fields | Effect |
|---|---|---|
| `hello` | `want`, `name` | keep-alive, every 5 s. `name`: the controller's chat name, for join and leave lines. A controller that is silent for 15 s is gone. `want: true`: send `i` and `s`. |
| `bye` | | the controller left; its place is free at once |
| `level` | `toy`, `level` 0..100 | main power |
| `speed` | `toy`, `speed` 0.1..10 | pattern tempo |
| `pattern` | `toy`, `pattern`, `restart` | play a pattern; `restart: false` keeps its phase (live tweaks) |
| `stop` | `toy` (omit = every toy) | level 0. Not the owner's off. |
| `out` | `toy`, `values`: `[{"i": 0, "v": 0.5, "ms": 300}]` | direct output per feature, buttplug style; features not named keep theirs. Overrides the pattern until the next `level` or `pattern`, or until another source (the owner, Intiface) takes the toy. `i` is the feature's `i` from info. |
| `chat` | `name`, `text` | chat line, sent on to everyone on `m` |

The high level path (level × pattern × tempo) is what the app and the page use; `out` gives a controller, or a buttplug client bridged through one,
full control of every feature. Values outside the feature's range are clamped; unknown indexes and non-numbers are skipped.

When a controller leaves (`bye` or silence), the owner's app stops every toy that controller was driving. When the last controller is gone while remote control is active, or the owner restarts the room (new servers, public list), it stops all remotely driven toys. Commands with a `ts` older than the start of the room run are dropped, so a recording from an earlier run cannot be replayed.

### Chat

A controller sends a line as a `chat` command; the owner sends it on to the room on `m`, signed, with the controller id in `from`.
So a line reaches controllers on every broker, and nobody can write in someone else's name. The owner writes on `m` directly,
and only while someone is in. Text is one line, control characters and runs of whitespace become one space, at most 500 characters;
names at most 32. The owner relays at most one line per 300 ms per controller. A reader drops a line whose `now` is not newer
than the last line's, or more than 10 minutes from its own clock (a replay). Nothing is stored: each app or page keeps
the lines in memory only while it is open.

Join and leave: when the owner accepts a new controller, and when one leaves (`bye` or 15 s of silence), it sends on `m`
`{"from": "<id>", "name": "<name>", "event": "join" | "leave", "now": …}` with no `text`, and adds the line to its own chat.
The name is the last one the controller gave in `hello` (`?` if none). Readers show it as a centered muted line
("X joined" / "X left"), ignore an `event` they do not know, and do not count these lines as unread.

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
{"name": "…", "desc": "…", "ts": 1765000000000, "k": "<key, only without a password>", "c": "<key check, only with a password>",
 "b": ["<own server>", "…"]}
```

`b` is there when the owner is not on the default brokers. Viewers drop an entry without exactly one of `k` and `c`,
or with more than 8 or an invalid `b`, and cut `name` to 80 and `desc` to 300 characters. An owner that never was on the list sends nothing on its list topic,
not even an empty message, so its room id stays unknown.

Viewers hide entries older than 5 minutes; an empty payload removes the entry. Viewers check the signature and the key format and show the text as plain text.

## Intiface

APxxPlug connects to Intiface Central's Device Websocket Server (default `ws://127.0.0.1:54817`) and sends the handshake

```json
{"identifier": "APxxPlug", "address": "<random 12 hex digits, fixed per install>", "version": 0}
```

Intiface's device configuration maps that identifier to the `omobo` protocol, so Intiface sends binary frames `a1 04 04 01 <level 0..100> ff 55`.
