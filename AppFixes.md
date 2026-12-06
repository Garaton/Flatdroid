Settings, environment variables, and launch arguments some Flatpaks need under Flatdroid.

Settings are on the app's settings page. Environment variables and launch arguments need Settings > Developer options turned on. Then open the app's settings and enter them under Launch > Environment variables (one NAME=value per line) or Launch > Launch arguments (separated by spaces, added after the app's own command). Changes apply at the app's next launch.

# VLC (org.videolan.VLC)
Environment variables:
```
VLC_PLUGIN_PATH=/app/lib/vlc/plugins
VLC_DATA_PATH=/app/share/vlc
```

# Gecko based browsers (org.mozilla.firefox, one.ablaze.floorp, etc)
Environment variables:
```
# Needed for some phones so tabs don't crash
MOZ_SHM_NO_SEALS=1
```

# Prism Launcher (org.prismlauncher.PrismLauncher)
Settings:
- Force X11/Xwayland
- Rendering: OpenGL

# Gear Lever (it.mijorus.gearlever)
Settings:
- App home
- Offer X11 (on by default except for Hardened where its a developer setting), or Force X11 to support X11 apps

Environment variables:
```
APPIMAGE_EXTRACT_AND_RUN=1
```

# Zed (dev.zed.Zed)
Environment variables:
```
ZED_FLATPAK_NO_ESCAPE=1

# Disables GPU warning
ZED_ALLOW_EMULATED_GPU=1
```
