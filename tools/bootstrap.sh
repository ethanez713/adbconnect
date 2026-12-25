#!/usr/bin/env bash
# tools/bootstrap.sh [serial] — one-shot setup, run while adb IS connected to the phone.
#
# Installs the APK, grants what only an adb connection can grant, starts the app so its foreground
# service is live, and pulls the auth token off the device so nobody has to copy it by hand. The
# serial is needed only when several phones are attached.
set -euo pipefail

cd "$(dirname "$0")/.."

APP_ID="com.ezhou.adbconnect"
APK="app/build/outputs/apk/debug/app-debug.apk"
CONFIG_DIR="$HOME/.config"
CONFIG_FILE="$CONFIG_DIR/adbconnect"
TOKEN_FILE="$CONFIG_DIR/adbconnect-token"

# shellcheck source=lib/common.sh
source tools/lib/common.sh

# Symlinked, not copied, so an installed tool cannot drift from the repo's.
log "linking tools into ~/.local/bin"
mkdir -p "$HOME/.local/bin"
ln -sfn "$PWD/tools/aconnect" "$HOME/.local/bin/aconnect"
ln -sfn "$PWD/tools/adbwake" "$HOME/.local/bin/adbwake"
ln -sfn "$PWD/tools/adbpush" "$HOME/.local/bin/adbpush"

ADB="$(find_adb)" || { err "no adb on PATH -- install the SDK's platform-tools first"; exit 1; }

# One phone can be attached twice, as an mDNS service name and as an ip:port, so what has to be
# unique is the hardware serial.
attached_phones() {
  local transport
  for transport in $("$ADB" devices | awk 'NR>1 && $2=="device" && $1 !~ /^emulator-/ {print $1}'); do
    printf '%s %s\n' "$("$ADB" -s "$transport" shell getprop ro.serialno </dev/null | tr -d '\r')" "$transport"
  done | awk '!seen[$1]++ {print $2}'
}

SERIAL="${1:-$(attached_phones)}"
[ -n "$SERIAL" ] || { err "no phone in 'adb devices'"; exit 1; }
if [ "$(wc -l <<<"$SERIAL")" -gt 1 ]; then
  err "several phones are attached; pass the serial of the one to set up:"
  printf '%s\n' "$SERIAL" >&2
  exit 1
fi
log "targeting device $SERIAL"

[ -f "$APK" ] || { err "$APK not found -- run ./gradlew assembleDebug first"; exit 1; }

log "installing $APK"
"$ADB" -s "$SERIAL" install -r "$APK"

log "granting WRITE_SECURE_SETTINGS"
"$ADB" -s "$SERIAL" shell pm grant "$APP_ID" android.permission.WRITE_SECURE_SETTINGS

# Required, not a convenience: One UI refuses to let an app with notifications blocked wake the
# screen, so without this the keep-awake ping never lights a dark phone. It also shows adbpush's
# one-tap update notification. The service's own notice stays hidden -- its channel is created
# blocked. Turning the app's notifications off in Settings undoes this; re-run bootstrap.
log "granting POST_NOTIFICATIONS (screen wake + pushed-update alerts)"
"$ADB" -s "$SERIAL" shell pm grant "$APP_ID" android.permission.POST_NOTIFICATIONS || \
  err "could not grant POST_NOTIFICATIONS; the keep-awake ping will not wake the screen"

# Android hides the Wi-Fi SSID from an app without location access, and the allowed-networks gate
# reads it from the service with no activity showing, hence background. No prompt exists for
# these over adb; the user still has to leave Location switched on.
log "granting location (read the Wi-Fi name for the allowed-networks list)"
for perm in ACCESS_COARSE_LOCATION ACCESS_FINE_LOCATION ACCESS_BACKGROUND_LOCATION; do
  "$ADB" -s "$SERIAL" shell pm grant "$APP_ID" "android.permission.$perm" || \
    err "could not grant $perm; auto-enable on allowed networks will be inactive"
done

# Doze would otherwise drop inbound packets to the listener once the phone has been
# idle for a while -- the exact state the app exists to recover from. Doing it here
# over adb means the user never has to find the toggle by hand.
log "exempting from battery optimisation"
"$ADB" -s "$SERIAL" shell dumpsys deviceidle whitelist "+$APP_ID" >/dev/null

# TURN_SCREEN_ON is an appop, not a runtime permission: it has no prompt and only this
# command grants it, by its string name because the shell name differs across Android versions.
# Without it a ping cannot light a dark screen.
log "granting TURN_SCREEN_ON (wake the screen on adb activity)"
"$ADB" -s "$SERIAL" shell appops set "$APP_ID" android:turn_screen_on allow

# A 512 KiB crash buffer scrolls in minutes, and a crash scan after the fact then finds nothing.
# Samsung caps every buffer at 5 MiB and the shell cannot set the persistent property, so this lasts
# until the next reboot; rerun bootstrap after one.
log "raising logcat buffers to 5 MiB (until reboot)"
"$ADB" -s "$SERIAL" shell logcat -G 5M >/dev/null || err "could not resize the logcat buffers"

log "starting the app"
"$ADB" -s "$SERIAL" shell monkey -p "$APP_ID" -c android.intent.category.LAUNCHER 1 >/dev/null

log "pulling auth token"
umask 077
mkdir -p "$CONFIG_DIR"
token=""
for _ in $(seq 1 10); do # the app writes its token on first launch
  token="$("$ADB" -s "$SERIAL" shell run-as "$APP_ID" cat files/token.txt 2>/dev/null | tr -d '\r\n')" || true
  [ -n "$token" ] && break
  sleep 1
done
[ -n "$token" ] || { err "could not read token.txt via run-as -- is the app running?"; exit 1; }
printf '%s' "$token" > "$TOKEN_FILE"
chmod 600 "$TOKEN_FILE"

log "resolving phone IP"
ip="$("$ADB" -s "$SERIAL" shell ip route get 1.1.1.1 2>/dev/null \
  | awk '{for (i=1;i<=NF;i++) if ($i=="src") print $(i+1)}')" || true
[ -n "$ip" ] || { err "could not determine the phone's LAN IP"; exit 1; }

other_settings="$(grep -v '^IP=' "$CONFIG_FILE" 2>/dev/null)" || true
printf '%s\n' ${other_settings:+"$other_settings"} "IP=$ip" > "$CONFIG_FILE"
chmod 600 "$CONFIG_FILE"

log "done: $CONFIG_FILE -> IP=$ip, token stashed in $TOKEN_FILE"
log "manual, once: Settings > Battery > Background usage limits > Never sleeping apps > add ADB Connection Service"
log "test with: tools/adbwake  (or the installed ~/.local/bin/adbwake)"
log "push a new build with adb unreachable: adbpush app/build/outputs/apk/debug/app-debug.apk"
