# Wi-Fi Keeper (Android TV)

Keeps an Android TV connected to a 2.4 GHz mobile hotspot: Wi-Fi locks, a 5-second
keep-alive check, and an automatic reconnect watchdog. Boots on startup once opened.

## Build the APK in the cloud (recommended, nothing to install)

1. Create an empty repo on github.com (e.g. `wifi-keeper`).
2. In Antigravity: File > Open Folder > this folder. Open the terminal and run:

       git init
       git add .
       git commit -m "Wi-Fi Keeper"
       git branch -M main
       git remote add origin https://github.com/<you>/wifi-keeper.git
       git push -u origin main

3. On GitHub open the **Actions** tab > **Build APK** > the latest run (about 3-5 min).
   Download **WifiKeeper-apk** at the bottom of the run page and unzip it: that is `app-debug.apk`.
4. Optional, for a direct download link: `git tag v1.0 && git push origin v1.0`.
   The APK is attached to the release.

## Build the APK on your own PC

Needs JDK 17 and the Android SDK (platform 34, build-tools 34.0.0).
Create `local.properties` with `sdk.dir=<path to your Android SDK>`, then:

    ./gradlew assembleDebug        (Windows: gradlew.bat assembleDebug)

Output: `app/build/outputs/apk/debug/app-debug.apk`

You can also ask the Antigravity agent: "Install JDK 17 and the Android SDK command-line tools,
then run ./gradlew assembleDebug in this project and fix any build errors."

## Install on the TV

Copy the APK to a USB drive (open it with a file manager app on the TV) or use the
Send Files to TV app from your phone. Allow "Unknown sources" when asked.
Open **Wi-Fi Keeper**, enter the hotspot name and password, select **Save & Start**.
