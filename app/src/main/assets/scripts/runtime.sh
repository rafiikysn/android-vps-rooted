#!/bin/sh
# AndroidVPS runtime manager. Runs inside the Debian chroot as real root.
# Usage: runtime.sh <kind> <install|uninstall|default> <version>
set -e

export DEBIAN_FRONTEND=noninteractive
export APT_LISTCHANGES_FRONTEND=none
export LC_ALL=C.UTF-8
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

KIND="$1"
ACTION="$2"
VER="$3"

mkdir -p /usr/sbin
cat > /usr/sbin/policy-rc.d <<'EOF'
#!/bin/sh
exit 101
EOF
chmod +x /usr/sbin/policy-rc.d

apt_prepare() {
  apt-get update
  apt-get install -y --no-install-recommends \
    sudo curl wget ca-certificates gnupg xz-utils tar unzip zip git procps nano less
}

composer_install() {
  local bin="/usr/bin/php$VER"
  [ -x "$bin" ] || bin="$(command -v php || true)"
  if [ -z "$bin" ] || [ ! -x "$bin" ]; then
    echo "Composer skipped: PHP binary not found"
    return 0
  fi
  if command -v composer >/dev/null 2>&1; then
    echo "Composer $(composer --version --no-ansi 2>/dev/null | head -n1)"
    return 0
  fi
  echo "== composer"
  local expected actual
  export COMPOSER_ALLOW_SUPERUSER=1
  expected="$(curl -fsSL https://composer.github.io/installer.sig)" || return 0
  "$bin" -r "copy('https://getcomposer.org/installer', '/tmp/composer-setup.php');" || return 0
  actual="$("$bin" -r "echo hash_file('sha384', '/tmp/composer-setup.php');")"
  if [ "$expected" != "$actual" ]; then
    rm -f /tmp/composer-setup.php
    echo "Composer skipped: installer checksum mismatch"
    return 0
  fi
  "$bin" /tmp/composer-setup.php --quiet --install-dir=/usr/local/bin --filename=composer
  rm -f /tmp/composer-setup.php
  unset COMPOSER_ALLOW_SUPERUSER
  echo "Composer $(composer --version --no-ansi 2>/dev/null | head -n1)"
}

