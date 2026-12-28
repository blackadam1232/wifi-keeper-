# Wi-Fi Keeper (Android TV)

Keeps an Android TV on a 2.4 GHz mobile hotspot. It holds the Wi-Fi radio awake, checks the phone and
the internet separately every few seconds, joins the hotspot as soon as it appears, and records an
event log so you can see why a drop happened. See `docs/DIAGNOSIS.md` for the reasoning.

## Build the APKs on GitHub

1. Push to `main` (or push a tag such as `v1.6`).
2. On GitHub open Actions, then Build APK, then the latest run. Download **WifiKeeper-apk** and unzip it.
   It holds two files:
   - `WifiKeeper-modern.apk`: install this one first.
   - `WifiKeeper-compat.apk`: same app, built for Android 9. Play Protect warns about it. Use it only if
     the log shows the TV can see the hotspot but never joins it.
3. A pushed tag also attaches both files to a GitHub release.

### One-time: keep the same signing key

Without this each build is signed with a new temporary key, and you must uninstall before every update
(which loses the saved hotspot name and password).

1. Open `wifi-keeper-signing-secrets.txt` (supplied separately) and add its four values under
   Settings, Secrets and variables, Actions, New repository secret.
2. Run the workflow again. The build log says "Using the persistent signing key."
3. Uninstall the old app from the TV once. Every build after that installs over the previous one.

To make your own key instead:

    keytool -genkeypair -keystore wk.jks -alias wifikeeper -keyalg RSA -keysize 2048 -validity 10000
    base64 -w0 wk.jks        (Windows PowerShell: [Convert]::ToBase64String([IO.File]::ReadAllBytes("wk.jks")))

Store the output as `WK_KEYSTORE_BASE64`, with the passwords as `WK_KEYSTORE_PASSWORD` and
`WK_KEY_PASSWORD`, and the alias as `WK_KEY_ALIAS`. Never commit the `.jks` file.

## Build on your own PC

Needs JDK 17 and the Android SDK (platform 34, build-tools 34.0.0). Put `sdk.dir=<SDK path>` in
`local.properties`, then:

    ./gradlew assembleDebug                    (Windows: gradlew.bat assembleDebug)
    ./gradlew assembleDebug -PwkTarget=28      (the compat build)

The APK is at `app/build/outputs/apk/debug/app-debug.apk`.

## Using it on the TV

1. Copy the APK to the TV (USB drive with a file manager app, or Send Files to TV) and allow
   "Unknown sources".
2. Open **Wi-Fi Keeper**, enter the hotspot name and password, select **Save & Start**, allow Location
   and notifications, then select **Allow Always Run**.
3. Open the app once after installing. Android does not run the start-on-boot receiver until then.

Buttons:

- **Reconnect now** and **Scan now**: ask Android to look for the hotspot again.
- **Save to TV Wi-Fi**: saves the hotspot in the TV's own Wi-Fi list (Android 11 and later).
- **Check every 5, 10 or 20 s**: how often the phone and the internet are tested.
- **Wi-Fi lock**: High performance, Low latency or Off. The tick box holds it all the time.
- **Let this app suggest the hotspot**: untick if the hotspot is already saved in TV Wi-Fi.
- **Share log**, **Save log file**, **Clear log**: the event log. If sharing is not possible on the TV,
  the file is written to the app's folder and its path is shown.

The home screen also shows a second orange tile, **Wi-Fi Settings**. It opens the TV's Wi-Fi settings
without needing any special permission. A remote-remapping app from the Play Store can point a button at
`com.example.wifikeeper/.WifiShortcutActivity` to reach it from inside other apps.
