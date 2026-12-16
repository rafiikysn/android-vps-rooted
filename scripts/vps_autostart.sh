#!/system/bin/sh
# AndroidVPS boot hook. Installed by the app as /data/adb/service.d/vps_autostart.sh
# (root of service.d — subfolders are not executed).
#
# __ROOTFS__ is replaced with the active rootfs path from the app's rootfs_config.json, so a
# tree in /data/local/ubuntu or a proot-distro path boots just as well as /data/local/debian.
#
# Boot order matters: at this point /data may still be encrypted (FBE), so wait for the tree
# to appear, and never start a second supervisor if the app (or a previous run) is alive.

ROOTFS=__ROOTFS__
VPSETC=$ROOTFS/etc/vps

[ -f "$VPSETC/autostart.enabled" ] || exit 0

i=0
while [ ! -f "$ROOTFS/etc/os-release" ] && [ "$i" -lt 150 ]; do
  sleep 2
  i=$((i + 1))
done
[ -f "$ROOTFS/etc/os-release" ] || exit 0

if [ -f "$VPSETC/chroot.pid" ]; then
  PID=$(cat "$VPSETC/chroot.pid" 2>/dev/null)
  [ -n "$PID" ] && [ -d "/proc/$PID" ] && exit 0
fi

mkdir -p "$VPSETC/run" "$ROOTFS/run/sshd" "$ROOTFS/proc" "$ROOTFS/sys" "$ROOTFS/dev/pts"

nohup setsid /system/bin/sh -c "
  mount --make-rprivate / 2>/dev/null || true
  mount -t proc proc $ROOTFS/proc 2>/dev/null || true
  mount -t sysfs sysfs $ROOTFS/sys 2>/dev/null || true
  mount --bind /dev $ROOTFS/dev 2>/dev/null || true
  mount --bind /dev/pts $ROOTFS/dev/pts 2>/dev/null || true
  mount --bind /proc/self/fd $ROOTFS/dev/fd 2>/dev/null || true
  mkdir -p $ROOTFS/run/sshd
  [ -d "__SHARED__" ] && { mkdir -p $ROOTFS/mnt/shared; mount --bind "__SHARED__" $ROOTFS/mnt/shared 2>/dev/null; }
  [ -d "__PROJECTS__" ] && { mkdir -p $ROOTFS/mnt/projects; mount --bind "__PROJECTS__" $ROOTFS/mnt/projects 2>/dev/null; }
  printf 'nameserver 1.1.1.1\nnameserver 8.8.8.8\n' > $ROOTFS/etc/resolv.conf
  echo \$\$ > $VPSETC/chroot.pid
  exec chroot $ROOTFS /bin/bash -c '/etc/vps/start-all.sh'
" >"$VPSETC/boot.log" 2>&1 </dev/null &
