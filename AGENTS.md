# Flatdroid

Android app (`com.garathon.flatdroid`, Kotlin, GPL-3.0-or-later) that installs Flatpak apps from Flathub and runs them without root. A static proot (shipped as native libraries) runs an Alpine rootfs in private storage; Flatpak inside Alpine only installs and updates apps. Each app runs through our own launcher in its own proot root (runtime on `/usr`, app on `/app`), with `fdsec`'s seccomp filter in front of it. Windows go to labwc (Wayland, the default; X11 apps and Force X11 through its Xwayland), whose frames Flatdroid's own viewer takes straight from it (`ext-image-copy-capture` into shared memory), or to Xvnc + Openbox (an X11 app's Standalone X server setting, on by default with an external viewer), read by the viewer over RFB on a Unix socket. An external VNC viewer is an opt-in setting (wayvnc or Xvnc on a port). Audio goes through PulseAudio in Alpine to an AudioTrack player, the microphone through AudioRecord into a PulseAudio source. Every app gets a session bus (through `xdg-dbus-proxy`) with Flatdroid's portals; the camera goes through Flatpak's camera portal (PipeWire, WirePlumber, `xdg-desktop-portal`), off per app by default. Security levels (Performant, Default, Hardened) set the per-app defaults. One Flatpak runs at a time. HOME is `Documents/Flatdroid` (or a private or temporary home per app).

## Hard rules

- **Never create git commits or push.** When a commit is due (unit tests and lint pass, and a feature works on the phone where it can be tested), stop, summarise what changed, propose a commit message (see Commits), and wait.
- **No forks or copied code** from other projects without explicit approval. To propose one, give the repository plus alternatives (with one of the alternatives being no fork), each with pros and cons.
- **Mark anything untested as (verify)** in code comments and in what you report; keep confirmed and planned apart.
- **Never describe proot, a setting or a home mode as a sandbox.** It narrows exposure; it doesn't isolate.
- Don't spend time on bubblewrap or stock `flatpak run`; the custom launcher is the design.
- **Temporary files go in cache** (downloads, anything deleted later). The cache can vanish at any time, even mid-task, so a temporary file moves to the work folder (`no_backup/work`, `AppData.workDir`) only when losing it mid-run would crash Flatdroid or a running app, or stop a task with no way to restart it (guest `/tmp` and `/dev/shm`, app roots, session sockets, a running app's cache, import staging). The work folder holds only what a running session or task uses: each removes its own when it ends (an app's cache moves back to cache), and Flatdroid's start clears what a killed run left, except what the user is still asked about (import staging, the temporary home). What a task can simply redo stays in cache (rootfs download, `apk-cache`, Electron downloads). Outside both: only what Flatdroid needs to work and keep (Alpine rootfs, Flatpaks, settings, app data).
- Do not modify the README.md. If it needs changing, give the owner short suggestions, not lines to copy and paste.
- **Released versions have users.** A change to a settings key, Flatdroid's storage layout or Alpine's package list must work on an existing install (read the old form, or move it once), not only after a reset. Settings that were removed are ignored when loading.
- **Priorities: security, then app compatibility, then speed.** A change that weakens protection is rejected unless it is an explicit opt-in (the Performant level, a per-app setting) whose hint names what it gives up. Turning off a protection that can't work under proot (an app's own namespace sandbox) loses nothing. Hardening may cost speed, a lot when it stops a lot: measure the cost, say what it stops, and let the Performant level turn it off when the cost is high.

## Working with the owner

- Concise answers. Say directly when the owner (or you) got something wrong.
- Before changing code for a new feature, give a plan with the open questions (each with a recommended option) and wait for the answers.
- When a tool or library is the wrong fit, recommend an alternative instead of chasing its problems.
- The owner edits files directly between turns. Something you wrote that is gone was usually removed on purpose: read the current file and ask before restoring it.
- The owner tests on the phone and pastes output back; give exact commands, one block per session (Termux, Alpine, adb, in app, etc).
  - Give commands for both ARM phones and x86_64 Waydroid through adb. If the tests are the same, merge them (ARM+X86 individual tests vs. ARM+X86 install -> tests).

