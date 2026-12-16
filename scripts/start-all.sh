#!/bin/bash
# AndroidVPS supervisor. Runs as the first process inside the chroot and owns the mount
# namespace created by `unshare -m` in the app / service.d script.
#
# It starts every service marked "=1" in /etc/vps/services.conf, records each pid in
# /etc/vps/run/<id>.pid, and then NEVER EXITS while the tree is up: if this script returns,
# the namespace dies and every mount is dropped, taking all services with it.
set -u

VPS=/etc/vps
CONF="$VPS/services.conf"
RUN="$VPS/run"
LOGDIR=/var/log/avps
mkdir -p "$RUN" "$LOGDIR"

# The chroot inherits Android's PATH from the su shell; reset it so npm/nvm-installed
# binaries (9router), pip consoles (hermes) and apt tools are all reachable.
for nodebin in /root/.nvm/versions/node/*/bin; do
  [ -d "$nodebin" ] && PATH="$nodebin:$PATH"
done
export PATH="/opt/hermes/venv/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:$PATH"
export HOME=/root

log() { echo "[$(date '+%Y-%m-%d %H:%M:%S')] $*"; }

service_running() {
  local id="$1" pid
  [ -f "$RUN/$id.pid" ] || return 1
  pid=$(cat "$RUN/$id.pid" 2>/dev/null)
  [ -n "$pid" ] && [ -d "/proc/$pid" ]
}

start_service() {
  local id="$1" def="$VPS/services.d/$1.sh" pid
  [ -f "$def" ] || return 0
  if service_running "$id"; then
    log "$id already running (pid $(cat "$RUN/$id.pid"))"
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
    # The service inherits this script's process group, so the app's group-kill reaches it.
    nohup /bin/sh -c "exec $SVC_COMMAND" >>"$LOGDIR/$id.log" 2>&1 &
    echo $! >"$RUN/$id.pid"
    log "started $id (pid $(cat "$RUN/$id.pid"))"
  )
}

stop_service() {
  local id="$1" pid
  [ -f "$RUN/$id.pid" ] || return 0
  pid=$(cat "$RUN/$id.pid" 2>/dev/null)
  if [ -n "$pid" ] && [ -d "/proc/$pid" ]; then
    kill -TERM "$pid" 2>/dev/null
    for _ in 1 2 3 4 5; do
      [ -d "/proc/$pid" ] || break
      sleep 1
    done
    [ -d "/proc/$pid" ] && kill -9 "$pid" 2>/dev/null
    log "stopped $id (pid $pid)"
  fi
  rm -f "$RUN/$id.pid"
}

shutdown_all() {
  trap - TERM INT EXIT
  log "supervisor shutting down"
  for f in "$RUN"/*.pid; do
    [ -f "$f" ] || continue
    id=${f##*/}
    stop_service "${id%.pid}"
  done
  rm -f "$RUN"/*.pid
  exit 0
}

trap shutdown_all TERM INT

# One-time prep that must happen before sshd or nginx can start.
mkdir -p /run/sshd /run/php /run/mysqld /var/log/nginx
if [ -x /usr/bin/ssh-keygen ] && ! ls /etc/ssh/ssh_host_*_key >/dev/null 2>&1; then
  ssh-keygen -A >/dev/null 2>&1 || true
fi

log "supervisor up (pid $$)"
if [ -f "$CONF" ]; then
  while IFS='=' read -r id value; do
    case "$id" in ''|'#'*) continue ;; esac
    [ "$value" = "1" ] && start_service "$id"
  done <"$CONF"
else
  log "no services.conf; nothing to start"
fi

# Keep the namespace (and therefore every mount) alive until the app kills this pid or the
# phone reboots. `wait` reaps exited children so no zombies accumulate.
while :; do
  wait -n 2>/dev/null
  sleep 5
done