case "$KIND" in
  php)
    if [ "$ACTION" = "install" ]; then
      apt_prepare
      if [ ! -s /usr/share/keyrings/sury-php.gpg ]; then
        curl -fsSL https://packages.sury.org/php/apt.gpg -o /usr/share/keyrings/sury-php.gpg
        echo "deb [signed-by=/usr/share/keyrings/sury-php.gpg] https://packages.sury.org/php/ bookworm main" \
          > /etc/apt/sources.list.d/sury-php.list
        apt-get update
      fi
      apt-get install -y --no-install-recommends \
        "php$VER-fpm" "php$VER-cli" "php$VER-sqlite3" "php$VER-mysql" "php$VER-pgsql" \
        "php$VER-curl" "php$VER-mbstring" "php$VER-xml" "php$VER-zip" "php$VER-gd" \
        "php$VER-intl" "php$VER-bcmath"
      mkdir -p /run/php
      POOL="/etc/php/$VER/fpm/pool.d/www.conf"
      if [ -f "$POOL" ]; then
        sed -i "s#^;*listen = .*#listen = /run/php/php$VER-fpm.sock#" "$POOL"
        sed -i 's#^;*listen.owner = .*#listen.owner = root#' "$POOL"
        sed -i 's#^;*listen.group = .*#listen.group = root#' "$POOL"
        sed -i 's#^;*listen.mode = .*#listen.mode = 0666#' "$POOL"
        sed -i 's#^user = .*#user = root#' "$POOL"
        sed -i 's#^group = .*#group = root#' "$POOL"
      fi
      composer_install
      echo "PHP $VER installed"
    elif [ "$ACTION" = "uninstall" ]; then
      apt-get purge -y "php$VER-fpm" "php$VER-cli" "php$VER-sqlite3" "php$VER-mysql" \
        "php$VER-pgsql" "php$VER-curl" "php$VER-mbstring" "php$VER-xml" "php$VER-zip" \
        "php$VER-gd" "php$VER-intl" "php$VER-bcmath" || true
      apt-get autoremove -y || true
      rm -f "/run/php/php$VER-fpm.sock"
      echo "PHP $VER removed"
    elif [ "$ACTION" = "default" ]; then
      ln -sfn "/run/php/php$VER-fpm.sock" /run/php/php-fpm.sock
      ln -sf "/usr/bin/php$VER" /usr/local/bin/php
      echo "default php -> $VER"
    fi
    ;;

  node)
    export NVM_DIR=/root/.nvm
    if [ ! -s "$NVM_DIR/nvm.sh" ]; then
      apt_prepare
      curl -fsSL https://raw.githubusercontent.com/nvm-sh/nvm/v0.40.1/install.sh | bash
    fi
    case "$ACTION" in
      install)
        bash -lc ". \"$NVM_DIR/nvm.sh\" && nvm install \"$VER\""
        if ! bash -lc ". \"$NVM_DIR/nvm.sh\" && command -v pm2 >/dev/null 2>&1"; then
          bash -lc ". \"$NVM_DIR/nvm.sh\" && nvm alias default \"$VER\" >/dev/null && npm install -g pm2"
        fi
        echo "Node $VER installed"
        ;;
      uninstall)
        bash -lc ". \"$NVM_DIR/nvm.sh\" && nvm uninstall \"$VER\"" || true
        echo "Node $VER removed"
        ;;
      default)
        bash -lc ". \"$NVM_DIR/nvm.sh\" && nvm alias default \"$VER\""
        echo "default node -> $VER"
        ;;
    esac
    ;;

  go)
    DEST="/root/.gvm/versions/go$VER"
    case "$ACTION" in
      install)
        apt_prepare
        mkdir -p /root/.gvm/versions
        curl -fL "https://go.dev/dl/go$VER.linux-arm64.tar.gz" -o /tmp/go.tar.gz
        rm -rf "$DEST"
        mkdir -p "$DEST"
        tar -xzf /tmp/go.tar.gz -C "$DEST" --strip-components=1
        rm -f /tmp/go.tar.gz
        ln -sfn "$DEST" /root/.gvm/current
        echo "Go $VER installed"
        ;;
      uninstall)
        rm -rf "$DEST"
        echo "Go $VER removed"
        ;;
      default)
        ln -sfn "$DEST" /root/.gvm/current
        ln -sf "$DEST/bin/go" /usr/local/bin/go
        ln -sf "$DEST/bin/gofmt" /usr/local/bin/gofmt
        echo "default go -> $VER"
        ;;
    esac
    ;;

  python)
    # Debian's own Python is what pip/venv users expect; uv is only used for extra versions.
    case "$ACTION" in
      install)
        apt_prepare
        apt-get install -y --no-install-recommends python3 python3-venv python3-pip python3-dev
        PY=$(python3 -c 'import platform; print(platform.python_version())' 2>/dev/null || true)
        [ -n "$PY" ] || PY="3"
        mkdir -p /root/.avps
        echo "$PY" > /root/.avps/python.version
        echo "Python $PY installed (venv + pip)"
        ;;
      uninstall)
        apt-get purge -y python3 python3-venv python3-pip python3-dev || true
        apt-get autoremove -y || true
        rm -f /root/.avps/python.version
        echo "Python 3 removed"
        ;;
      default)
        echo "Python 3 (system) is the default interpreter"
        ;;
    esac
    ;;

  caddy)
    case "$ACTION" in
      install)
        apt_prepare
        CADDY_VER="${VER:-2.10.0}"
        curl -fL "https://github.com/caddyserver/caddy/releases/download/v$CADDY_VER/caddy_${CADDY_VER}_linux_arm64.tar.gz" \
          -o /tmp/caddy.tar.gz
        tar -xzf /tmp/caddy.tar.gz -C /usr/local/bin caddy
        chmod +x /usr/local/bin/caddy
        rm -f /tmp/caddy.tar.gz
        mkdir -p /etc/caddy
        if [ ! -f /etc/caddy/Caddyfile ]; then
          cat > /etc/caddy/Caddyfile <<'EOF'
