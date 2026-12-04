# Hisense Remote (VIDAA)

An Android remote for Hisense TVs running **VIDAA**, over Wi‑Fi. No ads, no dependencies.

**Features:** power (with Wake‑on‑LAN to switch on from standby), D‑pad + OK, back/home/menu/exit,
volume and channel (hold to repeat), mute, number pad, subtitles, play/pause/stop/rewind/forward,
red/green/yellow/blue keys, automatic TV finder, PIN pairing, haptic feedback.

## Get the APK

**Option A — GitHub (no software to install)**
1. Create a new GitHub repository and upload everything in this folder (keep the `.github` folder).
2. Open the repo's **Actions** tab → *Build APK* runs automatically (≈5 min).
3. Open the finished run → download **HisenseRemote-apk** → unzip → copy `app-release.apk` to your phone and install
   (allow "Install unknown apps" when asked).

**Option B — Android Studio**
Open this folder in Android Studio → let it sync → *Build → Build APK(s)*, or press ▶ with your phone connected.

## First use
1. Phone and TV on the same Wi‑Fi, TV switched on.
2. Open the app → Settings opens → tap **Find my TV on Wi‑Fi** (or type the TV's IP) → **Save & connect**.
3. A 4‑digit code appears on the TV → type it in the app. Done — it remembers the pairing.
4. Optional: enter the TV's MAC address (TV: Settings → Network → Network Information) so the power button
   can switch the TV **on**. On the TV, also enable *Wake on LAN / Wake on Wireless Network* if the option exists.

## If it won't connect
- **"Secure connection failed" / "needs the client certificate"**: most VIDAA TVs from ~2020 only accept
  connections that present the client certificate used by Hisense's own remote app. This project doesn't ship it.
  The community repo `d3nd3/Hisense-mqtt-keyfiles` on GitHub documents it; you need two files:
  the certificate (`rcm_certchain_pem.cer`) and the private key (`rcm_pem_privkey.pkcs8`).
  In the app: Settings → **Load certificate** and **Load key**. (Or put them in `app/src/main/assets/`
  as `client_cert.pem` / `client_key.pem` before building.)
- **"TV rejected login (code 5)"**: check the TV's date, time and time zone are correct — the login is time‑based.
- **"Can't reach the TV"**: check the IP (it can change; give the TV a fixed IP in your router).
- Tap the status text at the top to retry. *Forget pairing* in Settings starts pairing fresh.

## How it works
The TV runs an MQTT broker on port 36669 (TLS). The app logs in the same way Hisense's VIDAA app does
(three credential schemes for different firmware ages, tried automatically), pairs with the on‑screen PIN,
then publishes key presses to `/remoteapp/tv/remote_service/<client-id>/actions/sendkey`.

Code: `app/src/main/java/com/vidaaremote/app/`
- `MqttLite.java` – tiny MQTT client
- `VidaaAuth.java` – VIDAA login generation
- `TlsFactory.java` – TLS + client certificate
- `VidaaClient.java` – connect / pair / send keys / Wake‑on‑LAN
- `MainActivity.java` – the remote screen and settings

Unofficial project, not affiliated with Hisense or VIDAA.
