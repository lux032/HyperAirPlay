#!/system/bin/sh
ui_print "- Installing HyperAirPlay Native A/V Sync (Zygisk)..."
if [ "$ARCH" != "arm64" ]; then
  abort "! Unsupported architecture: $ARCH (arm64-v8a required)"
fi
set_perm_recursive "$MODPATH" 0 0 0755 0644
ui_print "- Done. Reboot to activate system-wide native A/V sync across YouTube, Bilibili, TikTok, and Chrome."
