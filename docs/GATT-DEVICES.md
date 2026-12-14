# GATT devices (not supported)

The XMoment app also drives toys that need a Bluetooth **connection** (GATT).
**APxxPlug does not support them.** They use a different protocol from the AP81 and the other [broadcast toys](DEVICES.md).
This page lists all **60 models** (63 catalog entries) and what is known about them, so owners can tell what they have and developers have a place to start.

> APxxPlug is an unofficial project. Model names and product images belong to their makers. The images are product shots from the vendor catalog, shown only to help you recognise a toy.

## Contents

- [Broadcast or GATT?](#broadcast-or-gatt)
- [At a glance](#at-a-glance)
- [Bluetooth names](#bluetooth-names)
- [Protocol notes](#protocol-notes)
- [Butt plugs](#plugs) (11)
- [Prostate massagers](#prostate) (6)
- [Cock rings and chastity](#rings) (3)
- [Panty and butterfly vibrators](#panty) (5)
- [G-spot wearables](#gspot) (5)
- [Rabbits and strapless vibrators](#rabbits) (10)
- [Masturbators](#male) (5)
- [Dildos and other toys](#other) (2)
- [Generic and placeholder entries](#generic) (13)
- [Adding support](#adding-support)
- [Where this data comes from](#where-this-data-comes-from)

<a id="broadcast-or-gatt"></a>

## Broadcast or GATT?

| | Broadcast toys ([list](DEVICES.md)) | GATT toys (this page) |
|---|---|---|
| APxxPlug | Supported | **Not supported** |
| Link | None. The toy listens to advertisements. | A connection, like headphones. |
| Phones at once | Any number, the toy follows whoever sends | One. The toy stops listening to others. |
| Encryption | XOR with one key byte | Table cipher with a rolling key |
| Channels | 1 | 1, 2 or 3 |
| Extras | Light toggle on some models | Heating, light, air pump, pressure sensor |
| Battery | Not shown by the vendor app | Reported back by the toy |

**How to tell:** if your phone or nRF Connect can *connect* to the toy and you see service `0x1000`, it is a GATT toy. If the vendor app finds the toy but nothing can connect to it, it is a broadcast toy.

<a id="at-a-glance"></a>

## At a glance

| Feature | Models |
|---|---:|
| 1 channel | 22 |
| 2 channels | 26 |
| 3 channels | 12 |
| Air pump or suction | 5 |
| 🔥 Heating | 4 |
| 💡 Light | 15 |
| Electro-stimulation | 0 (the app has the code, no listed toy uses it) |

<a id="bluetooth-names"></a>

## Bluetooth names

The vendor app recognises a toy only by its advertised name. A scanner such as nRF Connect shows the same name.

| Name | Models |
|---|---|
| `QNB2` | QuNan-GB02-ZHT, ZD108, ZD136, ZD141, ZD168, ZD179, ZD180, ZD240 |
| `MQ12` | AP76, MQ-012, QL008, QL028, QL034, QL050 |
| `WS02` | Amazon-CD114, CD106, CD114, SZ096 |
| `MQ16` | AP65, AP91, MQ-016 |
| `XLGS` | AP124, AP143, AP96 |
| `JT18` | JT-JT118, JY118 |
| `MQ02` | CD107, CD69 |
| `YC23` | AP122, AP145 |
| `ZG08` | SJH167, SJH168 |
| `ZHBG` | XLQ26, XLQ27 |
| `A463` | QL027 |
| `ASL1` | ASL17 |
| `CS01` | CS01-APP |
| `CS06` | CS06-APP |
| `DT01` | ZCS01-APP-YK |
| `HT01` | ZHT-01 |
| `HT02` | ZHT-02 |
| `HT03` | ZHT-03 |
| `KWL2` | MQ093 |
| `MQ01` | CD96 |
| `MQLX` | jelivvys |
| `NDRX` | 后庭RX |
| `QD11` | XLQ33 |
| `QN47` | QN-047 |
| `T294` | ZD139 |
| `T345` | ZD140 |
| `UZ35` | ZD181 |
| `WS01` | ZHT-WS01 |
| `WS03` | MM12345 |
| `WS04` | AP82 |
| `WS05` | CD108 |
| `X108` | FJB15 |
| `XM15` | CD35 |
| `XM73` | AP43 |
| `YQ02` | WB-0823 |
| `YXFL` | XLQ44 |

<a id="protocol-notes"></a>

## Protocol notes

Read from the official app, **not tested on any GATT toy**. Treat it as a map, not a specification.

### Connection

| | UUID |
|---|---|
| Service | `00001000-0000-1000-8000-00805f9b34fb` |
| Write | `00001001-0000-1000-8000-00805f9b34fb` |
| Notify | `00001002-0000-1000-8000-00805f9b34fb` (enable notifications to get replies) |

### Frame

Every command is 12 bytes before encryption:

```
23 5A 00 00 01 CMD a b c d e SUM
SUM = low byte of the sum of bytes 0..10
```

Encryption keeps byte 0 and changes bytes 1 to 11 with a key that depends on the previous *encrypted* byte:

```
K      = KEY[out[i-1] & 3][i]
out[i] = ((K ^ in[0] ^ in[i]) + K) & 0xFF        # decrypt: in[i] = K ^ ((out[i] - K) ^ out[0])

KEY[0] = 00 18 98 F7 A5 3D 0D 29 25 50 44 46
KEY[1] = 00 45 6E 6A 6F 78 20 53 2D 31 2E 37
KEY[2] = 00 65 78 20 54 6F 79 73 0A 8E 9D A3
KEY[3] = 00 C5 D6 E7 F8 0A 32 20 6F 62 0D 0A
```

Notifications from the toy use the same cipher.

### Commands

| CMD | Bytes a..e | Used for |
|---|---|---|
| `31` | level | One motor, 0 to 100. |
| `40` | `03` A B | Two motors. |
| `40` | `07` A B C | Three motors. |
| `60` | `03` level pump | Motor plus pump; pump is 0 or 1. |
| `50` | state | Pump on/off for pump-and-sensor toys. |
| `57` | | Pump status query. |
| `80` | level | Heating: 1 on, 0 off. The app asks for confirmation first. |
| `15` | on | Light: 1 on, 0 off. |
| `90` | freq, power | Electro-stimulation (no listed toy). |
| `93` | `0F` A B freq power | Motors plus electro-stimulation (no listed toy). |
| `FE` | | Hand control from the toy buttons over to the app. |

One pump toy with the name `AC695X_1(BLE)` uses a raw 16-byte frame `AA 01 0A 03 level pump 00 …` with no cipher.

Legend: **Channels** is how many outputs the app sets separately. 🔥 heating, 💡 light. **Code** is the vendor catalog ID.

<a id="plugs"></a>

## Butt plugs

Anal plugs that need a connection. Most have two channels, so two motors can run at different levels.

| | Model | Description | Bluetooth name | Channels | Features | Code |
|:---:|---|---|---|:---:|---|---|
| <img src="devices/ap65.webp" width="140" alt="AP65"> | **AP65** | Spiral plug with a round base. | `MQ16` | 2 | Vibration | 2063 |
| <img src="devices/ap76.webp" width="140" alt="AP76"> | **AP76** | Ribbed plug with a wide T-base. | `MQ12` | 2 | Vibration | 2062 |
| <img src="devices/ap82.webp" width="140" alt="AP82"> | **AP82** | Plug with a segmented bulb and an anchor base. | `WS04` | 1 | Vibration | 2029 |
| <img src="devices/ap91.webp" width="140" alt="AP91"> | **AP91** | Spiral plug with a petal-shaped base. | `MQ16` | 2 | Vibration | 2064 |
| <img src="devices/ap96.webp" width="140" alt="AP96"> | **AP96** | Slim plug with a dotted texture and a suction base. | `XLGS` | 2 | Vibration | 2145 |
| <img src="devices/ap122.webp" width="140" alt="AP122"> | **AP122** | Classic tapered plug with a round base. | `YC23` | 1 | Vibration | 2020 |
| <img src="devices/ap124.webp" width="140" alt="AP124"> | **AP124** | Stacked bead plug on a suction base. | `XLGS` | 2 | Vibration | 2148 |
| <img src="devices/ap143.webp" width="140" alt="AP143"> | **AP143** | Slim ribbed plug on a suction base. | `XLGS` | 2 | Vibration | 2147 |
| <img src="devices/ap145.webp" width="140" alt="AP145"> | **AP145** | Glossy tapered plug with a chrome base. | `YC23` | 1 | Vibration | 2140 |
| <img src="devices/cs01-app.webp" width="140" alt="CS01-APP"> | **CS01-APP** | Bulb plug with swirl texture and an air pump (inflatable). | `CS01` | 2 | Vibration + pump | 8011 |
| – | **后庭RX** | "Anal" in Chinese. No image in the catalog. | `NDRX` | 1 | Vibration | 45 |

<a id="prostate"></a>

## Prostate massagers

Prostate probes, most with a cock ring.

| | Model | Description | Bluetooth name | Channels | Features | Code |
|:---:|---|---|---|:---:|---|---|
| <img src="devices/ap43.webp" width="140" alt="AP43"> | **AP43** | Ribbed probe with a perineum arm and a cock ring. | `XM73` | 2 | Vibration | 2068 |
| <img src="devices/ql008.webp" width="140" alt="QL008"> | **QL008** | Ribbed probe with a single cock ring. | `MQ12` | 2 | Vibration | 2067 |
| <img src="devices/ql027.webp" width="140" alt="QL027"> | **QL027** | White probe with a cock ring and a perineum arm. Three channels. | `A463` | 3 | Vibration | 2033 |
| <img src="devices/ql028.webp" width="140" alt="QL028"> | **QL028** | Ribbed realistic probe with a cock ring. | `MQ12` | 2 | Vibration | 2060 |
| <img src="devices/ql034.webp" width="140" alt="QL034"> | **QL034** | Ribbed probe with a double cock ring. | `MQ12` | 2 | Vibration | 2061 |
| <img src="devices/ql050.webp" width="140" alt="QL050"> | **QL050** | U-shaped probe with a perineum massager. | `MQ12` | 2 | Vibration | 2149 |

<a id="rings"></a>

## Cock rings and chastity

Rings and a cage.

| | Model | Description | Bluetooth name | Channels | Features | Code |
|:---:|---|---|---|:---:|---|---|
| <img src="devices/sjh167.webp" width="140" alt="SJH167"> | **SJH167** | Red lips-shaped ring with a tongue. | `ZG08` | 1 | Vibration | 2142 |
| <img src="devices/sjh168.webp" width="140" alt="SJH168"> | **SJH168** | Red ring with a tongue and an LED strip. | `ZG08` | 1 | Vibration | 2141 |
| <img src="devices/zcs01-app-yk.webp" width="140" alt="ZCS01-APP-YK"> | **ZCS01-APP-YK** | Red and black chastity cage with a small remote. | `DT01` | 1 | Vibration | 2018 |

<a id="panty"></a>

## Panty and butterfly vibrators

Wearables held in place by straps or underwear.

| | Model | Description | Bluetooth name | Channels | Features | Code |
|:---:|---|---|---|:---:|---|---|
| <img src="devices/cd114.webp" width="140" alt="CD114"> | **CD114** | Purple butterfly on a strap harness (two catalog entries, plus the Amazon one below). | `WS02` | 1 | Vibration, 💡 light | 201311, 2013 |
| <img src="devices/amazon-cd114.webp" width="140" alt="Amazon-CD114"> | **Amazon-CD114** | Amazon listing of the CD114 butterfly. | `WS02` | 1 | Vibration, 💡 light | 201322 |
| <img src="devices/sz096.webp" width="140" alt="SZ096"> | **SZ096** | Purple butterfly vibrator. | `WS02` | 1 | Vibration, 💡 light | 7001 |
| <img src="devices/cd106.webp" width="140" alt="CD106"> | **CD106** | Red vibrator on a waist harness with leg straps. | `WS02` | 1 | Vibration | 2026 |
| <img src="devices/cd108.webp" width="140" alt="CD108"> | **CD108** | Mint-green panty vibrator. Two channels. | `WS05` | 2 | Vibration | 2028 |

<a id="gspot"></a>

## G-spot wearables

An insertable part with a clitoral arm.

| | Model | Description | Bluetooth name | Channels | Features | Code |
|:---:|---|---|---|:---:|---|---|
| <img src="devices/cd35.webp" width="140" alt="CD35"> | **CD35** | Red ribbed insertable with a flat clitoral arm. | `XM15` | 2 | Vibration | 2066 |
| <img src="devices/cd69.webp" width="140" alt="CD69"> | **CD69** | Pink insertable with a clitoral arm. | `MQ02` | 2 | Vibration | 2031 |
| <img src="devices/cd96.webp" width="140" alt="CD96"> | **CD96** | Pink ribbed insertable on a flat base. | `MQ01` | 1 | Vibration | 2030 |
| <img src="devices/cd107.webp" width="140" alt="CD107"> | **CD107** | Pink realistic insertable with a nubbed clitoral arm. | `MQ02` | 2 | Vibration | 2032 |
| <img src="devices/cs06-app.webp" width="140" alt="CS06-APP"> | **CS06-APP** | Pink realistic insertable with a pump. | `CS06` | 1 | Vibration + pump | 7011 |

<a id="rabbits"></a>

## Rabbits and strapless vibrators

Large toys with three channels: shaft, clitoral arm and a third motor (tip, flicker or thrust).

| | Model | Description | Bluetooth name | Channels | Features | Code |
|:---:|---|---|---|:---:|---|---|
| <img src="devices/zd108.webp" width="140" alt="ZD108"> | **ZD108** | Rabbit with a clitoral sucker and a flicking arm. | `QNB2` | 3 | Vibration, 💡 light | 8005 |
| <img src="devices/zd136.webp" width="140" alt="ZD136"> | **ZD136** | Rabbit with a flicking tongue arm. | `QNB2` | 3 | Vibration, 💡 light | 8004 |
| <img src="devices/zd139.webp" width="140" alt="ZD139"> | **ZD139** | Strapless double-ended vibrator with a sucker. | `T294` | 3 | Vibration | 2050 |
| <img src="devices/zd140.webp" width="140" alt="ZD140"> | **ZD140** | Strapless double-ended vibrator. | `T345` | 3 | Vibration | 2051 |
| <img src="devices/zd141.webp" width="140" alt="ZD141"> | **ZD141** | Rabbit with a multi-finger clitoral arm. | `QNB2` | 3 | Vibration, 💡 light | 8003 |
| <img src="devices/zd168.webp" width="140" alt="ZD168"> | **ZD168** | Rabbit with a sucker and a thrusting shaft. | `QNB2` | 3 | Vibration, 💡 light | 8002 |
| <img src="devices/zd179.webp" width="140" alt="ZD179"> | **ZD179** | Rabbit with a wide sucker head. | `QNB2` | 3 | Vibration, 💡 light | 8001 |
| <img src="devices/zd180.webp" width="140" alt="ZD180"> | **ZD180** | Purple double-ended rabbit. | `QNB2` | 3 | Vibration, 💡 light | 8006 |
| <img src="devices/zd181.webp" width="140" alt="ZD181"> | **ZD181** | Rabbit with a clitoral suction pump. | `UZ35` | 2 | Vibration + suction, 💡 light | 6001 |
| <img src="devices/zd240.webp" width="140" alt="ZD240"> | **ZD240** | Red rabbit with a sucker and a flicking arm (two catalog entries). | `QNB2` | 3 | Vibration, 💡 light | 800711, 8007 |

<a id="male"></a>

## Masturbators

Strokers and glans toys, some with a display, heating or suction.

| | Model | Description | Bluetooth name | Channels | Features | Code |
|:---:|---|---|---|:---:|---|---|
| <img src="devices/fjb15.webp" width="140" alt="FJB15"> | **FJB15** | White automatic cup with a pump (suction). | `X108` | 1 | Vibration + pump | 2065 |
| <img src="devices/xlq26.webp" width="140" alt="XLQ26"> | **XLQ26** | Octopus glans vibrator with a digital display. | `ZHBG` | 1 | Vibration, 💡 light | 2006 |
| <img src="devices/xlq27.webp" width="140" alt="XLQ27"> | **XLQ27** | Helmet-shaped stroker with a digital display. | `ZHBG` | 1 | Vibration, 💡 light | 2007 |
| <img src="devices/xlq33.webp" width="140" alt="XLQ33"> | **XLQ33** | Black open stroker with a tongue (two catalog entries). | `QD11` | 1 | Vibration, 💡 light | 200211, 2002 |
| <img src="devices/xlq44.webp" width="140" alt="XLQ44"> | **XLQ44** | Cat-helmet masturbator with heating. | `YXFL` | 1 | Vibration, 🔥 heating | 2072 |

<a id="other"></a>

## Dildos and other toys

| | Model | Description | Bluetooth name | Channels | Features | Code |
|:---:|---|---|---|:---:|---|---|
| <img src="devices/asl17.webp" width="140" alt="ASL17"> | **ASL17** | Realistic dildo with a suction cup and heating. The catalog uses a photo. | `ASL1` | 2 | Vibration, 🔥 heating | 2017 |
| <img src="devices/jy118.webp" width="140" alt="JY118"> | **JY118** | Pink licking toy with heating. The catalog uses a photo. | `JT18` | 2 | Vibration, 🔥 heating | 2016 |

<a id="generic"></a>

## Generic and placeholder entries

Entries with a placeholder image or none. They still tell you which Bluetooth name belongs to which family.

| | Model | Description | Bluetooth name | Channels | Features | Code |
|:---:|---|---|---|:---:|---|---|
| – | **JT-JT118** | No image. Same Bluetooth name as JY118. | `JT18` | 2 | Vibration | 6 |
| <img src="devices/mm12345.webp" width="140" alt="MM12345"> | **MM12345** | Lingerie photo as placeholder. | `WS03` | 1 | Vibration | 2027 |
| <img src="devices/mq-012.webp" width="140" alt="MQ-012"> | **MQ-012** | Cartoon placeholder for the `MQ12` family (QL008, QL028, QL034, QL050, AP76). | `MQ12` | 2 | Vibration | 2015 |
| <img src="devices/mq-016.webp" width="140" alt="MQ-016"> | **MQ-016** | Cartoon placeholder for the `MQ16` family (AP65, AP91). | `MQ16` | 2 | Vibration, 💡 light | 2014 |
| <img src="devices/mq093.webp" width="140" alt="MQ093"> | **MQ093** | Cartoon placeholder. Pump with a pressure sensor, probably a Kegel or pump toy. | `KWL2` | 1 | Pump + pressure sensor | 1999 |
| – | **QN-047** | No image. | `QN47` | 3 | Vibration | 547 |
| – | **QuNan-GB02-ZHT** | No image. Same Bluetooth name as the ZD rabbits. | `QNB2` | 3 | Vibration | 7 |
| – | **WB-0823** | No image. Heating. | `YQ02` | 2 | Vibration, 🔥 heating | 5 |
| – | **ZHT-01** | No image. | `HT01` | 1 | Vibration | 2 |
| – | **ZHT-02** | No image. | `HT02` | 2 | Vibration | 3 |
| – | **ZHT-03** | No image. | `HT03` | 2 | Vibration | 4 |
| – | **ZHT-WS01** | No image. | `WS01` | 1 | Vibration | 9 |
| – | **jelivvys** | No image. | `MQLX` | 2 | Vibration | 457,852,879 |

## Adding support

APxxPlug has no GATT code today, and nobody on the project owns a GATT toy to test with. Support would need: a connection manager, the cipher above, per-model channel mapping, and controls for heating, light and pumps.

If you own one of these toys and want to help, [open an issue](https://github.com/apxxplug/apxxplug/issues/new/choose) with the model, the Bluetooth name and, if you can, a capture of the official app talking to it.

## Where this data comes from

- **Models, codes, Bluetooth names, channels, features:** the device catalog the official XMoment app downloads at start (channel 104), read in December 2026. Only entries with `isBleDevice = true` are on this page.
- **Features:** `deviceType` gives the channel and pump layout, `isHotDevice` heating, `isRightDevice` light.
- **Protocol notes:** the behaviour of the official app. Not verified on hardware.
- **Descriptions and categories:** written from the product images.
