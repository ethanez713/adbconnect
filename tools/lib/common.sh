# shellcheck shell=bash
# common.sh -- helpers every tool here needs. Sourced, never run.

# Progress goes to stderr so results can be read from stdout.
log() { printf '>> %s\n' "$*" >&2; }
err() { printf '!! %s\n' "$*" >&2; }

# The SDK's adb first: a distribution's own can be too old to know `adb pair`, and running two
# versions side by side makes each kill the other's server, dropping every connection.
find_adb() {
  local sdk_adb="$HOME/Android/Sdk/platform-tools/adb"
  if [ -x "$sdk_adb" ]; then printf '%s\n' "$sdk_adb"; else command -v adb; fi
}

# tcp_open <ip> <port> <timeout>: 0 open, 124 timed out, anything else refused or unroutable.
tcp_open() {
  timeout "$3" bash -c "exec 3<>/dev/tcp/$1/$2" 2>/dev/null
}

# The first three octets of this machine's LAN address. Keyed off the default-route interface: WSL
# also carries a scope-global 10.255.255.254/32 alias on lo, which otherwise wins and yields a dead
# subnet.
lan_prefix() {
  local dev
  dev="$(ip -4 route show default 2>/dev/null \
         | awk '{for (i=1; i<NF; i++) if ($i=="dev") {print $(i+1); exit}}')"
  ip -4 -o addr show ${dev:+dev "$dev"} scope global 2>/dev/null \
    | awk '$2!="lo" && $4 !~ /\/3[12]$/ {print $4; exit}' \
    | cut -d/ -f1 | sed 's/\.[0-9]*$//'
}

# The addresses in a list of endpoints on stdin, in order, deduped. mDNS service names carry no
# address and drop out.
endpoint_ips() {
  sed -n 's/:.*//p' | grep -E '^[0-9]+(\.[0-9]+){3}$' | awk '!seen[$0]++'
}

# sweep_subnet <prefix> <port> <timeout>: every host in the /24 with that port open.
#
# Give it seconds, not a fraction of one: Wi-Fi power-save delays a phone's first SYN-ACK well past
# what a mains-powered host needs, so a short probe drops the one device the sweep exists to find.
# Probes run in parallel, so the timeout is roughly the wall time of the sweep, not a per-host cost.
sweep_subnet() {
  local prefix="$1" port="$2" probe_timeout="$3" i running=0
  for i in $(seq 1 254); do
    { tcp_open "$prefix.$i" "$port" "$probe_timeout" && printf '%s\n' "$prefix.$i"; } &
    running=$(( running + 1 ))
    [ "$running" -ge 128 ] && { wait; running=0; }
  done
  wait
}
