# Setup

This walks through building the app, putting it on a TV, and making it the home screen. Allow about 10 minutes for the first TV.

## 1. Build

You need JDK 17 and the Android SDK (platform 35, build-tools 35). Android Studio provides both; on a server, the command-line tools are enough.

```sh
git clone https://github.com/joey12725/ha-tv-launcher && cd ha-tv-launcher
export JAVA_HOME=/path/to/jdk-17 ANDROID_HOME=/path/to/android-sdk
echo "sdk.dir=$ANDROID_HOME" > android/local.properties
./android/gradlew -p android assembleDebug
```

The APK is `android/app/build/outputs/apk/debug/app-debug.apk`.

**Signing.** Android only installs an update over an existing app if both are signed with the same key. Gradle's default debug key lives in `~/.android/debug.keystore` on the machine that builds, so if you build on more than one machine, put one shared key at `android/debug.keystore` (it is gitignored) and every build uses it:

```sh
keytool -genkeypair -keystore android/debug.keystore -alias androiddebugkey \
  -storepass android -keypass android -keyalg RSA -validity 10000 -dname "CN=Android Debug"
```

## 2. Try it without a TV (optional)

Any Android TV emulator works. With no config pushed, the app starts in **demo mode**: invented shows, playlists and pictures, a fake weather reading, and an assistant panel that explains how to connect. Nothing in demo mode reaches the network.

```sh
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n org.hatvlauncher/.ui.MainActivity
```

## 3. Turn on network debugging on the TV

- **Fire TV:** Settings → My Fire TV → About → click the device name 7 times to unlock Developer options. Then Developer options → ADB debugging **on** (and "Apps from Unknown Sources" on).
- **Google TV / Android TV:** Settings → System → About → click "Android TV OS build" 7 times. Then Developer options → USB debugging **on** (on newer Google TV builds, also Wireless debugging).

Give the TV a fixed address in your router (DHCP reservation) so the next steps keep working.

## 4. Write your config

```sh
cp config/common.example.json config/common.json
cp config/secrets.example.json config/secrets.json
cp config/devices.example.json config/devices.json
cp config/rooms/living_room.example.json config/rooms/living_room.json
```

- `config/devices.json`: one entry per TV with its IP (`host`) and `kind` (`firetv` or `googletv`).
- `config/rooms/<room>.json`: the tiles, scene buttons and screensaver for that TV. The file name is the room id.
- `config/common.json`: everything shared: Home Assistant URL, Plex, the assistant, screensaver modes.
- `config/secrets.json`: tokens. Merged in at deploy time; never committed.

Every key is described in [configuration.md](configuration.md). Delete sections you don't use: a service with no URL is simply off.

## 5. Deploy

```sh
python3 scripts/deploy.py living_room          # or no argument for every TV in devices.json
```

The first time, the TV asks "Allow USB debugging?": choose **Always allow from this computer**. The script then:

1. installs the APK,
2. pushes the merged config to `/sdcard/Android/data/org.hatvlauncher/files/config.json`,
3. grants the overlay and usage-access permissions, enables the remote-buttons accessibility service, sets the launcher's screensaver as the system screensaver, and makes it the home app where Android allows it,
4. saves the previous value of every system setting it touches to `scripts/backups/<room>-original.json`.

`python3 scripts/deploy.py --config-only` pushes a new config and reloads it without reinstalling. `python3 scripts/deploy.py --undo living_room` restores the saved settings and uninstalls the launcher.

Set `ADB=/path/to/adb` if `adb` isn't on your `PATH`. For TVs with `"host": null`, the script scans this machine's /24 network (or `SUBNET=10.0.0`) for an ADB device whose model contains `match`.

If this machine can't reach the TV's ADB port but Home Assistant's Android TV integration can, use `python3 scripts/deploy_via_ha.py living_room --config` instead.

## 6. Home Assistant

See [home-assistant.md](home-assistant.md). In short: create a long-lived access token for the TV (your profile → Security), put it in `secrets.json`, copy `homeassistant/packages/tv_launcher.yaml` into your Home Assistant config, and redeploy.

## What deploy.py changes, and the risks

The launcher never removes or disables other apps. It changes these system settings, all reversible with `--undo`:

| Setting | Why |
| --- | --- |
| Default home app (`cmd package set-home-activity`, Google TV) | So Home goes to the launcher. Fire TV doesn't allow a third-party home app; there the accessibility service sends the stock home screen back to the launcher (`hijackHomePackages`). |
| Accessibility service "TV Launcher remote buttons" | Remaps remote buttons (`keyRemaps`), redirects apps opened by hard-wired remote buttons (`appRedirects`), and reports the app in front to Home Assistant. It can see key presses and which app is in front; it does not read screen content. |
| Usage access (`GET_USAGE_STATS`) | Lets the launcher see the app in front on Fire OS builds that block accessibility services. |
| Draw over other apps | Lets Home Assistant start the screensaver or visualizer while another app is in front. |
| Screensaver (daydream) component | The launcher's screensaver runs when the TV goes idle. |

Fire OS updates sometimes reset these; run `deploy.py` again after a system update. The stock launcher stays installed. To get back to it: the launcher's Settings → Advanced → "Open stock home (2 minutes)", `python3 scripts/deploy.py --undo <room>`, or `adb uninstall org.hatvlauncher`.

This project does not ship "debloat" scripts that disable system packages. Disabling Fire OS or Google TV system apps can break updates and the remote; do it only if you know how to undo it.
