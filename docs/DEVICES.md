# Supported devices

Every toy on this page speaks the XMoment **broadcast** protocol, the same one as the AP81.
APxxPlug sends its commands to all of them in the same way, so each one should follow the app.
The list holds **106 models** (108 entries in the vendor catalog). It leaves out toys that APxxPlug cannot drive.

> APxxPlug is an unofficial project. Model names and product images belong to their makers. The images are product shots from the vendor catalog, shown only to help you recognise your toy.

## Contents

- [Status at a glance](#status-at-a-glance)
- [Feature checklist](#feature-checklist)
- [Does my toy work?](#does-my-toy-work)
- [Protocol facts](#protocol-facts)
- [Butt plugs and anal beads](#plugs) (16)
- [Prostate massagers](#prostate) (9)
- [Cock ring and anal combos](#combo) (8)
- [Cock rings and penis sleeves](#rings) (22)
- [Panty and clitoral vibrators](#panty) (13)
- [G-spot wearables and couples vibrators](#gspot) (15)
- [Suction, licking and rose toys](#suction) (6)
- [Love eggs](#eggs) (8)
- [Masturbators and glans vibrators](#male) (7)
- [Other](#other) (2)
- [Not on this list](#not-on-this-list)
- [Where this data comes from](#where-this-data-comes-from)

## Status at a glance

| Status | Models | Meaning |
|---|---:|---|
| **Tested** | 1 | Driven by APxxPlug on real hardware: AP81. |
| Untested | 105 | Same protocol and same commands as the tested toy, so they should work. Nobody has confirmed it on the device yet. |

Own one of the untested toys? Please [open an issue](https://github.com/apxxplug/apxxplug/issues/new/choose) with the model name and what happened. One report moves a model to **Tested**.

## Feature checklist

What the broadcast protocol can do, and what APxxPlug does with it.

- [x] **Vibration and motion, 0 to 100 %.** Command `0x33`. For toys that also rotate, thrust or swing (AP81, AP133, AP94), the same level drives that motion, because each of these toys has one control channel.
- [x] **Wake-up.** Command `0x20`, sent once when control starts, as the vendor app does.
- [x] **Patterns, remote control, Intiface / buttplug.io.** Built on top of the level command, so they work with every toy here.
- [ ] **Light on/off.** Command `0x50`, a toggle. The vendor app shows a light button for 11 models, marked 💡 below. APxxPlug does not send it yet.
- [ ] **Battery level.** The vendor app does not show it for broadcast toys either. Toys that advertise put a battery byte in their advertisement; the AP81 does not advertise at all.
- [ ] **Power off.** Command `0x21`. The vendor app has it but never sends it during play; the AP81 ignores it.
- **Not applicable:** second motor, heating, suction pump and electro-stimulation. The vendor catalog lists every broadcast toy with one channel, no heating and no pump. Toys with those features use the GATT protocol (see [Not on this list](#not-on-this-list)).

## Does my toy work?

1. Find the model code. It is on the box, in the manual or in the vendor app (for example `AP81`, `CD136`, `SJH66`).
2. Look it up below. If it is here, it uses the broadcast protocol.
3. Install APxxPlug, turn the toy on and move a slider. There is nothing to pair.
4. Not sure about the model? A BLE scanner such as nRF Connect shows the toy as `ZHTX`, `D015` or `LL18` if it advertises. Some toys, the AP81 among them, only listen and never show up.

## Protocol facts

All toys on this page share one wire format. The full description is in [PROTOCOL.md](PROTOCOL.md).

| | |
|---|---|
| Transport | BLE advertising, manufacturer data, company ID `0x5A53`. No connection, no pairing. |
| Payload | `4A 54 AA` + 14-byte frame `[addr, counter, cmd, p1, p2, 0 x8, checksum]`. |
| Address | `0xFF` reaches every toy in range. The vendor app also uses `0xFF` for play. |
| Obfuscation | XOR of bytes 1 to 12 with `addr ^ 0x68`, byte 13 is the sum of bytes 0 to 12. |
| Channels | One. `p1` and `p2` carry the same level, as in the vendor app. |
| Advertised names | `ZHTX` (106), `D015` (1), `LL18` (1) entries. The name only helps the vendor app find a toy; commands are identical. |
| Commands | `0x33` level, `0x20` wake-up, `0x10` battery query, `0x21` power off, `0x50` light toggle. |

Legend for the tables: **Code** is the vendor catalog ID, 💡 means the toy has a light, **Tested** means confirmed with APxxPlug.

<a id="plugs"></a>

## Butt plugs and anal beads

Insertable anal toys with a flared base. AP is the plug series, LAZHU are bead sticks.

| | Model | Description | Code | Status |
|:---:|---|---|---|---|
| <img src="devices/ap81.webp" width="140" alt="AP81"> | **AP81** | Tapered plug with spiral ridges and an anchor base. One motor vibrates and rotates the tip at the same time. | 2049 | **Tested** |
| <img src="devices/ap69.webp" width="140" alt="AP69"> | **AP69 💡** | Small pink plug with spiral ridges and a T-base. | 2008 | Untested |
| <img src="devices/ap74.webp" width="140" alt="AP74"> | **AP74** | Slim tapered plug with a beaded neck and an anchor base. | 2135 | Untested |
| <img src="devices/ap89.webp" width="140" alt="AP89"> | **AP89** | Egg-shaped plug with a scaled texture and a round base. Advertises as `D015`, not `ZHTX`. | 2054 | Untested |
| <img src="devices/ap112.webp" width="140" alt="AP112"> | **AP112 💡** | Large bulb plug with swirl texture and a wide round base. | 2003 | Untested |
| <img src="devices/ap118.webp" width="140" alt="AP118"> | **AP118** | Small smooth tapered plug on a block base. | 2042 | Untested |
| <img src="devices/ap133.webp" width="140" alt="AP133"> | **AP133** | Long plug whose head swings and rotates (shown with motion arrows). | 2115 | Untested |
| <img src="devices/ap135.webp" width="140" alt="AP135"> | **AP135** | Mini plug with a flat T-base. | 2080 | Untested |
| <img src="devices/ap136.webp" width="140" alt="AP136"> | **AP136** | Plug with a realistic textured head and an anchor base. | 2074 | Untested |
| <img src="devices/ap92.webp" width="140" alt="AP92"> | **AP92** | Bulb plug with a curved perineum arm. | 2093 | Untested |
| <img src="devices/ap94.webp" width="140" alt="AP94"> | **AP94** | Long plug with a ribbed, ringed shaft and a wide anchor base. | 2035 | Untested |
| <img src="devices/ap94-h.webp" width="140" alt="AP94-H"> | **AP94-H** | The AP94 shape with a long thin tail. | 2036 | Untested |
| <img src="devices/cd163.webp" width="140" alt="CD163"> | **CD163** | Plug with a realistic textured head and an anchor base. | 2086 | Untested |
| <img src="devices/lazhu06.webp" width="140" alt="LAZHU06"> | **LAZHU06 💡** | Pink anal beads, four graduated balls on a T-base. | 2009 | Untested |
| <img src="devices/lazhu14.webp" width="140" alt="LAZHU14"> | **LAZHU14** | Long stick of black anal beads with a perineum base. | 2092 | Untested |
| <img src="devices/lazhu29.webp" width="140" alt="LAZHU29"> | **LAZHU29** | Curved bead stick with an anchor base. | 2075 | Untested |

<a id="prostate"></a>

## Prostate massagers

Curved anal toys for the prostate. Most add a perineum arm or a cock ring.

| | Model | Description | Code | Status |
|:---:|---|---|---|---|
| <img src="devices/ql031.webp" width="140" alt="QL031"> | **QL031** | Ribbed thrusting-style head with a flexible loop for the scrotum. | 2039 | Untested |
| <img src="devices/ql032.webp" width="140" alt="QL032"> | **QL032** | V-shaped prostate massager with a perineum pad and a metal accent. | 2038 | Untested |
| <img src="devices/ql037.webp" width="140" alt="QL037"> | **QL037 💡** | Ribbed probe with a double cock ring and a nubbed perineum pad. | 2004 | Untested |
| <img src="devices/ql044.webp" width="140" alt="QL044"> | **QL044** | Curved realistic probe with a perineum pad. | 2120 | Untested |
| <img src="devices/ql046.webp" width="140" alt="QL046"> | **QL046** | Ribbed realistic head with a perineum arm. | 2114 | Untested |
| <img src="devices/ql047.webp" width="140" alt="QL047"> | **QL047** | Realistic probe with a double cock ring; the image shows up and down motion. | 2113 | Untested |
| <img src="devices/ql052.webp" width="140" alt="QL052"> | **QL052** | Curved probe with a double cock ring. | 2124 | Untested |
| <img src="devices/ql058.webp" width="140" alt="QL058"> | **QL058** | Ribbed probe with a small ring. | 2153 | Untested |
| <img src="devices/ql059.webp" width="140" alt="QL059"> | **QL059** | Ribbed probe with a fishtail perineum arm. | 2154 | Untested |

<a id="combo"></a>

## Cock ring and anal combos

A cock ring joined to an anal probe or a perineum arm, worn together.

| | Model | Description | Code | Status |
|:---:|---|---|---|---|
| <img src="devices/sjh63.webp" width="140" alt="SJH63"> | **SJH63** | Ring with a long flexible anal arm; the image shows lights in both ends. | 2144 | Untested |
| <img src="devices/sjh94.webp" width="140" alt="SJH94"> | **SJH94** | Anal probe with a long beaded perineum arm. | 2059 | Untested |
| <img src="devices/sjh98.webp" width="140" alt="SJH98"> | **SJH98** | Double ring with a curved anal plug. | 2143 | Untested |
| <img src="devices/sjh103.webp" width="140" alt="SJH103"> | **SJH103 💡** | Double ring with a long curved anal arm. | 2011 | Untested |
| <img src="devices/sjh118.webp" width="140" alt="SJH118"> | **SJH118** | Ring with a perineum hook. | 2094 | Untested |
| <img src="devices/sjh209.webp" width="140" alt="SJH209"> | **SJH209** | Ring with a flexible anal probe on a cord. | 2098 | Untested |
| <img src="devices/sjh218.webp" width="140" alt="SJH218"> | **SJH218** | Double ring with a long stimulator arm. | 2079 | Untested |
| <img src="devices/sjh224.webp" width="140" alt="SJH224"> | **SJH224** | Vibrating egg on a beaded cord with a double ring. | 2104 | Untested |

<a id="rings"></a>

## Cock rings and penis sleeves

Vibrating rings, many with a pad or a "tongue" that touches the partner too.

| | Model | Description | Code | Status |
|:---:|---|---|---|---|
| <img src="devices/cd113.webp" width="140" alt="CD113"> | **CD113** | Pink ring with a textured vibrating pad. | 2055 | Untested |
| <img src="devices/cd191.webp" width="140" alt="CD191"> | **CD191** | Pink ring with a nubbed cage. | 2100 | Untested |
| <img src="devices/sjh66.webp" width="140" alt="SJH66"> | **SJH66 💡** | Red rose double ring. | 2012 | Untested |
| <img src="devices/sjh95.webp" width="140" alt="SJH95"> | **SJH95** | Double ring with a long vibrating body. | 2058 | Untested |
| <img src="devices/sjh96.webp" width="140" alt="SJH96"> | **SJH96** | Double ring with a tongue flap and a perineum arm. | 2057 | Untested |
| <img src="devices/sjh105.webp" width="140" alt="SJH105"> | **SJH105 💡** | Ring with a textured vibrating top. | 2010 | Untested |
| <img src="devices/sjh106.webp" width="140" alt="SJH106"> | **SJH106** | Ring with a dotted clitoral pad. | 2069 | Untested |
| <img src="devices/sjh113.webp" width="140" alt="SJH113"> | **SJH113** | Red rose double ring with nubs. | 2096 | Untested |
| <img src="devices/sjh117.webp" width="140" alt="SJH117"> | **SJH117** | Double ring with a ridged pad and a flap. | 2095 | Untested |
| <img src="devices/sjh146.webp" width="140" alt="SJH146"> | **SJH146** | Double ring with a cat-face pad and a perforated strap. | 2151 | Untested |
| <img src="devices/sjh147-app.webp" width="140" alt="SJH147-APP"> | **SJH147-APP 💡** | Ring with a beaded loop and a top arm. | 2019 | Untested |
| <img src="devices/sjh151.webp" width="140" alt="SJH151"> | **SJH151 💡** | Glans stimulator: a cone that sits on the head of the penis. | 2005 | Untested |
| <img src="devices/sjh162.webp" width="140" alt="SJH162"> | **SJH162** | Red rose ring with a nubbed head. | 2047 | Untested |
| <img src="devices/sjh170.webp" width="140" alt="SJH170"> | **SJH170** | Open cage sleeve with a ring and a clitoral "rabbit ear". | 2056 | Untested |
| <img src="devices/sjh199.webp" width="140" alt="SJH199"> | **SJH199** | Compact ring with a vibrating top. | 2077 | Untested |
| <img src="devices/sjh200.webp" width="140" alt="SJH200"> | **SJH200** | Ring with a hood-shaped vibrator. | 2116 | Untested |
| <img src="devices/sjh201.webp" width="140" alt="SJH201"> | **SJH201** | Double ring with a bullet in the middle. | 2110 | Untested |
| <img src="devices/sjh210.webp" width="140" alt="SJH210"> | **SJH210** | Long open sleeve with rings at both ends. | 2078 | Untested |
| <img src="devices/sjh211.webp" width="140" alt="SJH211"> | **SJH211** | Red rose ring with a long tail. | 2083 | Untested |
| <img src="devices/sjh212.webp" width="140" alt="sjh212"> | **sjh212** | Double ring with a tongue. | 2071 | Untested |
| <img src="devices/sjh215.webp" width="140" alt="SJH215"> | **SJH215** | Coiled glans ring with a ball. | 2081 | Untested |
| <img src="devices/sjh217.webp" width="140" alt="SJH217"> | **SJH217** | Ribbed open glans sleeve. | 2076 | Untested |

<a id="panty"></a>

## Panty and clitoral vibrators

Flat wearables that sit in underwear, and small external vibrators.

| | Model | Description | Code | Status |
|:---:|---|---|---|---|
| <img src="devices/cd49.webp" width="140" alt="CD49"> | **CD49** | Purple panty vibrator. | 2152 | Untested |
| <img src="devices/cd51.webp" width="140" alt="CD51"> | **CD51** | Pink panty vibrator with a magnetic clip. | 2022 | Untested |
| <img src="devices/cd86.webp" width="140" alt="CD86"> | **CD86** | Panty vibrator with a nubbed tip. | 2034 | Untested |
| <img src="devices/cd105.webp" width="140" alt="CD105"> | **CD105** | Curved, ridged panty vibrator. | 2037 | Untested |
| <img src="devices/cd138.webp" width="140" alt="CD138"> | **CD138** | Butterfly with petals. | 2073 | Untested |
| <img src="devices/cd142.webp" width="140" alt="CD142"> | **CD142** | Slim panty vibrator. | 2040 | Untested |
| <img src="devices/cd143.webp" width="140" alt="CD143"> | **CD143** | Flat panty vibrator. | 2041 | Untested |
| <img src="devices/cd161.webp" width="140" alt="CD161"> | **CD161** | Heart-shaped panty vibrator. | 2087 | Untested |
| <img src="devices/cd165.webp" width="140" alt="CD165"> | **CD165** | Wave-shaped panty vibrator. | 2088 | Untested |
| <img src="devices/cd166.webp" width="140" alt="CD166"> | **CD166** | Panty vibrator with a raised dome. | 2089 | Untested |
| <img src="devices/cd182.webp" width="140" alt="CD182"> | **CD182** | Panty vibrator with a short insertable nub. | 2103 | Untested |
| <img src="devices/cd196.webp" width="140" alt="CD196"> | **CD196** | Panty vibrator with a suction mouth. | 2155 | Untested |
| <img src="devices/gm76.webp" width="140" alt="GM76"> | **GM76** | Panty-style air-pulse sucker. | 2109 | Untested |

<a id="gspot"></a>

## G-spot wearables and couples vibrators

An insertable part with a clitoral arm, worn hands-free or during sex.

| | Model | Description | Code | Status |
|:---:|---|---|---|---|
| <img src="devices/cd78.webp" width="140" alt="CD78"> | **CD78** | U-shaped couples vibrator (two catalog entries). | 2070, 2023 | Untested |
| <img src="devices/cd82.webp" width="140" alt="CD82"> | **CD82** | Realistic insertable with a flat strapless base. | 2025 | Untested |
| <img src="devices/cd90.webp" width="140" alt="CD90"> | **CD90** | C-shaped wearable with an insertable tip. | 2097 | Untested |
| <img src="devices/cd93.webp" width="140" alt="CD93"> | **CD93** | V-shaped G-spot and clitoral vibrator. | 2024 | Untested |
| <img src="devices/cd111.webp" width="140" alt="CD111"> | **CD111 💡** | Pink realistic insertable with a clitoral pad. Advertises as `LL18`, not `ZHTX`. | 0001 | Untested |
| <img src="devices/cd123.webp" width="140" alt="CD123"> | **CD123** | Realistic insertable with a clitoral pad. | 2046 | Untested |
| <img src="devices/cd136.webp" width="140" alt="CD136"> | **CD136 💡** | Purple veined insertable with a wide clitoral pad (two catalog entries). | 200111, 2001 | Untested |
| <img src="devices/cd155.webp" width="140" alt="CD155"> | **CD155** | Curved G-spot arm with a clitoral flicker. | 2122 | Untested |
| <img src="devices/cd156.webp" width="140" alt="CD156"> | **CD156** | Realistic insertable with a clitoral pad. | 2121 | Untested |
| <img src="devices/cd158.webp" width="140" alt="CD158"> | **CD158** | Curved insertable with a clitoral arm. | 2117 | Untested |
| <img src="devices/cd160.webp" width="140" alt="CD160"> | **CD160** | Lilac insertable with a clitoral cup. | 2084 | Untested |
| <img src="devices/cd162.webp" width="140" alt="CD162"> | **CD162** | Realistic insertable on a harness-like strap. | 2085 | Untested |
| <img src="devices/cd167.webp" width="140" alt="CD167"> | **CD167** | Rose sucker with an insertable arm. | 2090 | Untested |
| <img src="devices/cd180.webp" width="140" alt="CD180"> | **CD180** | Wearable with a short insertable shaft. | 2107 | Untested |
| <img src="devices/zd202.webp" width="140" alt="ZD202"> | **ZD202** | Curved insertable on a flat suction base for riding. | 2091 | Untested |

<a id="suction"></a>

## Suction, licking and rose toys

Air-pulse suckers, flickers and tongue toys for the clitoris.

| | Model | Description | Code | Status |
|:---:|---|---|---|---|
| <img src="devices/gm30.webp" width="140" alt="GM30"> | **GM30** | Red rose air-pulse sucker. | 2138 | Untested |
| <img src="devices/gm40.webp" width="140" alt="GM40"> | **GM40** | Pink rose vibrator. | 2123 | Untested |
| <img src="devices/gm47.webp" width="140" alt="GM47"> | **GM47** | Red handheld sucker. | 2021 | Untested |
| <img src="devices/gm89.webp" width="140" alt="GM89"> | **GM89** | Pink handheld sucker. | 2139 | Untested |
| <img src="devices/cd139.webp" width="140" alt="CD139"> | **CD139** | Red flapping tongue stimulator. | 2048 | Untested |
| <img src="devices/rf108.webp" width="140" alt="RF108"> | **RF108** | Lips with a licking tongue. | 2118 | Untested |

<a id="eggs"></a>

## Love eggs

Insertable eggs with a soft tail that holds the antenna.

| | Model | Description | Code | Status |
|:---:|---|---|---|---|
| <img src="devices/td029.webp" width="140" alt="TD029"> | **TD029** | Purple U-shaped egg. | 2052 | Untested |
| <img src="devices/td042.webp" width="140" alt="TD042"> | **TD042** | Pink whale-shaped egg. | 2053 | Untested |
| <img src="devices/td051.webp" width="140" alt="TD051"> | **TD051** | Ridged egg with a long tail. | 2045 | Untested |
| <img src="devices/td071.webp" width="140" alt="TD071"> | **TD071** | Pink teardrop egg. | 2119 | Untested |
| <img src="devices/td072.webp" width="140" alt="TD072"> | **TD072** | Lilac egg. | 2111 | Untested |
| <img src="devices/td078.webp" width="140" alt="TD078"> | **TD078** | Red ridged egg with a clitoral tip on the tail. | 2106 | Untested |
| <img src="devices/td079.webp" width="140" alt="TD079"> | **TD079** | White egg with a clitoral tip on the tail. | 2105 | Untested |
| <img src="devices/td080.webp" width="140" alt="TD080"> | **TD080** | Pink ridged egg. | 2102 | Untested |

<a id="male"></a>

## Masturbators and glans vibrators

Male sleeves and toys for the head of the penis.

| | Model | Description | Code | Status |
|:---:|---|---|---|---|
| <img src="devices/xlq03.webp" width="140" alt="XLQ03"> | **XLQ03** | Black ribbed open sleeve. | 2150 | Untested |
| <img src="devices/xlq22.webp" width="140" alt="XLQ22"> | **XLQ22** | Red cup masturbator. | 2146 | Untested |
| <img src="devices/xlq36.webp" width="140" alt="XLQ36"> | **XLQ36** | Red mouth-shaped sleeve. | 2043 | Untested |
| <img src="devices/xlq42.webp" width="140" alt="XLQ42"> | **XLQ42** | Grey open glans sleeve. | 2099 | Untested |
| <img src="devices/xlq43.webp" width="140" alt="XLQ43"> | **XLQ43** | Grey ribbed open sleeve. | 2112 | Untested |
| <img src="devices/xlq48.webp" width="140" alt="XLQ48"> | **XLQ48** | Tentacle-style glans vibrator. | 2108 | Untested |
| <img src="devices/xlq49.webp" width="140" alt="XLQ49"> | **XLQ49** | Octopus-shaped glans vibrator. | 2101 | Untested |

<a id="other"></a>

## Other

Toys that fit no group above.

| | Model | Description | Code | Status |
|:---:|---|---|---|---|
| <img src="devices/xyb18.webp" width="140" alt="XYB18"> | **XYB18** | Slim flexible purple vibrator with a flat tip. | 2125 | Untested |
| <img src="devices/zd263.webp" width="140" alt="ZD263"> | **ZD263** | Realistic dildo with a suction cup. | 2044 | Untested |

## Not on this list

The vendor catalog also lists 63 entries that need a Bluetooth **GATT connection** (series such as AP43, AP124, AP145, QL027, ZD108, XLQ26, CD114). They use a different protocol, and they are the only ones with two or three motors, heating, a pump or a sensor. APxxPlug does not support them. They have their own page: [GATT-DEVICES.md](GATT-DEVICES.md).

## Where this data comes from

- **Model list, codes, advertised names, channels, light flag:** the device catalog the official XMoment app downloads at start (channel 104), read in December 2026. Only entries with `isBleDevice = false`, the broadcast toys, are listed.
- **What each flag does:** the behaviour of the official app. `isRightDevice` shows the light button, `isHotDevice` the heating button, and `isBleDevice = false` selects the broadcast protocol.
- **Descriptions and categories:** written from the product images. Sizes and materials are not in the catalog; check the seller listing for those.
- **Tested status:** hands-on use with APxxPlug.

Found a mistake, or a toy that works and is not here? [Open an issue](https://github.com/apxxplug/apxxplug/issues/new/choose).