## Commits

- The owner commits, and may retitle or edit the proposed message.
- Format: a title line, a blank line, a bullet list (one bullet per change), a blank line, then `Co-Authored-By: <model>` (e.g. `Claude Opus 5.5 <noreply@anthropic.com>`) and no other trailer. No prose paragraphs.
- Every line at most 80 characters; a wrapped bullet continues on the next line indented two spaces, under its text.
- A bullet says what changed for the user or the code, with the cause or a measured effect where it matters (`…: 1.2 to 0.93 of a core`). Tests get one bullet of their own (`- Tests: …`).
- The title names the main changes, comma-separated, without a trailing period.
- The message goes in the reply.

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

- Host: JDK 21 (`JAVA_HOME` set) for the build and the Gradle daemon (`gradle/gradle-daemon-jvm.properties`, which Gradle downloads when missing), the JDK F-Droid builds with. Android SDK (`ANDROID_HOME`): platform-tools, `platforms;android-37.1`, build-tools 36.0.0, NDK 30.0.16248370.
- Native builds run from Gradle and need make, git, curl, sha256sum, b2sum, gawk and readelf on the host. Native host tests need cc, the JDK's JNI headers, gcc's libasan, libubsan and libtsan for `--sanitize`, and libseccomp for `fdv4l2/test.sh`'s run without `statx`.
- App: compileSdk 37.1, targetSdk 37, minSdk 24 (Android 7.0). ABIs: arm64-v8a and x86_64 only (flavors `arm64`, `x86_64`, `universal`). Native libraries packaged with `useLegacyPackaging = true`, 16 KB page aligned.
- Pins: proot (`PROOT_COMMIT`) and talloc (`TALLOC_VERSION`) in `native/build-proot.sh`, the Alpine minirootfs and its hashes in `native/alpine.properties`. proot's patches are in `native/proot/patches/`, their reasons in `native/proot/README.md`. Re-check every patch when `PROOT_COMMIT` changes.
- Test targets: an arm64 phone and Waydroid (x86_64). Old Android versions on emulator images: the API 24 image runs kernel 3.10 (no memfd), API 26 kernel 3.18.

## Commands

