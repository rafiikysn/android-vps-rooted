#!/bin/bash
# Install 9Router (local AI router, Node.js) inside the Debian chroot.
#
# Idempotent. Node.js is taken from nvm when it exists, otherwise from Debian's packages, and
# the npm global prefix is probed afterwards so the binary is found even when npm installed it
# under nvm. Routing config and provider keys stay in /opt/9router/data + /root so a restart or
# a reboot never loses them.
set -uo pipefail

export DEBIAN_FRONTEND=noninteractive
export APT_LISTCHANGES_FRONTEND=none
export LC_ALL=C.UTF-8
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

NINE_DIR=/opt/9router
DATA_DIR=$NINE_DIR/data
MARKER=$NINE_DIR/.9router_version
PORT=20128

log() { echo "== $*"; }
fail() { echo "!! $*" >&2; exit 1; }

# nvm installs live outside the default PATH; a chroot script starts with a clean environment.
NVM_BIN=""
for dir in /root/.nvm/versions/node/*/bin; do
  [ -x "$dir/node" ] || continue
  NVM_BIN="$dir"
done
[ -n "$NVM_BIN" ] && export PATH="$NVM_BIN:$PATH"

mkdir -p "$NINE_DIR" "$DATA_DIR" /var/log/avps

log "node + npm"
if ! command -v node >/dev/null 2>&1 || ! command -v npm >/dev/null 2>&1; then
  apt-get update -qq || fail "apt-get update failed"
  apt-get install -y --no-install-recommends nodejs npm ca-certificates curl git \
    || fail "could not install Node.js"
fi
NODE_BIN=$(command -v node || true)
NPM_BIN=$(command -v npm || true)
[ -n "$NODE_BIN" ] || fail "node is still missing after install"
[ -n "$NPM_BIN" ] || fail "npm is still missing after install"
log "node $("$NODE_BIN" -v 2>/dev/null) · npm $("$NPM_BIN" -v 2>/dev/null)"

# Port clash check: the other services use 8080/3000/3306/5432/2222/8642.
if (exec 3<>/dev/tcp/127.0.0.1/$PORT) 2>/dev/null; then
  exec 3>&- 2>/dev/null || true
  log "warning: port $PORT is already in use by another process"
fi

GLOBAL_BIN=$("$NPM_BIN" prefix -g 2>/dev/null)"/bin"
log "npm global prefix: $GLOBAL_BIN"

if [ -x "$GLOBAL_BIN/9router" ]; then
  log "9router already installed; refreshing to the latest version"
fi
"$NPM_BIN" install -g 9router@latest >>/tmp/9router-install.log 2>&1 \
  || "$NPM_BIN" install -g 9router >>/tmp/9router-install.log 2>&1 \
  || { tail -n 20 /tmp/9router-install.log || true; fail "npm install -g 9router failed"; }

ROUTER_BIN=""
for candidate in "$GLOBAL_BIN/9router" /usr/local/bin/9router /usr/bin/9router "$NVM_BIN/9router"; do
  [ -n "$candidate" ] && [ -x "$candidate" ] && ROUTER_BIN="$candidate" && break
done
[ -n "$ROUTER_BIN" ] || fail "9router binary not found after install"

VERSION=$("$ROUTER_BIN" --version 2>/dev/null | head -n1 | tr -d '[:space:]')
if [ -z "$VERSION" ]; then
  VERSION=$("$NPM_BIN" list -g 9router --depth=0 2>/dev/null | sed -n 's/.*9router@\([0-9.]*\).*/\1/p' | head -n1)
fi
[ -n "$VERSION" ] || VERSION="unknown"
echo "$VERSION" >"$MARKER"
log "9router $VERSION installed at $ROUTER_BIN"

# Persist state inside the rootfs and make it reachable from the LAN.
mkdir -p "$DATA_DIR" /root/.9router
cat >"$NINE_DIR/env" <<EOF
# Sourced by /etc/vps/services.d/9router.sh. 9Router listens on all interfaces so the phone,
# the chroot and other devices on the same Wi-Fi can all reach it.
PORT=$PORT
HOST=0.0.0.0
HOME=/root
NINEROUTER_DATA_DIR=$DATA_DIR
EOF
log "data directory: $DATA_DIR (persisted inside the rootfs)"

CONF=/etc/vps/services.conf
if [ -f "$CONF" ]; then
  if grep -q '^9router=' "$CONF"; then
    sed -i 's/^9router=.*/9router=1/' "$CONF"
  else
    echo '9router=1' >>"$CONF"
  fi
else
  mkdir -p /etc/vps
  printf '9router=1\n' >"$CONF"
fi

log "endpoint: http://127.0.0.1:$PORT and http://<phone-ip>:$PORT"
log "done"
