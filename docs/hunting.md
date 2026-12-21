# Hunting a Wi-Fi device

How to walk up to one access point or client with the USB adapter: the
Hunt view, aiming with two antennas, and how not to be fooled by reflections.

> 🚧 **TODO:** Aim, walk check, second arrow, antenna detection and the walk
> arrow are in test builds v142–v144
> (branch `devourer-update`). Update this page after the field test and add
> a Hunt screenshot with the target card.

## What you need

- Android phone with whyfi and a supported USB adapter ([usb-adapters.md](usb-adapters.md)),
  e.g. Alfa AWUS036ACH (RTL8812AU, two antenna sockets).
- For **aim**: a directional antenna (panel or Yagi) on one socket and the
  rod (omni) antenna on the other. The directional antenna must cover the band
  you hunt in: a 2.4 GHz-only panel works like a poor omni on 5 GHz.
- Headphones help: the Geiger sound is the easiest way to aim.

![Aim: top view](img/hunt-aim-setup.svg)

## Start a hunt

1. 🔌 **USB adapter** workspace → **Start** the capture.
2. Find the device (APs, Cameras, …) and tap 🧭, or pick it above the map
   and switch **Map | Hunt**.
3. Check the **target card** at the top: name, full MAC (long-press to copy),
   vendor, model, security. Tap it for every known fact.
4. Hunt tunes to the device's own channel by itself.
5. **Aim A/B**: tap until it names the socket with the directional antenna
   (`off` without one). The setting is remembered.
6. 🔊 turns on the Geiger sound. With aim it ticks faster the better you point.

## Find the direction

![Spot, arrow, walk, again](img/hunt-triangulate.svg)

1. **Start far enough away**: −50 to −70 dBm, a room away or outside.
   Closer than about −25 dBm the receiver saturates and reflections dominate;
   Hunt then says *very close: walk and follow the number*.
2. **Hold phone and panel pointing the same way** and turn slowly, about
   30° per second: a full circle, or at least a quarter for aim.
3. The **arrow** shows where the panel gained most; the text says
   *↻ turn 40° right*, *↑ straight ahead*. A **thin second arrow** marks a
   weaker direction that also stood out.
4. **Walk 5–10 m toward the arrow** and stop. The walk check (from the phone's
   own step detection) tells you what happened:
   - *on track*: the signal rose, carry on.
   - *probably a reflection*: walking toward the arrow made it weaker.
     Try the thin arrow.
   After a walk the ring starts over: you stand somewhere new.
5. Turn again. Where the arrows from several spots cross, the device is.
6. Close in (stronger than −25 dBm): stop turning; walk and follow the
   number and the Geiger sound.

## One antenna or Bluetooth

Without a second antenna (or hunting a Bluetooth device with the phone) Hunt
has no aim; **Aim** is hidden and the status says *1 antenna*.

- **Turn on the spot** with the phone against your chest: your body shadows
  the signal from behind, the arrow points away from the weakest direction.
  Bluetooth devices send about once a second, so turn slowly (a full turn in
  about 20 s).
- **Walk** a few metres in different directions and stop each time. Every
  walk check adds to the **walk arrow** (dashed, green): where the signal
  rose. With two or three walks at an angle it points at the device, even
  where turning shows nothing.

## Reflections

Indoors a wall, window or metal cabinet can bounce the signal back as
strongly as the direct path, sometimes stronger. From one spot no antenna
can tell them apart. What helps:

- **Move.** A reflection moves with you, the device does not. Arrows from
  two or three spots that cross at one place are the device.
- **Trust the walk check.** Weaker while walking toward the arrow means a
  reflection.
- **The thin arrow** is often the real device when the thick one points at
  a wall.
- **Sectors forget after 20 s** while aiming, and **↺** starts the ring
  over at once: if you kept pointing at the wall, turn away or press ↺.
- **Tilt the panel 90°** (vertical ↔ horizontal): reflections often change
  polarisation, the direct path usually does not.

## Report and walk on the map

**📄 Report** in **🗂** (the Hunt bar's saved hunts) writes a PDF of a hunt. The running hunt is saved every minute and when paused, so it is there too. It contains:

- target and key figures, plus a written summary;
- the signal over time, with walks shaded;
- the walked path, sketched from steps and gyro;
- the direction rings;
- the walk checks, a timeline, and method and limits.

**Walk on the map.** Switch from Hunt to Map while a hunt is running. The **🚶 Walk** panel at the top left pins your walk to the map:

1. **📍 Start**, then tap the map where the hunt began.
2. Walk. Then tap **🎯 I'm here**, then tap the map where you are now. The path turns and scales so its end lands there. This also measures your step length.
3. Optional: **🧭** turns the path to north from one compass reading. Keep the phone away from the USB adapter while you tap it. The **Turn** slider and **Step** −/+ fine-tune by hand.

**Afterwards.** Every hunt is saved on the phone with its steps. Open **🗂** in the Hunt bar, or **🗂 Hunts** in Missions. The phone lists its Bluetooth hunts, the USB adapter its own. Then and tap **🗺 Walk on map** on a hunt. You align it the same way with **📍 Start**, **🎯 End**, the Turn slider and Step −/+. Each change is saved. The 📄 Report of an aligned hunt also shows the walk on the map.

Each step is a dot coloured by signal: S is the start, ★ the strongest step, and ● where you are. It is dead reckoning from steps, so it drifts over long walks. Tap 🎯 again to line it up.

## Reading the screen

| Part | Meaning |
|---|---|
| Target card | Who you hunt: name, kind, full MAC, vendor, model. 📤 Log sends the scan log. |
| Status line | Channel, frames per second, antenna A/B in dBm |
| Walk line | 🚶 steps while walking, then the walk check's result |
| Big number | Signal in dBm (with aim: the omni antenna, which does not depend on pointing), warmer/colder, peak |
| Aim bar | Panel minus omni, centred on this spot's average: orange right = pointing at it, blue left = away |
| Ring | Up is where you face; each sector's colour is its signal relative to the rest. Grey gap = not yet measured |
| Arrows | Thick: best direction. Thin: second candidate. Dashed green: from your walks (green dot outside the ring when the ring has its own arrow) |

Without aim (one antenna or the phone's Bluetooth) hold the phone against
your chest: your body shadows the signal from behind, so the weakest
direction points away from the device.

## When something looks wrong

- **Arrow jumps around**: turn more slowly; move further away (stronger than
  −25 dBm is too close); check the panel covers this band.
- **Aim bar stays grey around 0**: Aim set to the wrong socket, or both
  antennas are omnis.
- **"not heard"**: the device is quiet or on another channel; Hunt searches
  all channels after a while.
- Send the log with **📤 Log** on the target card or **USB Settings →
  Scan log**: it contains a `hunt aim:` line every 10 s and every walk check.
