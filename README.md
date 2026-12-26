# ShutterBuddy

**The companion app for your Sony camera.** An open-source Android app for Sony cameras. It imports photos and videos,
works as a remote control with live view, and sends your phone's location to the camera. No
Sony account or Sony app needed.

> Not affiliated with or endorsed by Sony. "Sony", "Alpha" and the camera model names are trademarks of Sony Group Corporation.

## Features

- **Import over USB (MTP) or Wi-Fi.** Browse the card by day, see what is new, and import JPG, RAW (ARW)
  and MP4 files, or let the app import new files by itself as soon as the camera is connected. New files land in `DCIM/<model>` (for example `DCIM/ZV-E10`); RAW files go to `Documents/<model> RAW`.
- **Geotagging.** The app can record your route while you shoot. On import it writes the
  location into JPG EXIF data and MP4 files, and saves an `.xmp` sidecar next to each RAW file.
  It uses the time zone of the place where you were.
- **Location to the camera over Bluetooth.** The app pairs with the camera like Sony's own app.
  It then keeps sending GPS position and time, so the camera geotags every shot itself, RAW included.
- **Bluetooth shutter remote.** Take photos and start or stop video over Bluetooth only: no Wi-Fi, and the
  phone keeps its internet. Also available as a button on the home screen widget, and as Photo and
  Movie buttons in a notification that shows on a paired watch (Wear OS, Galaxy Watch) without a watch app.
- **Starts when the camera turns on** (Android 13+). The paired camera becomes a companion device, so
  Android starts ShutterBuddy in the background when the camera turns on and stops it when it turns off.
  Nothing runs in the background otherwise.
- **Wi-Fi details over Bluetooth** (newer cameras, untested). Cameras that can switch their Wi-Fi on over
  Bluetooth (service `8000CC00`, characteristic `CC08`) hand over their network name and password, so there is
  nothing to type. The ZV-E10 cannot: it returns an empty name, so there the details are entered once.
- **Remote control with live view** (camera in *Smartphone Connect*). Set aperture, shutter speed, ISO,
  exposure compensation, white balance and focus mode. Take photos, and start or stop video recording.
- **Picks up where it left off.** When the camera drops the Wi-Fi link, an import goes on from the last
  byte and the remote control connects again by itself. A file without a readable name on the camera
  is still shown and can be imported.
- **Your cameras.** Keep a list of all your cameras, each with its own Bluetooth pairing, Wi-Fi
  details and card. Two cameras of the same model are kept apart by their serial number. A camera you connect is added by itself; switch cameras from the overview screen. With
  "start when the camera turns on" set up, a saved camera that turns on becomes the active one.
- **Map** of your route and your geotagged shots, by day (OpenStreetMap).
- **Overview screen and home screen widget.** See the camera's battery and free space, the
  Bluetooth link, and a one-tap route switch.
- **Themes.** Seven looks, each with its own home screen: Original (in eight colors), Viewfinder,
  Contact sheet, Field map, Light meter, Vlog and Night red (red on black, for shooting in the dark).
- English and Dutch.

## Download

