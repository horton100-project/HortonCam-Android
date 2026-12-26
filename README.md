<img src="docs/logo.png" alt="Horton Cam" width="128" align="right">

# Horton Cam – Android app (beta)

Turns an Android phone into a wireless 4K camera for OBS Studio. Works together with the
**[HortonCam-OBS](https://github.com/horton100-project/HortonCam-OBS)** plugin.

> **Beta.** Tested on Samsung SM-A556B (Android 17), SM-A725F (Android 14), SM-A515F and SM-X526B.

📣 **News and updates on Facebook** (in Hungarian): [Horton 100 Gaming Tech](https://www.facebook.com/profile.php?id=61552259891042)

## Features

- Camera2 + hardware H.265/H.264 encoder, up to 4K 30 FPS
- Camera selection (back / front / wide angle), "Maximum" resolution per camera
- Automatic orientation from the phone's position, manual rotation and mirroring (applied in OBS on the GPU)
- Small live preview exactly as it looks in OBS; screen dims after 1 minute (or stays on / follows the system)
- Image controls: exposure compensation, exposure / white balance / focus lock, stabilization
  (only what the selected camera supports)
- Light: camera LED for back cameras (brightness where Android 15+ and the phone support it),
  white screen light for front cameras
- Thermal protection: 24 FPS → 1080p → pause as the phone heats up, automatic recovery after cooling down

## Requirements

Android 10 (API 29) or newer. On Android 17 the "local network" permission is needed.
The app is in English and Hungarian (follows the phone language; can be changed per app in Android settings).

## Background blur and green screen

Not built into the phone app, on purpose: it would need per-frame AI processing that heats the phone and costs the 4K
picture. Teams, Zoom, Google Meet and OBS Studio (Chroma Key filter, free
[obs-backgroundremoval](https://github.com/royshil/obs-backgroundremoval) plugin) already do it for free.
If there is real demand, a background effect can be added on the PC side (Horton Cam Desktop) – please open an issue.

## Privacy and security

- The camera only runs when a paired PC requests it. The notification always shows **LIVE** and which PC
  receives the picture, with a **Stop** button.
- Pairing only by scanning the QR code shown in OBS, with a confirmation dialog (PC name + PC ID).
  Removing a PC in the app cuts its live connection immediately.
- Mutual TLS 1.3 with certificate pinning; the identity key is non-exportable in Android Keystore.
- Listens only on the Wi-Fi network (not on mobile data, VPN or hotspot); handshake time limits.
- No cloud backup or device transfer of pairing data; no analytics, no ads, no internet access needed.

Please report security issues privately to **horton100gaming@gmail.com**.

## Building

Android Studio or the command line:

```
./gradlew assembleDebug
```

## License

GPL-2.0-or-later (see [LICENSE](LICENSE)). Third-party: AndroidX / Jetpack Compose / CameraX (Apache-2.0),
ZXing (Apache-2.0).

---

### Magyarul röviden

A telefont vezeték nélküli 4K kamerává teszi az OBS-hez (a HortonCam-OBS pluginnal együtt).
Kameraválasztás, automatikus képirány, élőkép, képbeállítások (expozíció, fehéregyensúly- és fókuszzár), fény, hővédelem. A kamera csak párosított gép kérésére
működik, és az értesítés mindig mutatja, ha élő a kép. Béta verzió – visszajelzést szívesen fogadunk.
Háttérelmosás, zöld háttér: szándékosan nincs a telefonban (melegítené a telefont, és rontaná a 4K képet); a Teams, a Zoom
és az OBS ezt ingyen tudja. Külön kérésre a gépes oldalon (Horton Cam Desktop) foglalkozunk vele – nyiss egy issue-t.
