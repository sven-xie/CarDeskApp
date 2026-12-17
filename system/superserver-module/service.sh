#!/system/bin/sh
# CarDesk MySuperServer Magisk / KernelSU 模块开机脚本。
#
# 目标：superserver 作为 root 常驻服务内置在 Magisk 模块里，与 CarDesk APP
# 完全解耦。APP 可以随时卸载 / 重装，服务端进程和 Binder 通道都不受影响。
#
# 本脚本只做部署与启动，不参与业务：
#   1. 把模块自带的 superserver.jar / run_superserver.sh / watchdog.sh
#      同步到 /data/adb/mycardesk（稳定路径，模块被禁用 / 移除后仍保留）；
#   2. 生成 config.sh，APP_UID 固定为 0，由服务端按包名动态解析当前 UID，
#      避免 APP 重装后 UID 变化导致 Binder 不再下发；
#   3. 写入 /data/adb/service.d 开机脚本并启动 watchdog；
#   4. 写入模块标记文件，APP 检测到后不再用自己的 raw jar 覆盖模块服务端。
#
# 稳定路径和 service.d 脚本都在模块目录之外，因此从 Magisk 里禁用 / 删除
# 本模块后，已部署的服务端仍会在下次开机由 service.d 拉起；要彻底移除需要
# 手动删除 /data/adb/mycardesk 和 /data/adb/service.d/cardesk-superserver.sh。

MODDIR=${MODDIR:-${0%/*}}
DIR=/data/adb/mycardesk
MARKER=/data/local/tmp/mycardesk_superserver_module
BOOT_SCRIPT=/data/adb/service.d/cardesk-superserver.sh

mkdir -p "$DIR" 2>/dev/null
chmod 700 "$DIR" 2>/dev/null

copy_if_changed() {
    SRC="$1"
    DST="$2"
    MODE="$3"
    [ -f "$SRC" ] || return 1
    SRC_HASH=$(sha256sum "$SRC" 2>/dev/null | awk '{print $1}')
    DST_HASH=$(sha256sum "$DST" 2>/dev/null | awk '{print $1}')
    if [ ! -f "$DST" ] || [ -z "$SRC_HASH" ] || [ "$SRC_HASH" != "$DST_HASH" ]; then
        cp -f "$SRC" "$DST" || return 1
        chmod "$MODE" "$DST" 2>/dev/null
    fi
    return 0
}

copy_if_changed "$MODDIR/superserver.jar" "$DIR/superserver.jar" 644
copy_if_changed "$MODDIR/run_superserver.sh" "$DIR/run_superserver.sh" 755
copy_if_changed "$MODDIR/watchdog.sh" "$DIR/watchdog.sh" 755

# ---------------------------------------------------------------------------
# config.sh
# ---------------------------------------------------------------------------
if [ ! -f "$DIR/config.sh" ]; then
    cat > "$DIR/config.sh" <<'MYCARDESK_CONFIG'
PKG=com.sven.cardesk
TOKEN=com.sven.cardesk.superserver.binder.v1
USER_ID=0
APP_UID=0
LOG_DIR=/storage/emulated/0/Android/media/com.sven.cardesk/log
MYCARDESK_CONFIG
    chmod 600 "$DIR/config.sh" 2>/dev/null
else
    # 模块模式始终让服务端按包名解析 APP 当前 UID。APP 卸载重装后 UID 可能
    # 变化，旧的 APP_UID 会让 RemoteBinderSender 认不出新进程。
    if grep -q '^APP_UID=' "$DIR/config.sh" 2>/dev/null; then
        sed 's/^APP_UID=.*/APP_UID=0/' "$DIR/config.sh" > "$DIR/config.sh.tmp" 2>/dev/null \
            && mv -f "$DIR/config.sh.tmp" "$DIR/config.sh"
    else
        echo 'APP_UID=0' >> "$DIR/config.sh"
    fi
    NEW_LOG_DIR=/storage/emulated/0/Android/media/com.sven.cardesk/log
    if grep -q '^LOG_DIR=' "$DIR/config.sh" 2>/dev/null; then
        sed "s|^LOG_DIR=.*|LOG_DIR=$NEW_LOG_DIR|" "$DIR/config.sh" > "$DIR/config.sh.tmp" 2>/dev/null \
            && mv -f "$DIR/config.sh.tmp" "$DIR/config.sh"
    else
        echo "LOG_DIR=$NEW_LOG_DIR" >> "$DIR/config.sh"
    fi
    chmod 600 "$DIR/config.sh" 2>/dev/null
fi

# ---------------------------------------------------------------------------
# 让 APP 知道服务端由模块托管，不要再用 raw jar 覆盖 / 重启。
# /data/local/tmp 对普通 APP 可读，且不随 APP 卸载删除。
# ---------------------------------------------------------------------------
mkdir -p "$(dirname "$MARKER")" 2>/dev/null
printf 'module=cardesk_superserver\n' > "$MARKER"
chmod 644 "$MARKER" 2>/dev/null

# ---------------------------------------------------------------------------
# 模块目录之外的开机脚本：即使模块被禁用 / 移除，稳定路径里的服务端仍会
# 在下次开机由 Magisk 的 service.d 拉起。
# ---------------------------------------------------------------------------
mkdir -p /data/adb/service.d 2>/dev/null
cat > "$BOOT_SCRIPT" <<'MYCARDESK_BOOT'
#!/system/bin/sh
DIR=/data/adb/mycardesk
[ -x "$DIR/watchdog.sh" ] || exit 0
setsid /system/bin/sh "$DIR/watchdog.sh" >> "$DIR/watchdog.log" 2>&1 < /dev/null &
MYCARDESK_BOOT
chmod 755 "$BOOT_SCRIPT" 2>/dev/null

# ---------------------------------------------------------------------------
# 立即启动看护进程（run_superserver.sh 会等待 sys.boot_completed）。
# ---------------------------------------------------------------------------
if [ -x "$DIR/watchdog.sh" ]; then
    setsid /system/bin/sh "$DIR/watchdog.sh" >> "$DIR/watchdog.log" 2>&1 < /dev/null &
fi
