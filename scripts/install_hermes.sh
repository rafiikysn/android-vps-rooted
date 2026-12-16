#!/bin/bash
# Install Nous Research Hermes Agent inside the Debian chroot.
#
# Idempotent: run it again after an update and it only brings the checkout and the venv up to
# date. Everything lives under /opt/hermes so the app can find it by path and so removing the
# runtime is a single `rm -rf`.
set -uo pipefail

export DEBIAN_FRONTEND=noninteractive
export APT_LISTCHANGES_FRONTEND=none
export LC_ALL=C.UTF-8
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
export PIP_DISABLE_PIP_VERSION_CHECK=1

HERMES_DIR=/opt/hermes
VENV=$HERMES_DIR/venv
MARKER=$HERMES_DIR/.hermes_version
REPO=https://github.com/NousResearch/hermes-agent.git

log() { echo "== $*"; }

fail() { echo "!! $*" >&2; exit 1; }

log "python + build tooling"
apt-get update -qq || fail "apt-get update failed"
apt-get install -y --no-install-recommends \
  python3 python3-venv python3-pip git curl ca-certificates \
  build-essential pkg-config libssl-dev libffi-dev ripgrep ffmpeg \
  || fail "apt-get install failed"

command -v python3 >/dev/null || fail "python3 is missing after install"
log "python $(python3 -V 2>&1)"

mkdir -p "$HERMES_DIR"

log "source checkout"
if [ -d "$HERMES_DIR/.git" ]; then
  git -C "$HERMES_DIR" fetch --depth 1 origin main >/dev/null 2>&1 \
    && git -C "$HERMES_DIR" reset --hard origin/main >/dev/null 2>&1 \
    && log "checkout updated" || log "checkout update skipped; keeping the current tree"
elif [ -f "$HERMES_DIR/pyproject.toml" ]; then
  log "existing tree without git metadata; keeping it"
else
  rm -rf "$HERMES_DIR"
  mkdir -p "$HERMES_DIR"
  if ! git clone --depth 1 "$REPO" "$HERMES_DIR"; then
    log "git clone failed, trying the source tarball"
    if curl -fsSL https://codeload.github.com/NousResearch/hermes-agent/tar.gz/refs/heads/main -o /tmp/hermes.tar.gz; then
      tar -xzf /tmp/hermes.tar.gz -C "$HERMES_DIR" --strip-components=1 || fail "could not unpack Hermes"
      rm -f /tmp/hermes.tar.gz
    else
      log "source downloads unavailable; will install the PyPI package instead"
    fi
  fi
fi

log "virtualenv"
if [ ! -x "$VENV/bin/python" ]; then
  python3 -m venv "$VENV" || fail "could not create the venv (python3-venv missing?)"
fi
"$VENV/bin/python" -m pip install --upgrade pip setuptools wheel >/dev/null 2>&1 || true

log "python dependencies"
install_ok=0
if [ -f "$HERMES_DIR/pyproject.toml" ]; then
  if "$VENV/bin/pip" install "$HERMES_DIR" >/tmp/hermes-pip.log 2>&1; then
    install_ok=1
  else
    log "editable install failed; see the last lines below"
    tail -n 15 /tmp/hermes-pip.log || true
  fi
fi
if [ "$install_ok" = "0" ]; then
  log "falling back to the hermes-agent package from PyPI"
  "$VENV/bin/pip" install hermes-agent >/tmp/hermes-pip2.log 2>&1 \
    || { tail -n 20 /tmp/hermes-pip2.log || true; fail "pip install hermes-agent failed"; }
fi

log "verify"
VERSION=""
if [ -x "$VENV/bin/hermes" ]; then
  VERSION=$("$VENV/bin/hermes" --version 2>/dev/null | head -n1)
fi
if [ -z "$VERSION" ]; then
  VERSION=$("$VENV/bin/python" -c 'import importlib.metadata as m; print(m.version("hermes-agent"))' 2>/dev/null)
fi
[ -n "$VERSION" ] || fail "hermes did not report a version"
echo "$VERSION" >"$MARKER"
log "hermes $VERSION installed at $HERMES_DIR"

mkdir -p /root/.hermes /var/log/avps

CONF=/etc/vps/services.conf
if [ -f "$CONF" ]; then
  if grep -q '^hermes=' "$CONF"; then
    sed -i 's/^hermes=.*/hermes=1/' "$CONF"
  else
    echo 'hermes=1' >>"$CONF"
  fi
else
  mkdir -p /etc/vps
  printf 'hermes=1\n' >"$CONF"
fi

log "done"
