# Flatdroid

Android app (`com.garathon.flatdroid`, Kotlin, GPL-3.0-or-later) that installs Flatpak apps from Flathub and runs them without root. A static proot (shipped as native libraries) runs an Alpine rootfs in private storage; Flatpak inside Alpine only installs and updates apps. Each app runs through our own launcher in its own proot root (runtime on `/usr`, app on `/app`). Windows go to labwc + wayvnc (Wayland, the default) or Xvnc + Openbox (apps that only take X11, or Force X11), viewed in Flatdroid's own viewer (an external VNC viewer stays possible); audio goes through PulseAudio in Alpine to an AudioTrack player in the app. One Flatpak runs at a time. HOME is `Documents/Flatdroid`.

## Hard rules

- **Never create git commits or push.** When a commit is due (unit tests pass, or a feature works on the phone), stop, summarise what changed, propose a commit message (see Commits), and wait.
- **No forks or copied code** from other projects without explicit approval. To propose one, give the repository plus alternatives (with one of the alternatives being no fork), each with pros and cons.
- **Mark anything untested as (verify)** in code comments and in what you report; keep confirmed and planned apart.
- **Never describe proot, a setting or a home mode as a sandbox.** It narrows exposure; it doesn't isolate.
- Don't spend time on bubblewrap or stock `flatpak run`; the custom launcher is the design.
- Write temporary files to cache, if something is being downloaded, or will be deleted later that goes to cache. The only files that remain outside of cache are files and directories needed for the app to function and have persistence (Alpine rootfs, Flatpaks, settings, etc), along with files that could crash Flatdroid if removed during a run.
- Do not modify the README.md, if you believe it should be changed, if it needs changing, give short suggestions to the owner, suggestions are not lines to copy paste.

## Working with the owner

- Concise answers. Say directly when the owner (or you) got something wrong.
- When a tool or library is the wrong fit, recommend an alternative instead of chasing its problems.
- The owner tests on the phone and pastes output back; give exact commands, one block per session (Termux, Alpine, adb, in app, etc).
  - Give the owner commands for testing on both ARM phones and X86 wayland through ADB, if the tests are the same merge them (ARM+X86 individual tests vs. ARM+X86 install -> tests).

## Commits

- The owner commits, and may retitle or edit the proposed message.
- Format: a title line, a blank line, a bullet list (one bullet per change), a blank line, then `Co-Authored-By: <model>` (e.g. `Claude Opus 5.5 <noreply@anthropic.com>`) and no other trailer. No prose paragraphs.
- Every line at most 80 characters; a wrapped bullet continues on the next line indented two spaces, under its text.
- A bullet says what changed for the user or the code, with the cause or a measured effect where it matters (`…: 1.2 to 0.93 of a core`). Tests get one bullet of their own (`- Tests: …`).
- The title names the main changes, comma-separated, without a trailing period.
- The message goes in the reply and in the milestone's overview, at the end of the part it covers.

Example:

```
proot EXITKILL, the task bar's progress line on its own surface

- proot patch 0007: PTRACE_O_EXITKILL with --kill-on-exit, so tracees
  die with a killed or crashed proot instead of running their stopped
  syscall untranslated
- BusyLineView: an opaque SurfaceView above the window, so the window
  isn't redrawn every frame (88% to about 27% of a core during a task)

Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>
```

## Environment

- Host: JDK 21 (`JAVA_HOME` set), Android SDK (`ANDROID_HOME`): platform-tools, `platforms;android-37.0`, build-tools 36.0.0, NDK 30.0.16248370, CMake 3.22.1.
- App: targetSdk 37, minSdk 24. ABIs: arm64-v8a and x86_64 only. Native libraries packaged with `useLegacyPackaging = true`, 16 KB page aligned.

## Commands

- Build: `./gradlew assembleDebug` (flavors `arm64`, `x86_64`, `universal`; native/build-proot.sh runs from Gradle and needs make, git, curl, b2sum, gawk, readelf on the host)
- Unit tests: `./gradlew testDebugUnitTest testReleaseUnitTest` (release builds have their own source set)
- Install and run: `./gradlew installArm64Debug` (Waydroid: `installX86_64Debug`), then `adb shell am start -n com.garathon.flatdroid/.MainActivity`
- Logs: `adb logcat --pid=$(adb shell pidof com.garathon.flatdroid)`

## Code conventions

