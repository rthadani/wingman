#!/usr/bin/env bash
set -uo pipefail
cd "$(dirname "$0")"

CMD="${1:-start}"

export PORT="${PORT:-7777}"
export CAPTURE_PORT="${CAPTURE_PORT:-7778}"
export CAPTURE_URL="http://localhost:$CAPTURE_PORT"
# Per-user location so two users on one machine do not collide in /tmp.
LOG_DIR="${WINGMAN_LOG_DIR:-${XDG_RUNTIME_DIR:-/tmp}}"

port_pid() {
  ss -ltnp 2>/dev/null | grep ":$1 " | grep -oP 'pid=\K[0-9]+' | head -1
}

# ALSA card numbers change across reboots, so resolve snd-aloop cards by id.
card_index() {
  sed -n "s/^ *\([0-9]\+\) \[$1 *\].*/\1/p" /proc/asound/cards | head -1
}

stop_all() {
  for port in "$PORT" "$CAPTURE_PORT"; do
    pid=$(port_pid "$port" || true)
    [ -n "${pid:-}" ] && kill "$pid" 2>/dev/null || true
  done
  systemctl --user stop wingman-pw-loopback wingman-pw-loopback-mic 2>/dev/null || true
  echo "stopped"
}

case "$CMD" in
  stop)
    stop_all
    exit 0
    ;;
  start) ;;
  *)
    echo "usage: $0 [start|stop]" >&2
    exit 2
    ;;
esac

# ----- configuration (override by exporting before running) -----
# WHISPER_MODEL_FILE overrides the model; WHISPER_MODEL is ignored on purpose.
export WHISPER_MODEL="${WHISPER_MODEL_FILE:-$PWD/models/ggml-medium.en.bin}"
echo "whisper model: $WHISPER_MODEL"
export PI_PROVIDER="${PI_PROVIDER:-failover}"
export PI_MODEL="${PI_MODEL:-MiniMax-M3.1-Flash}"
if [ -z "${CAPTURE_DEVICES:-}" ]; then
  call_card=$(card_index Loopback)
  mic_card=$(card_index Loopback_1)
  if [ -n "$call_card" ] && [ -n "$mic_card" ]; then
    CAPTURE_DEVICES="plughw:$mic_card,0=candidate,plughw:$call_card,0=interviewer"
  else
    echo "warning: snd-aloop cards not found, capturing the default mic only" >&2
    CAPTURE_DEVICES="default=candidate"
  fi
fi
export CAPTURE_DEVICES
echo "capture devices: $CAPTURE_DEVICES"
export SILENCE_THRESHOLD_DB="${SILENCE_THRESHOLD_DB:--38}"
export MIN_AUDIO_DBFS="${MIN_AUDIO_DBFS:--38}"
# export DISABLE_AI=true  # uncomment to capture/transcribe without spending any tokens

if [ ! -f "$WHISPER_MODEL" ]; then
  echo "warning: whisper model not found at $WHISPER_MODEL (speech will not transcribe)" >&2
fi

# ----- audio mirrors (systemd user services) -----
systemctl --user start wingman-pw-loopback wingman-pw-loopback-mic 2>/dev/null || \
  echo "warning: audio mirrors unavailable (run scripts/setup-user.sh once); no audio will be captured" >&2

# ----- restart app processes -----
for port in "$PORT" "$CAPTURE_PORT"; do
  pid=$(port_pid "$port" || true)
  [ -n "${pid:-}" ] && kill "$pid" 2>/dev/null || true
done
sleep 2

# A port still taken now belongs to another user's wingman.
for port in "$PORT" "$CAPTURE_PORT"; do
  if ss -ltn 2>/dev/null | grep -q ":$port "; then
    echo "error: port $port is in use by another process. Set PORT and CAPTURE_PORT to free ports." >&2
    exit 1
  fi
done

# Resolve dependencies once up front. Two clj processes starting together race
# on the first-run copy of ~/.clojure/deps.edn.
clj -P -M:capture && clj -P -M:run || { echo "error: dependency resolution failed" >&2; exit 1; }

nohup clj -M:capture > "$LOG_DIR/wingman-capture.log" 2>&1 &
nohup clj -M:run     > "$LOG_DIR/wingman-frontend.log" 2>&1 &

for _ in $(seq 1 30); do
  sleep 2
  up=$(ss -ltn 2>/dev/null | grep -cE ":$PORT |:$CAPTURE_PORT " || true)
  [ "$up" = "2" ] && break
done

echo "frontend : $(curl -s -o /dev/null -w '%{http_code}' "http://localhost:$PORT/" 2>/dev/null || echo down)"
echo "capture  : $(curl -s "http://localhost:$CAPTURE_PORT/status" 2>/dev/null || echo down)"
echo
echo "open http://localhost:$PORT then click + New and start talking"
echo "logs: $LOG_DIR/wingman-frontend.log  $LOG_DIR/wingman-capture.log"
echo "stop: $0 stop"
