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
The sets keep sending the last frame, so a toy that missed it, or comes back into range, still gets it. The toy keeps its last level.
Only a steady 0 stops: once it was on air for the whole 2 s, the sets stop until the level changes.

## Remote rooms: encrypted MQTT

Protocol version 1. There are no 1.x users: nothing here is compatible with earlier drafts.

### Overview

- The **owner** (the phone with the toys) opens a **room**. **Controllers** (the app or the page https://apxxplug.github.io/app) join it with a link.
- Everyone meets on public MQTT 3.1.1 brokers over WebSocket (subprotocol `mqtt`), clean session, **QoS 0**, a random 16-character client id per connection, keep-alive 30 s.
  Default brokers: `wss://broker.hivemq.com:8884/mqtt`, `wss://broker.emqx.io:8084/mqtt`.
- A room uses two topics: **O** (owner to everyone) and **C** (controllers to owner). Both are derived from the room key and look random.
- Every payload is padded and sealed with AES-256-GCM. Owner messages are also signed with the owner's room key pair. After the hello, each controller writes with a pairwise key that only it and the owner have.
- Nothing is stored. A room exists only while its owner is online, and the broker never holds data about it.
- QoS 0 loses messages. Commands are idempotent and re-sent until the owner acknowledges them, so a lost STOP is repeated within 1 s.
- No wall clocks anywhere on the control path. Freshness comes from a random **run** id and counters. Only the public list uses a coarse owner time, and it affects only what the list shows.

### Threat model

| Who | Can | Cannot |
|---|---|---|
| Broker, or anyone subscribed to `#` | see IPs, message timing, padded sizes, and the opaque topic pair of a room (stable for a link, so sessions of one link can be linked to each other); drop, delay, reorder, replay or inject messages; see the public list | read or forge any room message; tell which product made the traffic (except through the list topics); work out which list entry belongs to which room topics without the key; make a toy move |
| Outsider with captured traffic of a password room | guess passwords offline: each guess costs PBKDF2 600 000, with a salt bound to the room | find the room's topics without the password, or use a check value (none is published) |
| Key holder (has the link, maybe never joined) | read everything the owner sends (info, state, chat, names of those present); read hellos (names, ids); join, up to the room limit at 1 join/s; replay owner messages (they are dropped by run/`n`) | pass for the owner; read or forge another controller's commands, `bye` or chat; reuse another controller's name; replay commands (seq, pairwise key bound to the run) |
| Controller (joined) | everything a key holder can, plus drive shared toys within `cap` and chat within the budgets | turn on a toy the owner switched off (the STOP latch); exceed `cap`; keep a toy running after it leaves or times out |
| Owner | everything in its room | link a room to its other rooms (each room has its own key pair) |

Out of scope: denial of service by a broker or by a key holder (filling the room, chat up to the budget), timing analysis, a stolen owner phone (it exposes the current run and `K`, but commands and chat on C from runs that have ended stay secret: see Keys).

### Encodings

- `b64u(x)` is base64url without padding. `HKDF(ikm, salt, info, L)` is HKDF-SHA256 (RFC 5869). Strings are UTF-8. `||` means concatenation.
- **Public keys** are raw uncompressed P-256 points, 65 bytes (`04 || X || Y`), so 87 characters in b64u. **Signatures** are ECDSA P-256 / SHA-256, raw `r || s`, 64 bytes. Verifiers accept both high and low `s`.
- In key and salt layouts, `room` and `run` are their raw 12 bytes, and text constants are ASCII.
- JSON: objects only, nesting depth at most 8. Numbers are finite (rounded to 3 decimals by senders). Lengths count Unicode code points.

### Keys

| Name | Bytes | Definition |
|---|---|---|
| owner key pair | P-256 | made when a room link is created, kept for as long as the link lives. Used only for ECDSA signatures. |
| `room` | 12 | `SHA-256(owner public key)[0..12]`, text `b64u` (16 characters) |
| `K`, open room | 32 | random, carried in the link as `k` (43 characters) |
| `K`, password room | 32 | `PBKDF2-HMAC-SHA256(P = NFC(password), S = "apxxplug v1 pw" \|\| room, c = 600000, dkLen = 32)`; the password has at least 8 characters |
| `EK` (room seal key) | 32 | `HKDF(K, room, "apxxplug v1 seal", 32)` |
| `O`, `C` (topics) | 12 each | `b64u(HKDF(K, room, "apxxplug v1 topic o", 12))`, and the same with `"apxxplug v1 topic c"`; each is a 16-character topic with no `/` |
| `run` | 12 | random, new each time the owner starts the room; text `b64u` |
| run key pair | P-256 | owner's ephemeral ECDH key, new with each `run`, used only for ECDH. Its public key is published as `ek` (raw 65 bytes, b64u) in the signed `info`. The private key is erased when the run ends. |
| controller key pair | P-256 | ephemeral, made for each join (one open page or room screen) and kept across reconnects and runs until the user leaves. It signs the controller's hellos and is its ECDH key for `PK`. |
| `id` | 12 | `SHA-256(controller public key)[0..12]`, text `b64u` |
| `PK` (pairwise) | 32 | `HKDF(Z, room \|\| run, "apxxplug v1 pair", 32)`, where `Z` = ECDH X coordinate (32 bytes) of the controller key (the `pk` of its signed hello) and the owner's run key (`ek`) |

The owner's long-term key only signs, and the owner does ECDH only with its run key. A controller's key lives for one join only, so it does both (a WebCrypto page imports it twice, once per algorithm). Because the run key is erased, every run has forward secrecy for commands and chat sent on C: a later theft of the owner phone or of `K` does not open the `PK` traffic of past runs. Traffic sealed with `EK` (owner messages, hellos) is not covered.
A wrong password gives other topics, so the controller only hears silence; after 15 s it shows "Owner offline or wrong password".

### Envelope

```
payload   = IV (12, random) || AES-256-GCM(key, IV, AAD = topic, P) (|P| + 16 tag)
P         = len (2 bytes, big endian) || body (len bytes) || zero bytes up to the bucket size
bucket    = smallest of 256, 1024, 4096, 16384 with 2 + len <= bucket
```

- Payload sizes on the wire are therefore 284, 1052, 4124 or 16412 bytes. Receivers drop any other size, any payload that does not decrypt, and any `len` that does not fit.
- A body that does not fit 16384 is not sent (senders keep within the limits below).
- `key` is `EK` for everything on O and for `hello` on C, and `PK` for every other message on C. List messages are signed but not sealed (see Public list).
- Receivers drop any PUBLISH with the retain flag set. On every connect the owner publishes an empty retained message on O and C, and on its list topic only while it is listed (else it would show its room id), which clears them.

**Signed body** (owner messages on O, `hello`, list entries):

```json
{"d": "<data as JSON text>", "pk": "<public key, b64u>", "sig": "<b64u(sign(topic || 0x0A || d))>"}
```

- Owner: a reader checks `SHA-256(pk)[0..12] == room`, then the signature.
- `hello`: the signer id is `SHA-256(pk)[0..12]`.

**Pairwise body** (every message on C except `hello`): the data JSON itself, with no signature. Sealing with `PK` already proves the sender.
The owner tries `EK` first, then the `PK` of each present controller. That is at most 33 GCM attempts, and the body carries no id in clear.

Every data object has `t` (type). Readers ignore a `t` they do not know, fields they do not know, and caps they do not know.
A known field of the wrong type is ignored. Numbers out of range are clamped, and over-long strings and lists are cut to the limit.
A message whose required fields are missing is dropped.

### Freshness

| Direction | Rule |
|---|---|
| Owner to everyone | every message on O carries `run` and `n` (1, 2, 3 … for each run, shared by all types). A controller keeps `run` and the last `n`, and drops a message with `n <= last`. |
| New run | a controller keeps its current run (the run a state last confirmed it is in) until a state of **another** run lists its own `id` in `ctl`. Ids are fresh for every join, so a replay from an earlier run can never list it, and a replayed info or state of another run never moves it. Before that confirmation it keeps listening to every run (each with its own `n`) and sends hello to the run of the newest info it saw, as well as to its current run. When a confirmed run is superseded by another confirmed run, or the owner `close`s it, it goes into the controller's left set: messages of runs in that set are dropped for the rest of the join. Known limit: until the first confirmation, a replayed past run (info, state, chat or `close`) can show for a moment; the real owner's answer replaces it, and commands are never accepted by a past run. |
| Controller to owner | every message carries `seq`, strictly increasing over the whole join (hello included). The owner keeps the last `seq` of every admitted `id` for the whole run and drops `seq <= last`. |
| Across runs | `PK` depends on `run`, so commands from an earlier run do not decrypt. A `hello` names its `run` (see below). |

The owner keeps at most 256 ids for each run. When the table is full it admits no new ids until the next run, and it never forgets an entry: forgetting one would let an old `seq` be replayed.

### Owner messages (topic O, signed, sealed with `EK`)

Common fields: `t`, `run`, `n`.

**`info`**: sent in answer to a `hello` with `want`, and when the info changes. At most 1 per second.

| Field | Type | Limit | Meaning |
|---|---|---|---|
| `v` | int | `1` | protocol version. A controller that gets another value shows "Update the app" and stops. |
| `caps` | [string] | ≤ 16 × 16 | owner features: `chat`, `out`, `inputs`, `list` |
| `name` | string | 1..32 | owner's name, also its chat name |
| `desc` | string | ≤ 300 | room description |
| `ek` | string | 87 | the run key's public key; the same for the whole run |
| `max` | int | 1..32 | room limit (most controllers at once) |
| `presets` | [pattern] | ≤ 32 | presets the controllers can pick by index |
| `toys` | [toy] | ≤ 16 | shared toys only |

Toy: `id` (1..32, `[A-Za-z0-9._-]`, stable, unique in the room), `name` (≤ 32), `kind` (≤ 32, free text for icons: `ap81`, `buttplug`),
`cap` (0..1, power limit for remote control), `features` (≤ 16), `inputs` (≤ 16).

| Feature field | Type | Meaning |
|---|---|---|
| `i` | int 0..255 | index used in commands, unique in the toy |
| `out` | string | buttplug v4 output type, snake_case: `vibrate`, `rotate`, `oscillate`, `constrict`, `temperature`, `led`, `position`, `hw_position_with_duration`, `spray` |
| `steps` | int 1..10000 | resolution. The owner quantizes wire values to it. |
| `range` | [int, int] | the device's native range (buttplug `Value` range). For information only: wire values never use it. |
| `ms` | [int, int] | `hw_position_with_duration` only: the duration range in ms |

| Input field | Type | Meaning |
|---|---|---|
| `i` | int 0..255 | index, unique among the inputs of the toy |
| `in` | string | `battery`, `rssi`, `button`, `pressure`, `depth`, `position` |
| `range` | [int, int] | native range. State reports values mapped to 0..1 (`rssi`: raw dBm). |

**Wire values.** Outputs are floats 0..1, and `rotate` is -1..1 (the sign is the direction). The owner maps `v` onto `range` with `steps`, after `cap`.
`hw_position_with_duration` also takes `ms`, clamped to `ms`.

**`state`**: sent on change (debounced, at most 4 per second, 250 ms apart), as a heartbeat after 10 s without one, and in answer to `want`.
Sent only while at least one controller is present, or in answer to `want`.

| Field | Type | Meaning |
|---|---|---|
| `ctl` | [{`id`, `name`, `ack`}] | present controllers (≤ 32). `name` is resolved by the owner. `ack` is the `seq` of the last `set` or `read` the owner processed from that controller (applied or refused; `-1` before any). Hellos and chat do not move it. |
| `toys` | [toy state] | one per toy in info |

| Toy state field | Type | Meaning |
|---|---|---|
| `id` | string | toy id |
| `on` | bool | `false` = the owner's STOP latch: output 0, every remote command for the toy refused until the owner turns it on |
| `src` | string | who drives it: `local`, `intiface` or `remote` |
| `by` | string | controller `id` when `src` is `remote` |
| `level` | 0..1 | main level (the peak for a pattern) |
| `speed` | 0.1..10 | pattern tempo |
| `pattern` | pattern | pattern now playing |
| `ph` | float ≥ 0 | phase anchor: pattern time in seconds when this state was built. Controllers render `level × pattern.at(ph + speed × elapsed)` locally from their own monotonic clock. |
| `out` | [{`i`, `v`, `ms`?}] | only while direct per-feature control is on: the commanded value of each feature (not sampled output) |
| `in` | {"<i>": float} | input values the owner has read (battery always, others on `read`); only inputs that changed or are subscribed |

The owner never streams sampled outputs. A playing pattern produces no traffic beyond the heartbeat.

**`chat`**: a chat line relayed or written by the owner. Fields: `from` (`id`, or `""` for the owner), `name` (resolved by the owner), and `text` (1..300).

**`event`**: fields `e` (`join` or `leave`), `id`, `name`. Readers show it as a muted line ("X joined" / "X left"), do not count it as unread, and ignore an `e` they do not know.

**`close`**: the owner stops sharing or restarts the room (a new run follows a restart). Controllers show "Owner left", keep the run in their left set, and wait (their hello continues).

### Controller messages (topic C)

**`hello`** (signed with the controller key, sealed with `EK`): sent at once on connect, then every 5 s, including while waiting for an owner. The signer `pk` is also the controller's ECDH key.

| Field | Type | Limit | Meaning |
|---|---|---|---|
| `seq` | int | > last | see Freshness |
| `run` | string | 16 or `""` | the run it joins; `""` before it has seen one |
| `want` | bool | | send `info` and `state` (before join, after a gap in `n`, or while `info` is missing) |
| `name` | string | 1..32 | chat name. This is the only source of the name. |
| `caps` | [string] | ≤ 16 × 16 | controller features, e.g. `out`, `inputs`. The owner may use them only to choose what to send. |

Every later message is sealed with `PK`. The controller verifies the `pk` of the owner's messages against `room`. When it has a signed `info` of a `run`, it takes `ek` from that info and derives that run's `PK`; the owner derives the same from the `pk` of the hello. Until then it sends only `hello`, with `run: ""` and `want` set.

**`set`**: idempotent desired state of one toy. The controller always sends everything it wants for that toy.

| Field | Type | Meaning |
|---|---|---|
| `seq` | int | |
| `toy` | string | toy id. An unknown or unshared id is refused (still acked). |
| `level` | 0..1 | main level. **A controller's STOP is `{"level": 0}`.** |
| `speed` | 0.1..10 | |
| `pattern` | pattern | play this. The phase restarts only when `shape` differs from the pattern playing, so live tweaks keep the phase and a re-send changes nothing. |
| `preset` | int | index in `info.presets`. Ignored when `pattern` is present. |
| `out` | [{`i`, `v`, `ms`?}] ≤ 16 | direct per-feature values. Features not named keep theirs. Direct mode lasts until a `set` without `out` that has `level`, `pattern` or `preset`, or until another source takes the toy. |

The owner applies a `set` only to a present controller's toy that is shared and `on`.
It clamps everything to the toy's `cap`, sets `src = remote` and `by = id`, and acks the `seq` either way.
**Several controllers at once.** There is no lock. Any present controller may drive any shared toy, and each toy follows the last `set` the owner processed for it (last writer wins, across controllers and across fields: a later `set` with only `level` keeps the pattern another controller chose).
`by` in state always names the controller whose `set` was applied last, and that controller is the one whose leaving stops the toy (Safety 2).
Controllers show it as "You control it" for their own `id`, "Intiface controls it" for `src: intiface`, and "Controlled by: <name>" otherwise, with the name taken from `ctl`.
A controller re-sending a pending `set` can briefly take a toy back. This lasts at most 15 s, the lifetime of a pending set, and only for a `set` the owner never processed, because a processed `set` is acked and no longer re-sent.

**Re-sending.** A `set` stays pending until a `state` shows `ack == seq` of its latest send for the controller's id.
`ack` is the seq of the last processed `set` or `read`, not a high-water mark: a pending set counts as delivered only when `ack` equals the seq of its latest send. A different (larger) `ack` does not prove that this set arrived (a later command may have passed a lost one), so the set is simply re-sent.
Pending sets are re-sent every 1 s and right after every reconnect, each time with a new `seq` (re-sending is safe because `set` is idempotent).
A pending set older than 15 s (by the controller's monotonic clock) is dropped instead, so a long-dead command never comes back.
On a new run the controller drops all pending sets and shows the new state: the owner has stopped everything.

**`read`**: `seq`, `toy`, `i` (an input index), `sub` (bool, optional).
The owner reads the input once and reports it in `in`. With `sub: true` it keeps reporting changes (subject to the state limit of 4 per second) until `sub: false` or until the controller leaves.
Each controller has at most 16 subscriptions.

**`chat`**: `seq`, `text` (1..300). The owner relays it as an owner `chat` within the chat budgets (see Chat), or drops it.

**`bye`**: `seq`. The controller leaves now; the owner treats it as a timeout that happened at once.

### Pattern object

```json
{"name": "Wave", "shape": "SINE", "period": 4, "low": 0.2, "high": 1, "duty": 0.5, "steps": 4,
 "envelope": "NONE", "envelopePeriod": 30, "depth": 0.5, "jitter": 0}
```

| Field | Range | Default |
|---|---|---|
| `name` | ≤ 32 characters | `""` |
| `shape` | `CONSTANT SINE TRIANGLE SQUARE SAW_UP SAW_DOWN PULSE HEARTBEAT STAIRS RANDOM_SMOOTH RANDOM_STEP` | `CONSTANT` |
| `period` | 0.05..600 s | 2 |
| `low`, `high`, `duty`, `depth`, `jitter` | 0..1 | 0, 1, 0.5, 0.5, 0 |
| `steps` | 1..32 | 4 |
| `envelope` | `NONE WAVE BUILD RANDOM` | `NONE` |
| `envelopePeriod` | 0.05..3600 s | 30 |

The math is in [Patterns.kt](../app/src/main/java/io/github/apxxplug/toy/Patterns.kt), and the page has a JS copy. The random shapes are deterministic in `t`, so a local render matches the toy.
The owner refuses a pattern with an unknown `shape` or `envelope`. A controller renders an unknown one as `CONSTANT`.

### Timing

| Constant | Value |
|---|---|
| `hello` interval | 5 s |
| controller timeout (no valid `hello` or command) | 15 s |
| `state` minimum spacing / heartbeat | 250 ms / 10 s |
| `info` and `want` answers, room-wide | at most 1 per second each |
| `set` re-send / pending lifetime | 1 s / 15 s |
| owner silence before a controller shows it offline and moves to the next broker | 25 s |
| owner without any broker before it stops remote toys | 15 s |
| new controllers admitted, room-wide | at most 1 per second |
| minimum presence before a `join` event | 5 s (a controller's first chat line announces it at once, before the line) |
| `hello` signatures checked | at most 20 per second (the rest dropped) |
| chat, room-wide / per controller | 5 lines/s (burst 10) / 1 line/s (burst 3), token buckets |
| list announce / answer to `ask` / list expiry | 60 s / at most 1 per 10 s with 0..2 s random delay / 5 min without a message |

### Owner state machine

| State | On | Does |
|---|---|---|
| start | user shares | new `run` and run key pair (the old private key erased), `n = 0`, empty id table. Connect to every broker of its list, clear retained, subscribe to C. Send nothing until a hello arrives. |
| open | `hello` with `want`, or with another `run` | answer `info` + `state` (rate limits apply) |
| open | `hello` with the current `run`, unknown `id` | admit if under `max`, under 256 ids, and the join rate allows; otherwise ignore (the controller retries in 5 s). Set the name (see Names). The state changes. |
| open | `hello` from a present `id` | refresh its timer; it may change its name |
| open | `set` / `read` / `chat` | as defined above |
| open | `bye`, or 15 s of silence | remove it, stop the toys it drives (Safety), send `leave` if `join` was sent, and the state changes |
| open | the controller has been present 5 s | send `join` |
| open | changes | `state`, debounced; heartbeat every 10 s while anyone is present |
| open | all brokers down for 15 s | stop every remotely driven toy; keep reconnecting with backoff |
| restart | servers or list settings change | stop every remotely driven toy, send `close`, then go to start (new run) |
| stop | user stops sharing | stop remote toys, send `close`, disconnect |

The owner publishes every message on every broker of its list (same bytes, same `n`), and takes C from all of them (duplicates fall to `seq`).

### Controller state machine

| State | On | Does |
|---|---|---|
| idle | opens a link | parse it, derive `K` (PBKDF2 for a password, off the UI thread), `EK`, `O`, `C`; make a key pair; connect to the first broker; subscribe to O; send `hello` (`run: ""`, `want`) |
| waiting | a valid owner `info` | check `pk` against `room`, take `run` and `ek`, derive that run's `PK`, send `hello` with `run` |
| waiting | 15 s without an owner message | "Owner offline or wrong password"; keep sending hello |
| in | a `state` lists its `id` | in the room; show the toys and enable the controls |
| in | `ack == seq` of a pending set's latest send | the set is no longer pending |
| in | a state of its run no longer lists its `id` | it was dropped (timeout): drop pending sets, keep sending hello (re-admitted under the same id) |
| in | a valid `info` of another `run` | derive that run's `PK` and also send `hello` with that run; stay in the current run |
| in | a state of another `run` lists its `id` | put the old run in the left set, drop pending sets, continue in the new run |
| any | 25 s without a valid owner message | show the owner offline; with more brokers, try this one again, then the next |
| any | `close` of its run | "Owner left"; the run goes into the left set; wait as in waiting |
| any | user leaves | send `bye`, disconnect, forget the keys |

A controller uses one broker at a time. It reconnects with backoff: the same broker twice, then the next one.

### Safety

The owner, not the controller, enforces all of these:

1. **STOP latch.** Only the owner switches a toy `on`/`off`. While it is `off` every `set` for it is refused, and output is 0.
2. **A controller leaves** (`bye` or timeout): every toy with `by == id` goes to level 0, and direct mode is cleared.
3. **The last controller is gone**: every toy with `src = remote` goes to level 0.
4. **Room restart or stop**: every toy with `src = remote` goes to level 0 before the new run starts.
5. **Owner offline** (no broker for 15 s): every toy with `src = remote` goes to level 0.
6. **`cap`** limits every remote output. Sharing a toy is the owner's choice, and unshared toys are invisible to controllers.
7. A command never outlives its controller: pending sets expire after 15 s, and commands from an earlier run do not decrypt.

### Names and presence

- A controller's name comes only from its `hello`. The owner normalizes it: control characters removed, runs of whitespace become one space, trimmed, cut to 32, empty becomes `Guest`.
- Names are unique in the room, ignoring case. A name equal to the owner's name or to another present controller's name gets ` 2`, ` 3` … appended (cut to fit).
- `state.ctl` is the only list of who is present. Chat lines and events carry the `id`, plus the name the owner resolved.
- `join` is sent only after 5 s of presence, and `leave` only if `join` was sent, so short visits make no lines.

### Chat

- A controller sends `chat` on C. The owner checks both budgets (room-wide 5/s burst 10, controller 1/s burst 3), normalizes the text (one line, control characters and whitespace runs become one space, 1..300), and relays it on O with `from` and `name`.
- The owner's own lines go straight to O as `chat` with `from: ""`, and only while someone is present. They do not count against the budgets.
- Lines live in memory only, in the app or page that shows them. Nothing is retained or stored.

### Links

```
https://apxxplug.github.io/app#r=<room>&k=<K>[&b=<broker>]...
https://apxxplug.github.io/app#r=<room>&p[&b=<broker>]...          (password room)
apxxplug://join#<same fragment>
```

- `r`: 16 characters. `k`: 43 characters (b64u of 32 bytes). `p`: a flag with no value. There must be exactly one of `k` and `p`.
- `b`: at most 8, each the percent-encoded broker URL `^wss?://[^\s#"<>\\]{1,200}$`, in the owner's order. A link with a bad `b` is rejected as a whole. With no `b`, the default brokers are used. The web page can use only `wss://`.
- Any URL whose fragment parses this way is a room link, whatever the scheme and host. The app opens App Links, `apxxplug://`, shared text, QR codes and pasted links.
- **Web clients** read the fragment, then at once `history.replaceState` to the bare page. They keep `r`, `k` (or the derived `K` of a password room) and `b` only in `sessionStorage`. They never send the fragment anywhere.

### Brokers

- The owner's server setting is a list of at most 8 URLs (same pattern as above). An empty list means the default brokers. Own servers **replace** the defaults.
- **Also list on default servers**: the owner also connects to the defaults, but only for the list topics. Its entry carries `b`, so viewers join through the owner's own servers.
- An entry without `b` found on own servers is joined through those same servers.

### Public list

Fixed, discoverable topics (they must be found without a key): `pl/1/<room>` for entries and `pl/1/ask` for requests.
They are not sealed, only signed: the list is public by design.

| Message | Topic | Content |
|---|---|---|
| entry | `pl/1/<room>` | signed body (owner key) whose `d` is shown below; sent every 60 s while listed, and in answer to `ask` |
| tombstone | `pl/1/<room>` | signed body, `d = {"t": "gone", "at": <seconds>}`; sent when the owner unlists or stops |
| ask | `pl/1/ask` | empty payload; listed owners answer with their entry (at most 1 per 10 s, after a 0..2 s random delay) |

```json
{"t": "entry", "name": "Lunar Pixel 73", "desc": "", "at": 1765000000, "k": "<K, open rooms only>", "pw": true, "b": ["wss://…"]}
```

- `at`: the owner's Unix time in seconds, used only for list order and freshness. `name` ≤ 32, `desc` ≤ 300, exactly one of `k` (43 characters) and `pw: true`, `b` as in Links.
- A password room publishes no key check and no hint.
- Viewers subscribe to `pl/1/+` and send one `ask`. They verify that `SHA-256(pk)[0..12]` equals the `<room>` in the topic, and they verify the signature.
  They drop an entry with `at` more than 5 min in the future or 15 min in the past by their own clock (only the list depends on clocks), and keep per room the message with the highest `at`.
  A tombstone with `at >= entry.at` removes the entry. An entry is hidden after 5 min with no message.
  The list holds at most 300 entries: when it is full, the oldest `at` goes. Viewers drop messages over 2048 bytes and show the text as plain text.
- An owner never listed sends nothing on `pl/1/<room>`, so its room id stays unknown. Room topics O and C cannot be linked to `<room>` without `K`.

### Examples

Owner data (before signing and sealing):

```json
{"t": "info", "run": "q3Zb1xVd0aK9mPLc", "n": 1, "v": 1, "caps": ["chat", "out", "inputs", "list"],
 "name": "Lunar Pixel 73", "desc": "", "max": 4, "presets": [],
 "toys": [{"id": "apxx", "name": "APxx", "kind": "ap81", "cap": 1,
           "features": [{"i": 0, "out": "vibrate", "steps": 100, "range": [0, 100]}],
           "inputs": []}]}

{"t": "state", "run": "q3Zb1xVd0aK9mPLc", "n": 7,
 "ctl": [{"id": "Hk2s9dLx0QpZr1aB", "name": "Ola", "ack": 12}],
 "toys": [{"id": "apxx", "on": true, "src": "remote", "by": "Hk2s9dLx0QpZr1aB", "level": 0.6, "speed": 1,
           "pattern": {"shape": "SINE", "period": 4, "low": 0.2, "high": 1}, "ph": 13.25, "in": {}}]}

{"t": "chat", "run": "q3Zb1xVd0aK9mPLc", "n": 8, "from": "Hk2s9dLx0QpZr1aB", "name": "Ola", "text": "hi"}
```

Controller data:

```json
{"t": "hello", "seq": 11, "run": "q3Zb1xVd0aK9mPLc", "want": false, "name": "Ola", "caps": ["out"]}
{"t": "set", "seq": 12, "toy": "apxx", "level": 0.6, "speed": 1, "preset": 2}
{"t": "set", "seq": 13, "toy": "apxx", "level": 0}
{"t": "set", "seq": 14, "toy": "lush", "out": [{"i": 0, "v": 0.5}, {"i": 1, "v": -0.3}]}
{"t": "read", "seq": 15, "toy": "lush", "i": 0}
```

### Known limitations

- **A wrong password looks like an offline owner.** No check value is published, and a wrong key gives other topics, so the controller hears only silence. After 15 s it shows "Owner offline or wrong password".
- **Topics are stable for a link.** O and C do not change while a link lives, so a broker can tell when the same room is open again and count its sessions. It still cannot read anything, or tie the topics to a list entry, without `K`. Rotating the topics would need a shared clock or a hint in the link.

### Changes from the previous draft

- Readable `apxxplug/v1/<room>/{i,s,c,m}` topics replaced by two key-derived opaque topics. The list moved to neutral `pl/1/…`.
- Message type moved inside the ciphertext. Payloads are padded to 256/1024/4096/16384 buckets.
- Wall clocks (`now`, `ts`, the 10 min / 60 s windows, "check your clock") replaced by `run` + `n` and seq per join. Commands are bound to the run by the pairwise key.
- Signed controller commands replaced by a pairwise key: ECDH between the controller's key and the owner's run key (`ek` in info, new each run, so past runs keep their secrecy). Other key holders can no longer read commands, or chat before the owner relays it.
- `level`/`speed`/`pattern`/`stop`/`out` merged into one idempotent `set`, which the controller re-sends until the owner acks it. Levels are now 0..1 (were 0..100).
- `state` sent only on change (≤ 4/s) and every 10 s, with `pattern` + `ph` for local rendering instead of about 7 sampled `out` messages per second.
- `controllers`/`slots`/`in` replaced by `ctl` [{id, name, ack}] and `info.max`.
- Names come only from `hello`, are made unique by the owner, and the owner's name is reserved. Chat carries `from` + the resolved `name`. Join/leave is rate-limited, with no lines for visits under 5 s. Room-wide chat budget, lines ≤ 300.
- PBKDF2 raised from 150 000 to 600 000 iterations. The password check `c` was removed from links and the list. A password link is now `#r=…&p`.
- List entries: removal only by a signed tombstone (an empty payload no longer removes anything). Cap of 300 entries, viewers reject future `at`, and password rooms publish only `pw: true`.
- Receivers drop retained messages. The owner clears retained data on O, C and its list topic on every connect.
- Owner `close` instead of `{"online": false}`. New safety rule: the owner stops remote toys after 15 s without any broker.
- Toy info gains `range`, `ms` and typed `inputs`. New `read` request with `sub`. `v` and `caps` in info, `caps` in hello.

## Intiface

APxxPlug connects to Intiface Central's Device Websocket Server (default `ws://127.0.0.1:54817`) and sends the handshake

```json
{"identifier": "APxxPlug", "address": "<random 12 hex digits, fixed per install>", "version": 0}
```

Intiface's device configuration maps that identifier to the `omobo` protocol, so Intiface sends binary frames `a1 04 04 01 <level 0..100> ff 55`.