- Kotlin for the app; POSIX sh for guest glue (Alpine setup, helper start-up); C only for native helpers (proot build, `fdsec`, `fdshm`, `fdv4l2`), the viewer's frames (`fdview`), camera frames (`fdframe`) and file walks and checks (`fdwalk`).
- Build the proot invocation as an argument list in one place, used by setup and the launcher. Never build it as a shell string.
- Start every proot from a cleared environment (`env -i` equivalent) with absolute paths; never rely on ambient state.
- Pure Kotlin, unit-tested: metadata parser (keyfile; trim spaces around `=`), bind and argument builders, path mapping, ELF architecture check.
- Every launch: non-dumpable proot, `fdsec` run first inside the root (before `/usr/bin/env`). `fdsec` checks its own filter took effect (a marker rule, plus `Seccomp_filters` where the kernel reports it — 5.9+, not the T607's 4.19) and refuses to exec the app otherwise.
- Keep architecture strings (`aarch64`, `aarch64-linux-gnu`) parameterised.
- Avoid referencing documents outside of the repository outside of the README. Comments shouldn't refer to "section 13", or "DocumentNotInRepository.md". Avoid referencing prompts in comments (e.g. "applied the requested change to optimize the file storage process", etc).
- No device or app-specific code or comments: no test device names ("faster on the T607"), no Flatpak app IDs or app names in app code; describe the general case ("on a Cortex-A53", "apps that use the camera portal"). App IDs in unit tests as example data are fine. And when it comes to previews, the agreed upon ok generic app is `org.xfce.mousepad`.

## Pre v1.0 Milestones

1. **Skeleton APK:** application ID, Kotlin, targetSdk 35+, minSdk 24, proot native libraries, run `echo hi` in an extracted Alpine.
2. **Setup flow:** extract the rootfs, `apk add flatpak tigervnc openbox pulseaudio ca-certificates`, add Flathub, other config file setup; progress UI and resume. Along with settings setup menu (will be filled with more settings later on, initially just the language question).
3. **Metadata parser and launcher builder:** (pure Kotlin, unit-tested), producing the proot argument list. Reproduce the tested launches from the app. No shared storage access yet. This should let us connect to flatpaks from a VNC viewer. Possible version number `0.3`.
3.5. **Code review follow-ups:** the accepted changes from the full code review: `/dev` built from metadata without Binder, external viewer hardening, helpers without fake root (measured: not possible, kept), Electron swap clean-up at start-up, FileObserver waits, no abstract X socket (`-nolisten local`), a run on the Android 17 emulator, the second review's fixes (relaunch bind check, bounded reads, synced settings files, Electron cache clean-up on reset, strings), 30 frames/s by default with a 60 frames/s setting and developer frame rate settings, Python removed from the build, title bar and GPU runtime developer settings, repair after a killed task, bigger section headers.
4. **Audio and microphone:** the AudioTrack player reading the simple-protocol socket; microphone input (AudioRecord into a PulseAudio source, used only while the app records); per-app Sound and Microphone permissions (the microphone asked per session in a notification, "Always allow" as a developer setting); camera research (done; built in 5.5); proot pinned to 5.1.107.97 for its SysV shared memory fix.
5. **Files:** HOME on `Documents/Flatdroid`, private dot-dir binds, standard home folders (Pictures, Documents, …), Import picker, DocumentsProvider, optional All files access toggle; a Storage category (clear, reset, export and import of Flatdroid's settings, per-app settings and app data); no minimise button in GTK apps' own title bars. (By this point something resembling the final UI should be implemented, since there's app interactions and setting toggles). Possible version number `0.5`.
5.5. **Camera:** Flatpak's camera portal fed by Android's camera (D-Bus, PipeWire, WirePlumber, `xdg-desktop-portal` and a GStreamer source in the helpers; the app's bus through `xdg-dbus-proxy`), which also gives every app a session bus (KDE single-instance apps such as KMines need one). Off for every app by default, at every security level; turned on per app.
6. **Hardening:** build proot non-dumpable and add the `fdsec` seccomp helper to every launch; refuse to launch if `Seccomp_filters` shows no filter. Adds the security level setup setting, which needs the shared home from milestone 5.
7. **Embedded viewer:** Flatdroid's own RFB viewer (Kotlin, with `fdview` reading frames into memory and posting them through a buffer queue straight to Android's compositor on Android 10 and later) on the display's Unix socket (no TCP port, no password); the external viewer stays as a setting, off by default.
8. **UI:** if not fully done yet, it should be done here. It is expected that by this point most UI will already be done, and the UI Document has already been requested.
9. **Feature cleanup:** It is expected that some requested features will be missed as they have not fully pertained to what was needed in the previous milestones, this milestone is aimed at getting the rest of the features that could have been missed. Also handle links using possibly OpenURI portal and/or `xdg-open` stand-in. Also at this point with a mostly working app we consider what else might be nice before initial release.
10. **Testing:** experiment 9 (background survival and child-process limits); a review of the codebase for device- or app-specific code and comments, removed or made general. Different Android version testing to guarantee support. Implementing more general Flatpak support vectors. A review of what apps ask for in their Flatpak metadata (`filesystems`, `sockets`, `devices`, bus names, `features`, extensions) across Flathub, sorted into what Flatdroid supports, could support (such as `xdg-data/flatpak` for Flatpak managers) and can't, with how many apps each affects. Review of what threads/processes could be merged, or paused/stopped during different portions of the app to reduce memory/cpu usage (possibly paired with a performance setting preset, where there's a CPU/memory/battery efficiency mode, a default mode like with security, then a quality setting, could turn on or off settings like audio quality as well for these presets, that is if it's determined to be worth it enough).
