# Flatdroid

<img src="assets/flatdroid_icon.png" alt="Flatdroid Logo" width="300">

[![Latest release](https://img.shields.io/github/v/release/Garaton/Flatdroid)](https://github.com/Garaton/Flatdroid/releases/latest)
[![License](https://img.shields.io/github/license/Garaton/Flatdroid)](LICENSE)
[![Android 7.0+](https://img.shields.io/badge/Android-7.0%2B-3DDC84?logo=android&logoColor=white)](#installation)
[![CI](https://github.com/Garaton/Flatdroid/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/Garaton/Flatdroid/actions/workflows/ci.yml)

An Android based Flatpak runner which uses PRoot to provide the needed environment for Flatpaks to run.

## Contents

- [Overview](#overview)
- [Installation](#installation)
- [Screenshots](#screenshots)
- [Features](#features)
- [Notable Tested Apps](#notable-tested-apps)
- [Building](#building)
- [Methodology](#methodology)
- [Security](#security)
- [Contributing](#contributing)
- [Acknowledgments](#acknowledgments)

## Overview

Flatdroid runs Linux desktop Flatpak apps from Flathub on Android phones, with no root. It sets up a small Alpine Linux environment inside the app using PRoot, and uses the `flatpak` CLI to download and update apps. It then launches each app with its own launcher, as Flatpak's normal sandbox can't run on Android (bwrap needs namespaces). Apps draw to a virtual Wayland/X11 display.

The app creates and uses `Documents/Flatdroid` as its home directory.

Some apps may have issues that can be fixed by changing settings, adding environment variables (developer option), or launch arguments. These app fixes are found within `AppFixes.md`.

This is an almost entirely vibe-coded app in order to train my agentic coding skills, this README however is written by a human who has verified everything stated herein. Expect there to be issues, and me (the maintainer) to not have a complete knowledge of the codebase, but if you make a GitHub issue I will respond (given 2 weeks).

## Installation

Go to the releases tab, and for the most recent version download the release APK for the architecture your Android device runs (most likely Arm64).

Requirements:

- Version and Architecture: Android 7+ (minSdk 24), arm64-v8a (aka: aarch64) or x86_64.
- Internet: For initial setup, and Flatpak downloading.
- Storage Space: ~400 MB (540 MB w/ cache) for initial required packages, and 0.4-1 GB per Flatpak runtime.

## Screenshots

<table><tr>
<td><img src="assets/flatdroid_running.gif" alt="Flatdroid Running Mousepad" width="250"></td>
<td><img src="assets/audacity_screenshot.png" alt="Audacity Running" width="250"></td>
<td><img src="assets/homestuck_screenshot.png" alt="Homestuck Running" width="250"></td>
</tr></table>

## Features

Using Flatdroid, a user is able to install and launch Flatpak apps on their Android device.

In order to install, at the home screen you hit the '+' icon on the top bar which opens the built-in [Flathub](https://flathub.org/) browser. From here you are able to install any app that you want.

In order to launch and use a Flatpak, you select the Flatpak within the home screen, and after it has fully launched, you will automatically enter the viewer and be able to interact with the Flatpak. Once you are finished with the Flatpak you may exit through the Flatpak itself, or stop the Flatpak using Flatdroid. For security reasons you are only able to open one app at a time.

In order to update, at the home screen you hit the refresh icon, this will first update all Alpine packages, and then update all Flatpaks. Updating may take a while even after the download has been finished so please be patient.

In order to uninstall you go to the bottom of the per-app settings overview and select "Uninstall...".

### Settings Presets

Currently there are two presets, one for security and one for performance.

Security presets:

- Performant
    - Assumes all Flatpaks are trusted.
    - Sacrifices some security for performance.
        - Less CPU usage
        - More app functionality
        - More user friendly
- Default
    - Assumes some Flatpaks will try to be malicious.
    - Low cost hardening turned on.
        - Only a tiny bit more CPU usage compared to Performant
        - Some rarely used functionality is sacrificed for overall security
- Hardened
    - Assumes all Flatpaks know exactly how to exploit Flatdroid.
    - Security above all else.
        - Higher CPU usage
        - Longer launch/install/update times
        - Common functionality might be hampered
        - Limit shared files as much as possible
        - Reject convenience

Performance presets (affects app resolution, FPS, audio/camera quality, etc.):

- Battery
    - Most CPU saving measures are turned on.
    - 50% resolution 75% interface.
- Balanced
    - Between quality and battery, with sane defaults.
    - 75% resolution 125% interface.
- Quality
    - Every quality setting at its maximum, uses the most CPU.
    - 100% resolution 150% interface.
        - 100% resolution might lead to FPS under 60, in that case it is recommended for you to use the resolution and interface combo on Balanced.

### Flatpak File Access

There are four home modes for apps:

- Shared Home
    - The home is found at `Documents/Flatdroid` in Android's shared storage.
    - On Android 11+ only files made by Flatdroid can be seen within this folder unless all file access is turned on.
        - To get around this you are able to "import" files into the shared home through Android's file picker. This is done through either the file upload icon on the home screen, or the storage screen with **Add files**/**Add a zip**.
    - Default home mode for Performant and Default.
    - Shared by all apps that use it.
- App Home
    - Home is private to each individual app.
    - Default home mode for Hardened.
    - Good enough for most Flatpaks, just slightly worse UX.
    - Slightly faster reading/writing speeds than shared home files.
    - You are able to import and export specific files from each app's private home.
- Temporary Home
    - Private home except that it only exists per session and is deleted afterwards.
    - When a session ends you have the option to export what was made.
- Android Home (requires all file access)
    - Sets the home to Android's shared storage.
    - Most lenient, and therefore most dangerous.

You can also optionally per-app mount all of Android's shared storage to `/sdcard` (needs all files access).

### Flatpak Installing

#### Embedded Browser

Hitting the '+' icon on the home screen pulls up an embedded Flathub browser for you to easily search for and install new Flatpaks. You can sort based on popular, name, latest updated/added, and random.

#### Manual Install

Within the browser you can hit the '[->]' icon to open up a dialog that allows you to manually enter Flatpak IDs which are then passed to `flatpak install`.

#### Flathub Browsing

If you want to browse instead from Flathub you can grant Flatdroid access to flathub.org links. After that is done when you hit "Install" on Flathub you are prompted to open Flatdroid. And once open you can install the Flatpak from there.

### Embedded Viewer

Instead of needing an external VNC viewer (you may still use one with a developer setting), which comes with security issues, Flatdroid has its own opinionated viewer.

The reason this is safer is because the connection isn't exposed to the rest of Android over localhost. Instead Flatdroid transfers data directly between our own embedded viewer and the display server. Due to Flatdroid controlling the viewer this also allows us to implement more features, and optimizations that wouldn't be possible with an external viewer.

#### Controls

Top bar Buttons:

- The back button takes you back to the Flatpak list.
- Keyboard on tap brings up the keyboard, keyboard on hold brings up the extra keys by itself (or puts it down with a keyboard up).
- The X icon closes the currently focused window with an Alt+F4.
- The power icon turns off the app with a SIGINT (X icon leads to more graceful exits).

User Controls:

- Taps correlate to clicks, with double taps correlating to double clicks, and a double tap drag correlating to a left click and drag.
- Dragging correlates to scrolling, with there being support for fling scrolling.
- Tapping, holding, and releasing without a drag correlates to a right click.
- Tapping, holding, and dragging correlates to a left click and drag.
- Using the Android back gesture or button correlates to Alt+left arrow (back on most browsers).
- You can zoom in and out with pinch.
- Two finger dragging allows you to pan a zoomed in screen, with there also being support for fling panning.
- Three finger tap opens up the keyboard.

### Android Integration

Flatdroid does its best to also integrate with Android's own features, this includes:

- Clipboard for text and images.
- Keyboard suggestions.
- Android's theme and accent color (Android 12+) being passed on to Flatpaks.
- App notifications being forwarded to Android.
- Opening web links into your Android browser.

### Home Screen Shortcuts

If you want to access apps more quickly you are able to add shortcuts to them on your home screen. In order to do this you go to the settings for that app, and select "Add to home screen", after that you will be prompted to add a shortcut, once you say yes it gets added to your home screen.

### Non-Flatpak Applications

Flatdroid supports other forms of applications, more specifically it supports Alpine packages, and, to an extent, AppImages.

#### Alpine Packages

This is the more integrated alternative app format, once in the browser if you select the terminal icon from the top bar you can enter any Alpine package you wish to download, and as long as it comes with a .desktop file it can run.

Alpine packages install and uninstall faster, and generally have the same security hardening as Flatdroid does for Flatpaks. The one issue is that Alpine packages can modify Alpine as it is running, which Alpine safe launch mitigates through checking what was modified, but the modifications still go through.

Notable app:
- OBS (obs-studio), the Flatpak for OBS is x86_64 only, so if you're using an ARM device and wish to run OBS through Flatdroid this is how you would do it.

#### AppImages

Flatdroid supports AppImages purely through the Gear Lever Flatpak (it.mijorus.gearlever), and has no native support.

To get Gear Lever working you need to set `APPIMAGE_EXTRACT_AND_RUN=1` in **Environment variables**, the home mode to **App home**, and either turn on **Force X11** or **Offer X11** (recommended as it supports both Wayland and X11, it's enabled for Default and Performant). Once that is done you can import the AppImages you want to use into Gear Lever's App home, open it with Gear Lever, then use that AppImage.

Due to this being a very roundabout way to use AppImages expect a lot of instability.

### Export/Import Flatdroid Data

Most of these options are found on the storage page for per-app or Flatdroid settings.

You are able to export/import:

- Flatdroid's global and per-app settings.
- All app homes.
- All Flatpak settings.
- Individual files to shared/app homes.
- Groups of files via zips to the shared home (Flatdroid unzips the files).

You can also access per-app homes through Android's file picker under Flatdroid.

### flatdroid-sync

`tools/flatdroid-sync` is a shell utility that can transfer Flatpak settings between your PC and Flatdroid. It works by taking a Flatdroid compliant zip and pushing its Flatpak settings to your PC, or taking your PC's Flatpak settings and forming them into Flatdroid compliant zips.

Example Usage:

```
# Imports the individual app settings of the app
flatdroid-sync -i "UnofficialHomestuckCollection_settings.zip"

# Imports while taking a backup of app current settings
flatdroid-sync -b backup_hs.zip -i "UnofficialHomestuckCollection_settings.zip"

# Imports all app settings found within this zip that are tracked by flatpak on
# this system, whilst backing up the current settings
flatdroid-sync -b -i "Flatdroid Flatpak settings 2026-10-24 22-34.zip"

# Exports all Flatpak settings to the specified zip
flatdroid-sync -o all_settings.zip -x

# Exports the Flatpak settings for org.ex.app1 and com.ex.app2
flatdroid-sync -o app1_app2_settings.zip -x org.ex.app1 com.ex.app2

# Exports the Flatpak settings for only com.example.flat
flatdroid-sync -x com.example.flat
```

Dependencies: `zip`, `unzip`.

### Alpine Terminal

In case you want to modify/access Flatdroid's Alpine environment yourself, you have been given shell access to the Alpine environment.

The shell is a developer feature (turn on developer settings), found at the bottom of the overview page for Flatdroid settings as "Open Alpine shell". On first run you will be prompted to install the Alpine package for `foot`, and once installed it will open a minimal Flatdroid viewer session where you can do what you want.

This is also available for individual apps, which allows you to modify files in its app home without using the app itself. This is found at the bottom of the per-app overview.

## Notable Tested Apps

Notable apps which have been tested by the Flatdroid team (me), and their status:

- Works - Is able to run, and works well from the viewer.
- Starts - It runs, but it doesn't work well with the viewer.
- Broken - Doesn't work/run, either intentionally, or too much effort.
- \[Status\] w/ Fixes - Refer to `AppFixes.md` to get it running.

| App | Status | Note |
|---|---|---|
| Obsidian (`md.obsidian.Obsidian`) | Works | |
| Gecko based browsers<br>Firefox (`org.mozilla.firefox`), Floorp (`one.ablaze.floorp`), LibreWolf (`io.gitlab.librewolf-community`), Zen (`app.zen_browser.zen`), etc. | Works | Flatdroid disables Firefox's sandboxes (allow web pages the same access as the app), after that they work. |
| Chromium based browsers<br>Google Chrome (`com.google.Chrome`), Brave (`com.brave.Browser`), Ungoogled Chromium (`io.github.ungoogled_software.ungoogled_chromium`), etc. | Works | As with Firefox the sandbox is automatically disabled. |
| Gear Lever (`it.mijorus.gearlever`) | Works w/ Fixes | Don't expect all AppImages to work well |
| LibreOffice (`org.libreoffice.LibreOffice`) | Works | |
| ONLYOFFICE (`org.onlyoffice.desktopeditors`) | Works | |
| Kdenlive (`org.kde.kdenlive`) | Works | |
| Audacity (`org.audacityteam.Audacity`) | Works | |
| VS Code (`com.visualstudio.code`) | Works | |
| VSCodium (`com.vscodium.codium`) | Works | |
| VLC (`org.videolan.VLC`) | Works w/ Fixes | |
| Unofficial Homestuck Collection (`dev.bambosh.UnofficialHomestuckCollection`) | Works | Electron swap is needed (internet). |
| Prism Launcher (`org.prismlauncher.PrismLauncher`) | Starts w/ Fixes | Minecraft runs however it is recommended for you to use a hardware keyboard and mouse. |
| OBS Studio (Alpine package `obs-studio`) | Starts | Everything works, the UI isn't meant for phones. |
| Steam (`com.valvesoftware.Steam`) | Broken | It requires too much access, and too many app specific fixes to run. Just use GameNative. |
| Bazaar (`io.github.kolunmi.Bazaar`)<br>Flatseal (`com.github.tchx84.Flatseal`) | Broken | Requires access to the `flatpak` CLI, and Flatdroid already does its job. |

Also works:

Foliate, Kate, Mousepad, Konsole, foot, Kwi, LocalSend, KTorrent, GNOME Camera, Kamoso, Pokete, Alpaca.

Also starts:

SuperTux 2, FreeCAD, melonDS, DBeaver, Snes9x, bsnes.

If a Flatpak isn't listed here, and it supports your architecture, it likely also works. Randomized Flatpak testing and edge-case implementations have been done so most Flatpaks should be supported (if you encounter a faulty Flatpak please create an issue).

## Building

- Requirements: Android SDK platforms;android-37.1, build-tools 36, NDK 30, JDK 17+, `make`, `git`, `curl`, `gawk`, `readelf`, `sha256sum`, `b2sum`. platform-tools (for installing with `adb`).
- Clone the repository: `git clone https://github.com/Garaton/Flatdroid.git`.
- Build: In the base directory: `./gradlew assemble[architecture]["Release" or "Debug"]`.
  - ex: `./gradlew assembleArm64Debug`
  - Built APKs are found in `app/build/outputs/apk`.
- Architectures (only 64-bit supported): Arm64, X86_64, Universal.

Notes:

- The first build needs internet access to download proot, talloc, Gradle's dependencies and JDK 21.
- You need to sign release builds with your own key in order to install them.

## Methodology

Alpine rootfs and PRoot are used to install packages and run the Flatpak CLI for install, update, and uninstall. Flatpaks are launched outside of Alpine with a custom launcher under their own PRoot.

Flatpak Needs:

- When running: a runtime at /usr, app at /app, app data in ~/.var/app/\<APP-ID\>, and a .flatpak-info file.
- User namespaces (Android doesn't do namespaces).
- X11 or Wayland server.

Issues:

- bwrap and PRoot have compatibility issues so base `flatpak run` doesn't work (custom launcher used).

How it Works:

- PRoot is used to bind needed flatpak runtime data, and the home on Flatpak launch.
- PRoot fakes success on namespaces, but Android doesn't have namespaces, which creates bwrap incompatibility.
- Flatpaks are launched through a custom launcher to get around bwrap and other issues.
- labwc for Wayland, and labwc + Xwayland for X11, are used for display management.
    - When using an external viewer, Xvnc + Openbox for X11, wayvnc + labwc for Wayland.
- PulseAudio is used for audio/microphone.
- PipeWire, WirePlumber, xdg-desktop-portal, and GStreamer are used for portal based camera.
- xdg-dbus-proxy grants apps their own session bus.

## Security

Issues:

- Sandboxes are disabled in order for Flatpak apps to run.
    - This does not bypass Android's own sandbox.
    - Flatpaks are not isolated from each other.
    - Electron, WebKit, Chromium, Gecko, and QtWebEngine apps all run without their own sandboxes.
- If a Flatpak escapes PRoot, it will have access to everything Flatdroid has access to.

Hardening:

- Every Flatpak launch runs with a seccomp filter and non-dumpable PRoot. This makes Flatpaks reaching the full extent of Flatdroid's permissions more difficult.
- Under normal conditions a Flatpak only has access to the files bound to its PRoot.
- Different "Home Modes" to limit accessible files even more.
- Embedded viewer to avoid putting app information anywhere on localhost.
- Per-Flatpak permissions, with the ability to also disable permissions.
- Optional safe launch to check if a Flatpak's files were modified by another process.
- Other miscellaneous low cost hardening.

Flatdroid does not collect, and does not care to collect any of your own personal data.

## Contributing

### Filing Issues

Include:

- Flatdroid version
- Android version
- Phone/Hardware
- Architecture

If Applicable:

- Affected Flathub app ID
- Any other information you can provide (Flatdroid logs)

If it's a security report, don't open a public issue, instead refer to `SECURITY.md`.

### AppFixes.md

If an app doesn't work but you are able to change Flatdroid settings, the app's environment variables/launch arguments, or use the Alpine terminal, with that being able to fix the app. Please create a pull request with the listed requirements/steps in `AppFixes.md`.

### Rules

- Commit messages are 80 characters maximum per line.
- AI usage is allowed, but must be disclosed.
- Big features that would affect the user/workflow need explicit approval through an issue first there the UI and workflow changes would be discussed.
    - Examples of what would need approval:
        - Adding virtual controllers
        - Support for snaps
        - Support for other distros
        - Viewer changes
    - Examples of what wouldn't need approval:
        - Bug fixes
        - Optimizations
        - App support
- In your pull request, if the change affects performance provide benchmarks of before and after with Flatdroid version, Android version, Phone/Hardware, and Architecture.

### Restrictions

PRoot patches are to be kept to a minimum. Patches must be submitted by themselves or only with the feature they are coupled to. And you must justify why the patch wasn't sent upstream, and what it uniquely contributes to Flatdroid.

Per-app hacks are to be avoided. Fixes should instead be general enough to apply to multiple apps, and if there's a way to support the app without changing Flatdroid's code the fix should go in `AppFixes.md`. App specific fixes will only be accepted if the app is popular enough to warrant supporting it, and `AppFixes.md` would not work, even then it is still highly unlikely to be accepted.

## Acknowledgments

Flatdroid builds on and uses these projects:

- [Termux PRoot](https://github.com/termux/proot): GPL-2.0-or-later, built from a pinned commit (found in `native/build-proot.sh`) with small patches in `native/proot/patches/`
- [talloc](https://talloc.samba.org/talloc/doc/html/index.html): LGPL-3.0-or-later
- [Alpine Linux](https://alpinelinux.org/): rootfs and packages
- [Flatpak](https://flatpak.org/): LGPL-2.1-or-later
- [Flathub](https://flathub.org/)
- [wayvnc](https://github.com/any1/wayvnc): ISC
- [labwc](https://labwc.github.io/): GPL-2.0-only
- [Xwayland](https://gitlab.freedesktop.org/xorg/xserver): MIT
- [TigerVNC](https://tigervnc.org/) (Xvnc): GPL-2.0-or-later
- [Openbox](http://openbox.org/): GPL-2.0-or-later
- [foot](https://codeberg.org/dnkl/foot): MIT
- [PulseAudio](https://www.freedesktop.org/wiki/Software/PulseAudio/): LGPL-2.1-or-later
- [PipeWire](https://pipewire.org/): MIT
- [WirePlumber](https://pipewire.pages.freedesktop.org/wireplumber/): MIT
- [xdg-desktop-portal](https://github.com/flatpak/xdg-desktop-portal): LGPL-2.1-or-later
- [xdg-dbus-proxy](https://github.com/flatpak/xdg-dbus-proxy): LGPL-2.1-or-later
- [GStreamer](https://gstreamer.freedesktop.org/): LGPL-2.0-or-later

## License

Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later). See LICENSE.

## DISCLAIMER

**Not affiliated with Flatpak, Flathub, or any Flatpak app developers.**

Ergo, don't report problems to Flatpak, Flathub, or app developers. Flatdroid runs apps in an unsupported environment, so expect issues. If you are unable to start an app, or it crashes unexpectedly, report the issue here.