- Build: `./gradlew assembleDebug` (release: `./gradlew assembleRelease`, signed on the owner's machine; each release bumps `versionName` and `versionCode` in `app/build.gradle.kts`)
- Unit tests: `./gradlew testDebugUnitTest testReleaseUnitTest` (release builds have their own source set). CI runs these plus `assembleDebug` and lint on pushes and pull requests to `main`.
- Lint: `./gradlew lintArm64Debug` (CI runs it; errors fail the build). `OsConstants.O_CLOEXEC`, `Os.fcntlInt` and `ProcessBuilder`'s redirects exist (hidden) from Android 7.0, checked on the API 24 and 26 images, so their `NewApi` errors are suppressed where they are used, each with its reason.
- Native host tests (in `native/`): `fdwalk/test.sh --sanitize`, `fdframe/test.sh --sanitize [ndk dir]` and `fdview/test.sh --sanitize [ndk dir]` (with the NDK they also run the NEON code on an adb phone), `fdsec/test.sh <ndk dir>`, `fdv4l2/test.sh <ndk dir>`. Run the matching one after changing that C.
- Install and run: `./gradlew installArm64Debug` (Waydroid: `installX86_64Debug`), then `adb shell am start -n com.garathon.flatdroid/.MainActivity`
- Logs: `adb logcat --pid=$(adb shell pidof com.garathon.flatdroid)`
- On a debug build, Flatdroid's files: `adb shell run-as com.garathon.flatdroid` (`files/alpine/rootfs`, `files/appdata/<ID>`, `files/*.properties`, `no_backup/work`, `cache/logs/flatdroid.log`).

## Layout

- `app/src/main/java/com/garathon/flatdroid/`: `alpine` (rootfs, its programs, generated config), `setup`, `proot` (the invocation, fdsec, processes), `launcher` (metadata, binds, `/dev`, environment, Electron), `session` (a running app: helpers, bus and portals, links), `flatpak` (tasks, catalog, Flathub, file checks), `viewer`, `audio`, `camera`, `storage` (homes, imports, exports, sizes), `settings`, `shortcuts`, `ui`, `util`.
- `native/`: one folder per C library (sources, `build.sh`, host tests), run by `build-libraries.sh`; proot's build script, with its patches and talloc's configuration in `proot/`. Gradle runs both scripts.
- `tools/`: `flatdroid-sync` (settings zips on a PC), security probes, icon generation.
- `AppFixes.md`: settings and variables single apps need. `SECURITY.md`: the public security policy.

## Code conventions

- Kotlin for the app; POSIX sh for guest glue (Alpine setup, helper start-up); C only for native helpers (proot build, `fdsec`, `fdshm` with `fdmemfd`, `fdstatx` and `fdlegacy`, `fdv4l2` with `fduevent`, `fdgl`, labwc's EGL and GLES stand-ins), the viewer's frames (`fdview`, and `fdshare` before Android 10), camera frames (`fdframe`) and file walks and checks (`fdwalk`, `fdcheck`, `fdsnap`).
- C where a benchmark on a slow phone (Cortex-A53) shows it beats Kotlin, unless the action is very rare. NEON is fine for hot per-frame work, with a plain C path for x86_64. Thread pools (Kotlin or pthreads) have at most 4 threads; background nice-to-have work (size walks) runs on one.
- No new process, package or always-running thread for a nice-to-have. A new process states its measured cost and what else it serves. Measuring code (timings, frame counters) stays behind `BuildConfig.DEBUG` (`util/debug`), out of release builds, except the viewer's profiler (`viewer/profiler`), a developer setting.
- Fix a class of apps, not one app: when the kind of app can be detected or the fix is harmless for others, build it into Flatdroid. Only a fix for a single app goes into `AppFixes.md`.
- No new proot patches for features or hardening; look for a launcher, bind or Kotlin solution first. A small bug fix upstream would plausibly take can be proposed for approval.
- Build the proot invocation as an argument list in one place, used by setup and the launcher. Never build it as a shell string.
- Start every proot from a cleared environment (`env -i` equivalent) with absolute paths; never rely on ambient state.
- Pure Kotlin, unit-tested: metadata parser (keyfile; trim spaces around `=`), bind and argument builders, path mapping, ELF architecture check.
- Every launch: non-dumpable proot, `fdsec` run first inside the root (before `/usr/bin/env`). `fdsec` checks its own filter took effect (a marker rule, plus `Seccomp_filters` where the kernel reports it, 5.9 and later) and refuses to exec the app otherwise. Every other proot (helpers, flatpak CLI, setup) runs fdsec too; only the Alpine shell's can be turned off, in developer settings. Any process Flatdroid starts outside proot must be non-dumpable.
- Keep architecture strings (`aarch64`, `aarch64-linux-gnu`) parameterised.
- Avoid referencing documents outside of the repository outside of the README. Comments shouldn't refer to "section 13", or "DocumentNotInRepository.md". Avoid referencing prompts in comments (e.g. "applied the requested change to optimize the file storage process", etc).
- No device or app-specific code or comments: no test device names ("faster on the T607"), no Flatpak app IDs or app names in app code; describe the general case ("on a Cortex-A53", "apps that use the camera portal"). App IDs in unit tests as example data are fine. And when it comes to previews, the agreed upon ok generic app is `org.xfce.mousepad`.
- User-facing text: American English. Hints are one or two short, plain sentences: what it does, then the cost. No semicolons, no marketing words, nothing the user learns at once by using it. Keep what changes a decision (data loss, security exposure). Same terms everywhere ("app home", "Import/Export files"). In-progress statuses end with an ellipsis ("Preparing files…").

## Facts that cost time to learn

- **No user namespaces** on many Android kernels (`unshare -U` gives EINVAL or EPERM); proot fakes success but isolates nothing. bwrap runs under proot, but link2symlink's hard-linked files can't be opened inside its sandbox, so stock `flatpak run` fails.
- **`.l2s`:** Flatpak's hard links are symlinks into `<rootfs>/.l2s`. Every proot touching Flatpak files needs `-b <rootfs>/.l2s` and `PROOT_L2S_DIR`, or binaries are "not found".
- **`--sysvipc` is required** (apps fail `shmget` without it). Apps run as the Android user (no `--change-id=0:0`). Xvnc does need fake root: `setgid`/`setuid` before `xkbcomp`, else "XKB: Failed to compile keymap".
- **"No such file or directory" for a file that exists** is usually a missing ELF interpreter, e.g. a binary of the other architecture (ELF bytes 18–19: `b7 00` aarch64, `3e 00` x86_64).
- **Flatpak apps don't run inside Alpine.** A file only in Alpine's `/root` is invisible to an app; only binds reach it.
- **Required in every app:** `XDG_DATA_DIRS=/app/share:/usr/share:/usr/share/runtime/share` (GTK4 aborts without its schema) and generated `/etc` files (`resolv.conf`, `hosts`, `machine-id`, `passwd`, `group` with the Android UID).
- **GTK dialogs crash** unless glycin's sandbox is off: `/.flatpak-info` (`name=<ID>.Devel`, `[Instance] build=true`) and `GLYCIN_DISABLE_SANDBOX=i-know-the-risks`. GTK4 then needs `GDK_DEBUG=no-portals` to save (Flatdroid serves no FileChooser portal).
- **Old kernels need stand-ins:** before 3.17 no `memfd_create` (`libfdmemfd.so`, `fdshm`, `fdsec`'s seal answers); before 4.8 seccomp runs before ptrace's entry stop (proot handles both orders); before 5.8 `statx` has no mount ID, which Alpine's flatpak needs (`libfdstatx.so`); x86_64 Android 8 and later trap legacy calls (`readlink`: patch 0005; `epoll_wait`, `poll`, `select`, and `epoll_create`, `inotify_init`, `alarm`, `pause`, `creat`, `mknod`, which proot answers with ENOSYS: `libfdlegacy.so`).
- **Empty shell variables** give `can't sanitize binding "/.l2s"`. Build absolute paths in code and start proot from `env -i`.
- **Scoped storage:** at targetSdk 30 and later the app sees only files it created in `Documents/`. Others need All files access (a toggle).
- **Non-dumpable processes are invisible to their own app** (Android mounts `/proc` with `hidepid`), so Flatdroid finds its proots through their tracees' `TracerPid`. `/proc/<pid>/mem` is a plain `open()`: only non-dumpable stops it. proot fakes success for a tracee's `PR_SET_DUMPABLE`, so nothing under proot can be made non-dumpable. A seccomp filter on proot itself breaks it, so the filter goes inside the root.
- **Cancelling flatpak** can leave the repository half-pruned and links without content: give it time on SIGINT, then clean up. `flatpak repair` is not usable under proot (false checksum errors, deletes objects).
- **Leftover sessions:** a force-stop can leave proot trees running. Flatdroid ends them at start.
- **A Flatpak's CPU and memory** show under its own process names (`Xvnc`, `libproot.so`, the app's binaries). Measure by Flatdroid's UID.
- **Audio latency** follows the player's buffer size (a 2 s buffer gave 2 s of delay).
- **Harmless log noise:** `/run/host/font-dirs.xml` missing, xkbcomp keymap warnings, `mieq` handler warnings, Openbox's Xinerama message, `pcilib` errors, Xlib's `MIT-SHM missing`, GLib `faccessat` warnings, an `appstreamcli` segfault during `apk add flatpak`, `bwrap: Can't open source /dev/full` after `flatpak install`, D-Bus/portal connection errors, Chromium's `inotify max_user_watches`, OpenAL Soft's PipeWire error, Xvnc's "Owner of /tmp/.X11-unix should be set to root".
