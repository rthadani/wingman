#!/usr/bin/env bash
# One-time Linux setup for the current user: installs and starts the PipeWire to
# snd-aloop mirror services. Run as the user who will run wingman, from a real
# login session. Needs the snd-aloop module loaded (see README), which is the
# only step that requires root.
#
# Overrides: MIC_SOURCE (PipeWire source node for the mic), CALL_SINK (PipeWire
# sink node whose monitor carries the call audio).
set -euo pipefail

repo="$(cd "$(dirname "$0")/.." && pwd)"
die() { echo "error: $*" >&2; exit 1; }

export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/run/user/$(id -u)}"
export DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-unix:path=$XDG_RUNTIME_DIR/bus}"
[ -S "$XDG_RUNTIME_DIR/bus" ] || die "no user session bus at $XDG_RUNTIME_DIR/bus. Run this from a terminal in your own desktop login, not through su or sudo."

for id in Loopback Loopback_1; do
  grep -q "\[$id *\]" /proc/asound/cards ||
    die "ALSA card '$id' not found. Load snd-aloop first: sudo modprobe snd-aloop enable=1,1"
done

systemctl --user start pipewire.socket pipewire-pulse.socket pipewire pipewire-pulse wireplumber
for _ in $(seq 1 10); do pactl info >/dev/null 2>&1 && break; sleep 1; done
pactl info >/dev/null 2>&1 || die "pipewire-pulse did not come up"

mic="${MIC_SOURCE:-$(pactl list short sources | awk '$2 ~ /^alsa_input/ && $2 !~ /aloop/ {print $2; exit}')}"
[ -n "$mic" ] || die "no microphone source found. Set MIC_SOURCE to a node from: pactl list short sources"

sink="${CALL_SINK:-$(pactl get-default-sink)}"
case "$sink" in
  *aloop*)
    # The loopback card can end up as the default if it loads after login.
    sink="$(pactl list short sinks | awk '$2 ~ /^alsa_output|^bluez_output/ && $2 !~ /aloop/ {print $2; exit}')"
    [ -n "$sink" ] || die "default sink is a loopback card and no real output sink was found. Set CALL_SINK to your real output sink."
    pactl set-default-sink "$sink"
    ;;
esac
call="$sink.monitor"

echo "mic source : $mic"
echo "call source: $call"

units="$HOME/.config/systemd/user"
mkdir -p "$units" "$HOME/.config/wingman"
sed "s|^Environment=SOURCE=.*|Environment=SOURCE=$call|" "$repo/resources/wingman-pw-loopback.service" > "$units/wingman-pw-loopback.service"
sed "s|^Environment=SOURCE=.*|Environment=SOURCE=$mic|" "$repo/resources/wingman-pw-loopback-mic.service" > "$units/wingman-pw-loopback-mic.service"

systemctl --user daemon-reload
systemctl --user enable --now wingman-pw-loopback wingman-pw-loopback-mic
sleep 2
systemctl --user is-active wingman-pw-loopback wingman-pw-loopback-mic >/dev/null ||
  die "a mirror service is not running. See: journalctl --user -u wingman-pw-loopback -u wingman-pw-loopback-mic"

if [ -x "$repo/run.sh" ]; then
  echo "done. Start wingman with ./run.sh start (or ./run-gpu.sh start)."
else
  echo "done. Start wingman with: wingman start"
fi
