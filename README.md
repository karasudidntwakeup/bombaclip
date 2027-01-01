# bombaclip

Copy on one device, paste on the other. PC ⇄ Android, over your LAN.

[Download the signed Android APK](https://github.com/karasudidntwakeup/bombaclip/releases/latest) · [Verify the APK and review security guidance](SECURITY.md)

**Use a trusted private network.** The bundled PC server uses HTTP. Anyone
able to observe that traffic can read clipboard contents, mirrored notifications
and either a temporary credential (automatic mode) or the shared token (manual mode).

```
PC:  wl-copy "hello"         ->  paste on any Android app
Phone: copy in any app (or "Share to bombaclip")  ->  Ctrl+V on the PC
```

## PC side

The server uses the Python standard library. Generate a token once with
OpenSSL, keep the same token on the phone and start the server.

```sh
if [ ! -e ~/.bombaclip_token ]; then
    (umask 077 && openssl rand -hex 32 > ~/.bombaclip_token)
fi
if [ -s ~/.bombaclip_token ]; then
    BOMBACLIP_TOKEN="$(cat ~/.bombaclip_token)" python3 bombaclip.py &
fi
```

The server runs a live copy of the PC clipboard and answers the phone's polls.
It uses `wl-copy`/`wl-paste` by default (Wayland), or pass `--copy xclip --paste "xclip -o -selection clipboard"` on X11.

The default listener is `0.0.0.0:8080`. Without a token, anyone who can
reach it can read and replace your clipboard.

## Android side

### Automatic connection

Automatic discovery requires Android app version 3.4.0 or later and the
updated PC server. On earlier versions, enter the URL printed by the server.

Enter the same shared token on the phone.
Leave **Server address** empty, tap **Test**, then **Start sync** to save
the settings. If a manual address is already saved, stop sync and clear
that field first. The app looks up the PC when it connects, renews its
session automatically and searches again after a connection failure.
Use a unique random token for each PC.

Automatic Wi-Fi discovery needs a shared IPv4 broadcast network. Allow UDP
38080 and the server's TCP port (8080 by default) on the trusted LAN.
Client isolation, separate subnets and VPN policies can prevent discovery.
For a routed connection, HTTPS proxy or older server, enter the URL manually.

With an authorized Android debugging connection, you can optionally run
`adb reverse tcp:38080 tcp:8080` on the PC. Adjust the second port for a
custom server. Automatic mode checks this USB tunnel first. Recreate it
after reconnecting the cable, or remove it with
`adb reverse --remove tcp:38080`. The app never enables USB debugging.

### Background clipboard reads on Android 10–16

For phone-to-PC text sync in the background, bombaclip reads via
[Shizuku](https://github.com/RikkaApps/Shizuku) running in shell (non-root)
mode. Install the app, authorize it in Shizuku, then start sync. With Shizuku
unavailable or unauthorized, copy with the app focused or use Share. The
service checks access again on subsequent polls. PC-to-phone sync and Share
work independently of Shizuku.

Android 15 and later can time out background data sync. If the system
stops sync, reopen the app and tap **Start sync**. See the
[Android foreground service time limits](https://developer.android.com/develop/background-work/services/fgs/timeout).

Automatic sync accepts up to 200,000 UTF-16 code units per text clip. Image
transfers are capped at 100 MiB and use temporary files in private cache.

### Rooted phones

No app changes needed: start Shizuku itself "via root". bombaclip uses the same
Shizuku API either way — the Device setup card shows whether Shizuku runs
"via root" or "via ADB". The app never asks for root itself.

### Share to PC

Works without Shizuku: share text or a photo via the Android share sheet and
pick bombaclip.

## Notification mirror

Eligible phone notifications appear on the PC via `notify-send`. The desktop
notification service may keep a history. Swiping on the phone does not close
the PC popup.

In the app, flip **"Mirror notifications to PC"** and tap **Grant**, then allow bombaclip in
*Settings → Special app access → Notification access*. Override the desktop
tool with `--notify <cmd>` (default `notify-send`).

The app never requests notification permission, so on Android 13+ its own
sync notification is hidden from the shade automatically (it still shows
under *Settings → Active apps*) — you won't get a persistent banner. The
mirror toggle is the only on/off: off means nothing is read at all — no
history, no backlog.

## Build

```sh
cd android
./gradlew assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

The release is signed with `keystore/bombaclip.jks` (credentials in
`keystore.properties`, both gitignored).

### Debug and test

The debug build uses `bombaclip.karasu.debug`. It keeps its settings,
notification access and Shizuku approval separate from the release app.
From the Android directory, with a single authorized phone connected, run

```sh
./gradlew assembleDebug assembleDebugAndroidTest test lintDebug lintRelease
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w bombaclip.karasu.debug.test/androidx.test.runner.AndroidJUnitRunner
```

Leave sync and mirroring off in the debug app before running the suite.
The device tests use a loopback server. To include the clipboard round trip,
start with an empty clipboard on Android 9+ and add `-e clipboard true`
after `-w`. To verify the background read too, approve Shizuku for the debug
app first and include `-e shizuku true`. The round trip writes temporary
text and an image and clears its test clip at the end.

Run `python3 -m unittest -v test_discovery` from the repository root to
check the desktop discovery and session protocol. The optional Android
test flag `-e usbDiscovery true` expects a separate loopback test server
configured with the fixture key in `DeviceTest.kt`, forwarded to phone port
38080. Keep that test key separate from your real server.

## Security

See [SECURITY.md](SECURITY.md) for signing information, permission scope,
network precautions and how to report a security issue.