:8080 {
	root * /var/www/html
	encode gzip
	php_fastcgi unix//run/php/php-fpm.sock
	file_server
}
import /etc/caddy/conf.d/*.caddy
EOF
        fi
        echo "Caddy $CADDY_VER installed"
        ;;
      uninstall)
        rm -f /usr/local/bin/caddy
        echo "Caddy removed"
        ;;
    esac
    ;;

  mariadb)
    case "$ACTION" in
      install)
        apt_prepare
        apt-get install -y --no-install-recommends mariadb-server
        mkdir -p /run/mysqld /var/lib/mysql /etc/mysql/mariadb.conf.d
        if [ ! -d /var/lib/mysql/mysql ]; then
          mariadb-install-db --user=root --datadir=/var/lib/mysql --skip-test-db || true
        fi
        cat > /etc/mysql/mariadb.conf.d/99-androidvps.cnf <<'EOF'
[mysqld]
bind-address = 127.0.0.1
innodb_use_native_aio = 0
skip-name-resolve
EOF
        # proot reports uid 0 through getuid(), but the kernel's SO_PEERCRED still
        # reports the Android app uid, so Debian's unix_socket root login cannot work.
        # Create a local admin user and keep its credentials in a root-only defaults file.
        mkdir -p /root/.avps
        if [ ! -f /root/.avps/mariadb.cnf ]; then
          PASS=$(head -c 32 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 24)
          rm -f /run/mysqld/bootstrap.sock
          pkill -f 'mariadbd.*bootstrap.sock' 2>/dev/null || true
          /usr/sbin/mariadbd --user=root --datadir=/var/lib/mysql \
            --socket=/run/mysqld/bootstrap.sock --skip-networking --skip-grant-tables \
            --innodb-use-native-aio=0 >/tmp/mariadb-bootstrap.log 2>&1 &
          BOOT_PID=$!
          trap 'kill "$BOOT_PID" 2>/dev/null || true' EXIT
          for _ in $(seq 1 30); do
            [ -S /run/mysqld/bootstrap.sock ] && break
            sleep 1
          done
          /usr/bin/mariadb --no-defaults --socket=/run/mysqld/bootstrap.sock -uroot <<SQL
FLUSH PRIVILEGES;
DROP USER IF EXISTS 'avps'@'localhost';
CREATE USER 'avps'@'localhost' IDENTIFIED BY '$PASS';
GRANT ALL PRIVILEGES ON *.* TO 'avps'@'localhost' WITH GRANT OPTION;
FLUSH PRIVILEGES;
SQL
          /usr/bin/mariadb-admin --no-defaults --socket=/run/mysqld/bootstrap.sock -uroot shutdown || kill "$BOOT_PID" 2>/dev/null || true
          wait "$BOOT_PID" 2>/dev/null || true
          cat > /root/.avps/mariadb.cnf <<EOF
[client]
user=avps
password=$PASS
host=localhost
socket=/run/mysqld/mysqld.sock
EOF
          chmod 600 /root/.avps/mariadb.cnf
          echo "MariaDB local admin ready"
        fi
        echo "MariaDB installed"
        ;;
      uninstall)
        apt-get purge -y mariadb-server mariadb-server-core mariadb-client \
          mariadb-client-core mariadb-common galera-4 || true
        echo "MariaDB removed (data kept in /var/lib/mysql)"
        ;;
    esac
    ;;

  postgres)
    case "$ACTION" in
      install)
        apt_prepare
        apt-get install -y --no-install-recommends postgresql
        PG_VER="$(ls /usr/lib/postgresql | sort -V | tail -n1)"
        if [ -z "$PG_VER" ]; then
          echo "PostgreSQL install failed: no server binary found"
          exit 1
        fi
        DATA="/var/lib/postgresql/$PG_VER/main"
        mkdir -p /run/postgresql /var/log/postgresql /root/.avps
        chown postgres:postgres /run/postgresql /var/log/postgresql 2>/dev/null || true
        chmod 2775 /run/postgresql 2>/dev/null || true
        # Debian's pg_createcluster drops privileges with su, which makes initdb see
        # inconsistent ownership under proot. Run initdb directly as the postgres user.
        FRESH=0
        if [ ! -s "$DATA/PG_VERSION" ]; then
          FRESH=1
          rm -rf "$DATA"
          mkdir -p "$DATA"
          chown postgres:postgres "$DATA"
          if ! setpriv --reuid=postgres --regid=postgres --init-groups \
            "/usr/lib/postgresql/$PG_VER/bin/initdb" -D "$DATA" \
            --auth-local=trust --auth-host=scram-sha-256 \
            --encoding=UTF8 --locale=C.UTF-8 >/tmp/postgres-initdb.log 2>&1; then
            tail -n 20 /tmp/postgres-initdb.log
            echo "PostgreSQL initdb failed"
            exit 1
          fi
        fi
        # A new cluster needs a new admin role, even if an old credentials file survived.
        if [ "$FRESH" = "1" ]; then
          rm -f /root/.avps/postgres.cnf /root/.pgpass
        fi
        if ! grep -q "^listen_addresses = '127.0.0.1'" "$DATA/postgresql.conf" 2>/dev/null; then
          cat >> "$DATA/postgresql.conf" <<'EOF'
listen_addresses = '127.0.0.1'
port = 5432
unix_socket_directories = '/var/run/postgresql'
shared_buffers = 64MB
max_connections = 50
EOF
        fi
        if [ ! -f /root/.avps/postgres.cnf ]; then
          # Start once over the Unix socket, create the admin role, then stop. The app
          # supervises the server from Services onwards.
          setpriv --reuid=postgres --regid=postgres --init-groups \
            "/usr/lib/postgresql/$PG_VER/bin/pg_ctl" -D "$DATA" \
            -l /var/log/postgresql/bootstrap.log -w start
          PASS="$(head -c 32 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 24)"
          if ! setpriv --reuid=postgres --regid=postgres --init-groups \
            psql -h /var/run/postgresql -U postgres -d postgres -v ON_ERROR_STOP=1 \
            -c "CREATE ROLE avps LOGIN SUPERUSER PASSWORD '$PASS';"; then
            setpriv --reuid=postgres --regid=postgres --init-groups \
              "/usr/lib/postgresql/$PG_VER/bin/pg_ctl" -D "$DATA" -m fast -w stop || true
            echo "Could not create the PostgreSQL admin user"
            exit 1
          fi
          cat > /root/.avps/postgres.cnf <<EOF
[client]
host=127.0.0.1
port=5432
user=avps
password=$PASS
EOF
          chmod 600 /root/.avps/postgres.cnf
          setpriv --reuid=postgres --regid=postgres --init-groups \
            "/usr/lib/postgresql/$PG_VER/bin/pg_ctl" -D "$DATA" -m fast -w stop
          echo "PostgreSQL local admin ready (avps)"
        fi
        if [ -f /root/.avps/postgres.cnf ] && [ ! -f /root/.pgpass ]; then
          PASS="$(sed -n 's/^password=//p' /root/.avps/postgres.cnf)"
          if [ -n "$PASS" ]; then
            printf '127.0.0.1:5432:*:avps:%s\n' "$PASS" > /root/.pgpass
            chmod 600 /root/.pgpass
          fi
        fi
        echo "PostgreSQL installed"
        ;;
      uninstall)
        PG_VER="$(ls /usr/lib/postgresql 2>/dev/null | sort -V | tail -n1 || true)"
        if [ -n "$PG_VER" ]; then
          apt-get purge -y postgresql postgresql-common "postgresql-$PG_VER" || true
        else
          apt-get purge -y postgresql postgresql-common || true
        fi
        echo "PostgreSQL removed (data kept in /var/lib/postgresql)"
        ;;
    esac
    ;;

  ssh)
    case "$ACTION" in
      install)
        apt_prepare
        apt-get install -y --no-install-recommends openssh-server
        mkdir -p /run/sshd /root/.ssh
        chmod 700 /root/.ssh
        ssh-keygen -A
        echo "OpenSSH installed"
        ;;
      uninstall)
        apt-get purge -y openssh-server || true
        apt-get autoremove -y || true
        echo "OpenSSH removed"
        ;;
    esac
    ;;

  supervisor)
    case "$ACTION" in
      install)
        apt_prepare
        apt-get install -y --no-install-recommends supervisor
        mkdir -p /etc/supervisor/conf.d /var/log/supervisor
        cat > /etc/supervisor/supervisord.conf <<'EOF'
[unix_http_server]
file=/run/supervisor.sock
chmod=0700

[supervisord]
logfile=/var/log/supervisor/supervisord.log
pidfile=/run/supervisord.pid
nodaemon=false

[rpcinterface:supervisor]
supervisor.rpcinterface_factory = supervisor.rpcinterface:make_main_rpcinterface

[supervisorctl]
serverurl=unix:///run/supervisor.sock

[include]
files = /etc/supervisor/conf.d/*.conf
EOF
        echo "Supervisor installed"
        ;;
      uninstall)
        apt-get purge -y supervisor || true
        apt-get autoremove -y || true
        echo "Supervisor removed"
        ;;
    esac
    ;;

  *)
    echo "Unknown runtime: $KIND" >&2
    exit 2
    ;;
esac