Get the APK from [Releases](https://github.com/kylian1999/shutterbuddy/releases/latest) and open it on your phone
(allow installing from your browser or file manager when Android asks). New versions install over the old one.

The release APK is signed with the ShutterBuddy key (SHA-256 of the certificate:
`96:9E:4A:3E:C6:5B:54:BF:5B:0E:E3:1D:32:06:50:7A:92:11:D0:23:8F:5C:13:50:26:68:69:12:99:04:82:22`).

## Requirements

- Android 10 (API 29) or newer.
- A Sony camera with USB (MTP), Wi-Fi and/or Bluetooth; see below.

## Camera support

ShutterBuddy does not go by a list of models: it asks the camera what it can do, and speaks both the
newer protocol (PTP/IP) and the older one (UPnP and Sony's Camera Remote API). So much more than the
ZV-E10 should work, but only the ZV-E10 has been tested on a real camera so far. **Have another Sony camera? Please help:** connect it, then go to
Settings → *Camera report*. That page walks you through it: it shows which connection types are in the
report so far, lets you read the report, and opens a
[camera report issue](../../issues/new?template=camera-report.yml) on GitHub with the report copied (and
filled in when it fits). You need a free GitHub account. The report says which
operations, settings and Bluetooth services your camera offers. It contains no serial numbers,
addresses, network names or passwords.

| Camera | USB import | Wi-Fi import | Remote + live view | Location over Bluetooth |
|---|---|---|---|---|
| ZV-E10 (firmware 2.00) | ✅ tested | ✅ tested | ✅ tested | ✅ tested |
| Imaging Edge Mobile models, about 2018–2021 (ZV-1, a6100, a6400, a6600, a7 III, a7R III/IV, a7C, a9, RX100 VI/VII) | likely | likely | likely | likely |
| Creators' App models, 2021 and later (a7 IV, a6700, ZV-E10 II, ZV-E1, FX30, a7C II, a1) | likely | unknown | unknown | likely |
| Older models with PlayMemories apps (a6000, a7 II, RX100 III–V) | likely | 🧪 experimental | 🧪 experimental | ❌ no Bluetooth location |

"Likely" means the model uses the same protocol family as the ZV-E10, but nobody has
tested it with ShutterBuddy yet. "Experimental" means that support was written from public documentation
of the older protocol and only tried against a simulated camera, never against a real one.

For comparison, see the [ZV-E10 reference report](docs/camera-reports/ZV-E10.txt).

## Building

```sh
./gradlew assembleDebug          # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest      # unit tests
```

The build needs JDK 17 and the Android SDK (set `sdk.dir` in `local.properties` or `ANDROID_HOME`).
The debug build installs as a separate app ("ShutterBuddy debug"). Release builds are unsigned;
`scripts/release.sh` signs them with the release key, which is kept outside the repository.

## Using it

| What | On the camera | In the app |
|---|---|---|
| USB import | MENU → Network → USB Connection → **MTP** | Connect the cable; the app opens by itself |
| Wi-Fi import | ▶ playback → send button (*Send to Smartphone*) | Import → enter the network name and password once → Connect |
| Remote control | MENU → Network → **Smartphone Connect** | Remote → Connect |
| Location to camera | MENU → Network → Bluetooth Settings: Bluetooth On, Location Info Link On, Pairing | Location → Find camera |
| Bluetooth remote | MENU → Network → Bluetooth Rmt Ctrl: On | Remote → Bluetooth remote |
| Start with the camera | camera on | Location → Start when the camera turns on → Set up |

## How it talks to the camera

- **USB:** standard MTP through Android's `MtpDevice`. Before the session starts, one raw PTP
  request reads the battery level.
- **Wi-Fi:** PTP/IP on port 15740, with Sony's SDIO extensions:
  - `0x9210` opens the session (contents transfer or remote), followed by the `0x9201` handshake.
  - `0x9209` reads all settings and `0x9205` changes one.
  - `0x9207` presses the shutter and movie buttons.
  - Live view comes from object handle `0xFFFFC002`.
- **Wi-Fi, older cameras (experimental):**
  - Import: UPnP ContentDirectory on port 64321, with plain HTTP downloads.
  - Remote control: the JSON Camera Remote API on port 8080 or 10000, with live view as a stream of JPEGs.
- **Bluetooth LE:**
  - Location service `8000DD00-…`: the app writes 95-byte location packets to `DD11`, after the lock and enable writes on `DD30`/`DD31` (where the camera has them).
  - Pairing service `8000EE00-…`.
  - Remote service `8000FF00-…`: button presses written to `FF01` (`01 07` half press, `01 09` full press,
    `01 08`/`01 06` release, `01 0F`/`01 0E` movie button); status notifications on `FF02`.

Deleting files over Wi-Fi is not possible on the ZV-E10: the camera opens the card read-only over Wi-Fi.

## Privacy

Everything stays on your phone. The app has no account, no analytics and no server. Network
traffic goes only to the camera and, for the map, to OpenStreetMap tile servers.

## Credits

- Map data © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors, available under the
  Open Database License (ODbL). Map tiles are served by the OpenStreetMap Foundation; the app follows its
  [tile usage policy](https://operations.osmfoundation.org/policies/tiles/) (it identifies itself and caches tiles).
- [osmdroid](https://github.com/osmdroid/osmdroid) (Apache License 2.0) for the map view.
- Fonts: Barlow Semi Condensed, Archivo, Familjen Grotesk, Chivo, Bricolage Grotesque and Red Hat
  Display, under the SIL Open Font License 1.1 (licences in `app/src/main/assets/licenses`).
- What is publicly known about Sony's camera protocols, thanks to
  [libgphoto2](https://github.com/gphoto/libgphoto2), [ImagingEdge4Linux](https://github.com/schorschii/ImagingEdge4Linux),
  [rocc](https://github.com/simonmitchell/rocc), [pysony](https://github.com/Bloodevil/sony_camera_api) and
  [sony-pm-alt](https://github.com/falk0069/sony-pm-alt).
- Jetpack Compose, AndroidX and Glance (Apache License 2.0), Kotlin and kotlinx.coroutines (Apache License 2.0),
  Material icons (Apache License 2.0).

The same credits are in the app under Settings → *About and credits*, and the map itself shows
"© OpenStreetMap contributors".

## License

MIT, see [LICENSE](LICENSE).
