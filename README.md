<p align="center">
  <img src="docs/brand/cover.png" alt="Wave Remote: control your LG webOS TV from your Android phone, over your own Wi-Fi." width="100%">
</p>

<p align="center">
  <a href="https://github.com/VesselWave/wave-remote/releases/latest"><img alt="Latest release" src="https://img.shields.io/github/v/release/VesselWave/wave-remote?style=flat-square&amp;color=2f6bff"></a>
  <a href="LICENSE"><img alt="License: MIT" src="https://img.shields.io/badge/license-MIT-2f6bff?style=flat-square"></a>
</p>

Control your LG webOS TV from your Android phone, over your own Wi-Fi. It talks to the TV directly: no account, no cloud, no ads, no analytics.

**[Download the APK](https://remote.vwave.me)** · [Changelog](CHANGELOG.md)

<p align="center">
  <img src="docs/screenshots/buttons.png" alt="Buttons mode: power, inputs, mute, volume and channel rockers, apps, keyboard, playback and a D-pad" width="32%">
  &nbsp;&nbsp;
  <img src="docs/screenshots/touchpad.png" alt="Touchpad mode with a scroll strip on the right edge" width="32%">
</p>

- D-pad with hold-to-repeat, or a touchpad with a scroll strip and two-finger scrolling
- Volume, mute, channels, playback, inputs, apps and keyboard input
- Your phone's volume buttons control the TV
- Stays connected with the screen off, with volume, play and pause in a notification
- Turn the TV on (Wake-on-LAN or Bluetooth) and off
- Finds TVs on your network, or connects by IP address
- Recovers paired TLS TVs after DHCP address changes without pairing again
- Remembers several TVs and switches between them

## Setup

1. Install the APK on an Android 7+ phone (arm64).
2. Connect to the same network as the TV. Guest Wi-Fi and client isolation can get in the way.
3. Open the app, pick your TV and accept the prompt on the TV. It may say "LG Mobile" ([why](NOTICE.md)).

Wave Remote follows your Android language preferences and supports English, Russian and Ukrainian. On Android 13 and later, you can also select a language in the system settings for Wave Remote.

To turn the TV on from the app, connect once while it's on and enable **Mobile TV On** (or **Turn on via Wi-Fi**) in the TV's settings. Bluetooth wake also needs the Nearby devices permission on Android 12+.

Tested with an LG 65UT7570PUB (webOS 24 and 26) and a Pixel 7. Other webOS TVs may work. Stuck? See [troubleshooting](docs/TROUBLESHOOTING.md).

## Building

Needs Bun, Node.js (the version in `.node-version`), JDK 17+, Python 3 and the Android SDK (platform 36, build-tools 36.0.0).

```sh
bun install
bun test && ./test.sh   # app tests, then protocol tests against a mock TV
./build.sh debug        # dist/wave-remote-v<version>-debug.apk, "Wave Remote Preview"
```

The UI is Expo and React Native; the TV protocol is a Java engine in `src/me/vwave/remote`, wrapped by the Expo module in `modules/wave-remote`. Expo Go can't load that module, so install the built APK. Release publication uses the resumable `python3 tools/release.py` coordinator for GitHub, F-Droid/R2 and the download site. More in [CONTRIBUTING.md](CONTRIBUTING.md) and [docs/RELEASING.md](docs/RELEASING.md).

---

MIT licensed. Independent project, not affiliated with LG. Pairing keys stay on your phone; see [SECURITY.md](SECURITY.md) for how the connection is secured.
