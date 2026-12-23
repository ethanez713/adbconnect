# shellcheck shell=bash
# locate.sh -- find the adbconnect app's listener on the LAN and talk to it. Sourced by adbwake and
# adbpush, after common.sh.
#
# The app's listener is the one thing on the phone that can be found by scanning: fixed port, always
# up. adbd cannot be -- wireless debugging binds a random high port, and nothing at all when it is
# off.

CONFIG="$HOME/.config/adbconnect"
DEVICE_STATE="$HOME/.config/android-device"
TOKEN_FILE="$HOME/.config/adbconnect-token"
PORT=47821
PROBE_TIMEOUT="${ADBWAKE_PROBE_TIMEOUT:-3}"

require_token_and_tools() {
  local tool
  for tool in curl jq; do
    command -v "$tool" >/dev/null || { err "$tool is not installed"; exit 1; }
  done
  [ -f "$TOKEN_FILE" ] || { err "no $TOKEN_FILE (run tools/bootstrap.sh first)"; exit 1; }
  TOKEN="$(<"$TOKEN_FILE")"
  [ -n "$TOKEN" ] || { err "$TOKEN_FILE is empty"; exit 1; }
}

# Every address the phone has been seen at: the saved hint, then every ip:port aconnect remembers.
remembered_ips() {
  { sed -n 's/^IP=\(.*\)/\1:/p' "$CONFIG" 2>/dev/null; cat "$DEVICE_STATE" 2>/dev/null; } | endpoint_ips
}

# This machine's /24 plus every one the phone has lived on: a router can hand the two addresses on
# different subnets and still route between them.
sweep_prefixes() {
  { lan_prefix; remembered_ips | sed 's/\.[0-9]*$//'; } | awk 'NF && !seen[$0]++'
}

sweep_for_listener() {
  local prefix
  for prefix in $(sweep_prefixes); do
    log "sweeping ${prefix}.0/24 for the app's listener on $PORT"
    sweep_subnet "$prefix" "$PORT" "$PROBE_TIMEOUT"
  done
}

# phone_request <ip> <path> [curl args...]: sets HTTP_CODE and BODY. The URL goes in on stdin because
# it carries the token, and a command line is visible to every process on the machine.
phone_request() {
  local ip="$1" path="$2" response; shift 2
  response="$(curl -sS -w '\n%{http_code}' -K - "$@" \
    <<<"url = \"http://$ip:$PORT$path?token=$TOKEN\"")" || return 1
  # shellcheck disable=SC2034 # read by the callers
  HTTP_CODE="${response##*$'\n'}"
  BODY="${response%$'\n'*}"
}

# body_field <name>: empty when the field is absent, null or false.
body_field() { jq -r --arg f "$1" '.[$f] // empty' <<<"$BODY" 2>/dev/null; }

# with_phone <function> [ip]: calls the function with each address that might be the phone until one
# settles it. The function returns 0 for done, 1 to try the next address, 2 to stop. Remembered
# addresses go first: far cheaper than a sweep, and right the instant the phone is back at one.
with_phone() {
  local action="$1" hint="${2:-}" tried="" ip source
  for source in hint_and_remembered sweep_for_listener; do
    for ip in $($source "$hint"); do
      case " $tried " in *" $ip "*) continue ;; esac
      tried="$tried $ip"
      tcp_open "$ip" "$PORT" "$PROBE_TIMEOUT" || continue
      "$action" "$ip"
      case $? in 0) return 0 ;; 2) return 1 ;; esac
    done
  done
  err "no phone that accepts this token is answering on port $PORT"
  err "(swept: $(sweep_prefixes | sed 's#$#.0/24#' | paste -sd' ' -)). If the phone is awake with"
  err "the app running, it is likely on a subnet this machine cannot route to: a guest or"
  err "AP-isolated split. Put both on one subnet (phone hotspot, USB, or a Tailscale tailnet)."
  return 1
}

hint_and_remembered() { printf '%s\n' "$1"; remembered_ips; }

# Not a reason to stop: each phone running the app has its own token, so this may be another one.
report_wrong_token() { err "$1 rejected the token; if that is your phone, re-run tools/bootstrap.sh"; }
