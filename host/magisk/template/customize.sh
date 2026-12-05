# SIM Relay host module installer hook (sourced by Magisk, APatch or KernelSU). GPL-3.0-or-later.
# APatch and KernelSU leave mounting a module's system folder to a separately installed "metamodule" in their recent
# versions (their daemon names the feature): without one the app this module carries never appears, and nothing says
# why (APatch 11282, 4 Nov 2026). Stop here and say what to do instead.
# A metamodule says so in its module.prop: "metamodule=1" or "metamodule=true", in any case, spaces allowed (what
# KernelSU's own daemon accepts; this check knew "metamodule=1" only, so a phone whose metamodule wrote "true" was
# told that none is installed, 3 Dec 2026). One that is switched off or marked for removal mounts nothing.
# [TS_ADB]: /data/adb, another folder only in a test.
has_metamodule() {
  for f in "$TS_ADB"/modules/*/module.prop "$TS_ADB"/modules_update/*/module.prop; do
    [ -f "$f" ] || continue
    m=${f%/module.prop}
    [ -e "$m/disable" ] || [ -e "$m/remove" ] && continue
    v=$(sed -n 's/^[[:space:]]*metamodule[[:space:]]*=//p' "$f" | head -n 1 | tr -d ' \t\r' | tr 'A-Z' 'a-z')
    case "$v" in 1|true) return 0 ;; esac
  done
  return 1
}
TS_ADB=${TS_ADB:-/data/adb}
if [ "$APATCH" = true ] || [ "$KSU" = true ]; then
  RM=APatch; D=$TS_ADB/apd; [ "$KSU" = true ] && { RM=KernelSU; D=$TS_ADB/ksud; }
  if grep -q metamodule "$D" 2>/dev/null && ! has_metamodule; then
    ui_print "! $RM mounts a module's files only through a mount"
    ui_print "! metamodule, and none is installed: TosbiSim's app"
    ui_print "! would not appear."
    abort "! Install one first (e.g. meta-overlayfs, Magic Mount or Hybrid Mount), restart, then install TosbiSim again."
  fi
fi
# The app this module carries needs Android 11 (API 30). On an older Android this install went through and said
# "installed", and Android then leaves such an app out at the restart without a word: the owner's phone would never
# find a host. Say so here, where it is read (30 Nov 2026: a host named as a Galaxy J7 Core, a model whose own
# firmware stops at Android 9, "everything installed", never seen by the phone; its Android version not known yet).
SDK=${API:-$(getprop ro.build.version.sdk)}
if [ -n "$SDK" ] && [ "$SDK" -lt 30 ] 2>/dev/null; then
  ui_print "! TosbiSim Host needs Android 11 or newer."
  ui_print "! This phone runs Android $(getprop ro.build.version.release)."
  abort "! Not installed. A phone that stops at an older Android needs a newer (custom) system first."
fi
# A new install means a host is wanted again: the mark "Stop using this phone as a host" left behind (the app's
# Retire.givenBack) and its boot script go (a tester reinstalled after a removal, 4 Nov 2026). Here, and once more by
# service.sh at the first boot: a restart right after the install lost this delete on the APatch emulator.
touch "$MODPATH/installed-afresh"
if [ "$BOOTMODE" = true ]; then
  settings delete global tosbisim_given_back >/dev/null 2>&1
  rm -f /data/adb/service.d/tosbisim-given-back.sh
fi
# The daemon for this phone's Android (Magisk's ARCH, from ro.product.cpu.abi): 64-bit, or 32-bit (cheap phones, old
# ones on custom ROMs). The module carries both; only this one stays.
case "$ARCH" in
  arm64) ABI=arm64-v8a ;;
  arm) ABI=armeabi-v7a ;;
  *) abort "! unsupported processor: $ARCH (TosbiSim needs an ARM phone)" ;;
esac
mv -f "$MODPATH/bin/$ABI/simrelayd" "$MODPATH/simrelayd" || abort "! the module has no daemon for $ABI"
rm -rf "$MODPATH/bin"
set_perm "$MODPATH/simrelayd" 0 0 0755
# Installed from inside the app (one APK for everyone): the module carries no APK, so take the installed one.
PRIV="$MODPATH/system/priv-app/SimRelayHost"
if [ ! -f "$PRIV/SimRelayHost.apk" ]; then
  APK=$(pm path dev.simrelay.host 2>/dev/null | head -1 | sed 's/^package://')
  [ -f "$APK" ] || abort "! Install the TosbiSim Host app first, then install this module from inside it"
  mkdir -p "$PRIV" && cp "$APK" "$PRIV/SimRelayHost.apk" || abort "! could not copy the app"
  set_perm_recursive "$PRIV" 0 0 0755 0644
  ui_print "- using the installed TosbiSim Host app ($APK)"
fi
ui_print "- TosbiSim Host is installed."
ui_print "- Restart the phone: TosbiSim starts by itself and opens"
ui_print "  its screen, ready to pair with your phone."
# Android keeps a parsed copy of system apps in /data/system/package_cache and, for files on the system
# partition, only invalidates it on an OTA (mtime is ignored). Drop ours so an updated APK is re-read.
rm -f /data/system/package_cache/*/SimRelayHost-*
