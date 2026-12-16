#!/bin/bash
# Start, stop, restart or inspect one supervised service inside the chroot.
# Usage: ctl.sh <start|stop|restart|status|list> <id>
set -u

VPS=/etc/vps
RUN="$VPS/run"
LOGDIR=/var/log/avps
mkdir -p "$RUN" "$LOGDIR"

for nodebin in /root/.nvm/versions/node/*/bin; do
  [ -d "$nodebin" ] && PATH="$nodebin:$PATH"
done
export PATH="/opt/hermes/venv/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:$PATH"
export HOME=/root

action="${1:-status}"
id="${2:-}"

service_running() {
  local pid
  [ -f "$RUN/$1.pid" ] || return 1
  pid=$(cat "$RUN/$1.pid" 2>/dev/null)
  [ -n "$pid" ] && [ -d "/proc/$pid" ]
}

start_service() {
  local id="$1" def="$VPS/services.d/$1.sh"
  if [ ! -f "$def" ]; then
    echo "$id: no definition in $VPS/services.d" >&2
    return 1
  fi
  if service_running "$id"; then
    echo "$id already running (pid $(cat "$RUN/$id.pid"))"
    return 0
  fi
  (
    # shellcheck disable=SC1090
    . "$def"
    cd "$SVC_WORKDIR" 2>/dev/null || cd /
    if [ -n "${SVC_ENV:-}" ]; then
      # shellcheck disable=SC2086
      export $SVC_ENV
    fi
    nohup /bin/sh -c "exec $SVC_COMMAND" >>"$LOGDIR/$id.log" 2>&1 &
    echo $! >"$RUN/$id.pid"
    echo "$id started (pid $(cat "$RUN/$id.pid"))"
  )
}

stop_service() {
  local id="$1" pid
  if [ ! -f "$RUN/$id.pid" ]; then
    echo "$id is not running"
    rm -f "$RUN/$id.pid"
    return 0
  fi
  pid=$(cat "$RUN/$id.pid" 2>/dev/null)
  if [ -n "$pid" ] && [ -d "/proc/$pid" ]; then
    kill -TERM "$pid" 2>/dev/null
    for _ in 1 2 3 4 5; do
      [ -d "/proc/$pid" ] || break
      sleep 1
    done
    [ -d "/proc/$pid" ] && kill -9 "$pid" 2>/dev/null
    echo "$id stopped (pid $pid)"
  else
    echo "$id was not running (stale pid file)"
  fi
  rm -f "$RUN/$id.pid"
}

case "$action" in
  start)
    [ -n "$id" ] || { echo "usage: ctl.sh start <id>" >&2; exit 2; }
    start_service "$id"
    ;;
  stop)
    [ -n "$id" ] || { echo "usage: ctl.sh stop <id>" >&2; exit 2; }
    stop_service "$id"
    ;;
  restart)
    [ -n "$id" ] || { echo "usage: ctl.sh restart <id>" >&2; exit 2; }
    stop_service "$id"
    sleep 1
    start_service "$id"
    ;;
  status)
    if [ -z "$id" ]; then
      for def in "$VPS"/services.d/*.sh; do
        [ -f "$def" ] || continue
        name=${def##*/}
        name=${name%.sh}
        if service_running "$name"; then
          echo "$name running pid=$(cat "$RUN/$name.pid")"
        else
          echo "$name stopped"
        fi
      done
    elif service_running "$id"; then
      echo "$id running pid=$(cat "$RUN/$id.pid")"
    else
      echo "$id stopped"
      exit 1
    fi
    ;;
  list)
    ls -1 "$VPS/services.d" 2>/dev/null | sed 's/\.sh$//'
    ;;
  *)
    echo "usage: ctl.sh <start|stop|restart|status|list> [id]" >&2
    exit 2
    ;;
esac
