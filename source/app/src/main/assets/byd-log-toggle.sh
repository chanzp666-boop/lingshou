#!/system/bin/sh
TAGS="BYDAutoYunDevice BYDAutoSensorDevice BYDAutoPM2p5Device BYDAutoStatisticDevice BYDAutoBodyworkDevice BYDAutoSettingDevice BYDAutoChargingDevice BMMCamProp CHIMEMCPY"
LOG=/data/local/tmp/byd-log-toggle.log

log() {
  echo "$(date '+%m-%d %H:%M:%S') $*" >> "$LOG"
  [ -f "$LOG" ] && [ "$(wc -c < "$LOG" | tr -d ' ')" -gt 65536 ] && \
    tail -n 200 "$LOG" > "$LOG.tmp" && mv "$LOG.tmp" "$LOG"
}

off() {
  for t in $TAGS; do setprop log.tag.$t S; setprop persist.log.tag.$t S; done
  log "off"; echo state=off
}

on() {
  for t in $TAGS; do setprop log.tag.$t ""; setprop persist.log.tag.$t ""; done
  log "on"; echo state=on
}

status() {
  all_off=1
  all_on=1
  all_persist=1
  for t in $TAGS; do
    r=$(getprop log.tag.$t)
    p=$(getprop persist.log.tag.$t)
    [ "$r" = "S" ] && [ "$p" = "S" ] || all_off=0
    [ -z "$r" ] && [ -z "$p" ] || all_on=0
    [ "$p" = "S" ] || all_persist=0
  done
  if [ "$all_off" = "1" ]; then
    echo state=off
  elif [ "$all_on" = "1" ]; then
    echo state=on
  elif [ "$all_persist" = "1" ]; then
    echo state=pending
  else
    echo state=mixed
  fi
}

case "$1" in
  off|on|status) $1 ;;
  *) echo "usage: $0 status|off|on" ;;
esac
