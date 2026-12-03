#!/system/bin/sh
# MyCarDesk MySuperServer root supervisor.
#
# 该脚本由 APP 或 Magisk/KernelSU 的 service.sh / watchdog.sh 以 root 身份启动。
# 它做三件事：
#   1. 保证 MySuperServer 以 root(uid=0) 的 app_process 常驻；
#   2. app_process 退出后自动重新拉起（开机后固定一直运行）；
#   3. 用一个原子锁目录保证同一时间只有一个 supervisor，避免 APP、
#      开机脚本、watchdog 重复拉起导致多个 MySuperServer 抢 Binder。
#
# 业务 APP 不需要 ADB，也不需要 app_process 的启动参数：
# 服务端通过 ContentProvider 把 Binder 回传给 APP，并监听 APP 进程生命周期，
# 在 APP 进程创建 / 回到前台时重新发送，不做周期性轮询。
#
# 配置由 APP 写入 /data/adb/mycardesk/config.sh；模块单独安装时也会生成。

DIR=/data/adb/mycardesk
CONFIG="$DIR/config.sh"
JAR="$DIR/superserver.jar"
PIDFILE="$DIR/supervisor.pid"
LOCKFILE="$DIR/supervisor.lock"
WATCHDOG="$DIR/watchdog.sh"
LOGFILE="$DIR/supervisor.log"

PKG=com.sven.cardesk
TOKEN=com.sven.cardesk.superserver.binder.v1
USER_ID=0
APP_UID=0
LOG_DIR=/storage/emulated/0/Android/data/com.sven.cardesk/files/log

if [ -f "$CONFIG" ]; then
    . "$CONFIG"
fi

if [ ! -f "$JAR" ]; then
    echo "[$(date)] missing $JAR, supervisor exit" >> "$LOGFILE"
    exit 1
fi

mkdir -p "$DIR" 2>/dev/null

# 这个脚本和它拉起的 app_process 都是 root 常驻进程，尽量不让 LMK 在
# 低内存时优先回收；子进程会继承该值。
echo -1000 > /proc/self/oom_score_adj 2>/dev/null

# ---------------------------------------------------------------------------
# 单实例锁。
#
# 旧版本只用 pidfile，supervisor 退出时会误删别人的 pidfile，现场会残留
# 多个 run_superserver.sh / MySuperServer。这里用“临时文件 + ln”原子创建
# 锁文件：锁文件内容在 link 之前就写好，不会出现“锁已创建但 pid 为空”
# 的窗口；同时避免遍历 /proc（进程多时太慢，反而会诱发重复拉起）。
# ---------------------------------------------------------------------------
acquire_lock() {
    TMP="$DIR/.supervisor.lock.$$"
    echo $$ > "$TMP" 2>/dev/null || return 1
    if ln "$TMP" "$LOCKFILE" 2>/dev/null; then
        rm -f "$TMP" 2>/dev/null
        return 0
    fi
    rm -f "$TMP" 2>/dev/null

    OLD_PID=$(cat "$LOCKFILE" 2>/dev/null)
    if [ -n "$OLD_PID" ] && kill -0 "$OLD_PID" 2>/dev/null; then
        if [ -r "/proc/$OLD_PID/cmdline" ] && \
            tr '\0' ' ' < "/proc/$OLD_PID/cmdline" | grep -q "run_superserver.sh"; then
            return 1
        fi
    fi

    # 锁文件残留但进程已经不存在：清理后重试一次。
    rm -f "$LOCKFILE" 2>/dev/null
    TMP="$DIR/.supervisor.lock.$$"
    echo $$ > "$TMP" 2>/dev/null || return 1
    if ln "$TMP" "$LOCKFILE" 2>/dev/null; then
        rm -f "$TMP" 2>/dev/null
        return 0
    fi
    rm -f "$TMP" 2>/dev/null
    return 1
}

if ! acquire_lock; then
    exit 0
fi

echo $$ > "$PIDFILE"

cleanup() {
    # 只删除仍属于当前进程的锁 / pid 文件，避免退出时误删新 supervisor 的。
    if [ "$(cat "$LOCKFILE" 2>/dev/null)" = "$$" ]; then
        rm -f "$LOCKFILE" 2>/dev/null
    fi
    if [ "$(cat "$PIDFILE" 2>/dev/null)" = "$$" ]; then
        rm -f "$PIDFILE" 2>/dev/null
    fi
}
trap cleanup EXIT
trap 'cleanup; exit 0' INT TERM HUP

# 开机阶段 system_server / DisplayManagerService 可能尚未就绪。
# APP 主动拉起时设置 SKIP_BOOT_WAIT=1，避免无谓等待。
if [ "${SKIP_BOOT_WAIT:-0}" != "1" ]; then
    while [ "$(getprop sys.boot_completed)" != "1" ]; do
        sleep 2
    done
    sleep 2
fi

# APP 被卸载后外部文件目录可能不存在；服务端自己重建，保证日志可写。
mkdir -p "$LOG_DIR" 2>/dev/null

if [ -f "$LOGFILE" ]; then
    LOG_SIZE=$(wc -c < "$LOGFILE" 2>/dev/null)
    if [ -n "$LOG_SIZE" ] && [ "$LOG_SIZE" -gt 1048576 ]; then
        mv -f "$LOGFILE" "$LOGFILE.1"
    fi
fi

echo "[$(date)] supervisor started, uid=$(id -u), jar=$JAR" >> "$LOGFILE"

while true; do
    # 与 watchdog 互相看护：watchdog 负责拉起 supervisor，supervisor 也
    # 顺手检查 watchdog 是否还在；任意一方被回收，另一方都会把它拉回来。
    if [ -x "$WATCHDOG" ]; then
        W_PID=$(cat "$DIR/watchdog.lock" 2>/dev/null)
        W_ALIVE=0
        if [ -n "$W_PID" ] && kill -0 "$W_PID" 2>/dev/null; then
            if [ -r "/proc/$W_PID/cmdline" ] && \
                tr '\0' ' ' < "/proc/$W_PID/cmdline" | grep -q "watchdog.sh"; then
                W_ALIVE=1
            fi
        fi
        if [ "$W_ALIVE" -ne 1 ]; then
            echo "[$(date)] watchdog not running, restart" >> "$LOGFILE"
            setsid /system/bin/sh "$WATCHDOG" >> "$DIR/watchdog.log" 2>&1 < /dev/null &
        fi
    fi

    if ! pidof MySuperServer >/dev/null 2>&1; then
        echo "[$(date)] starting MySuperServer" >> "$LOGFILE"
        CLASSPATH="$JAR" /system/bin/app_process /system/bin \
            --nice-name=MySuperServer \
            com.sven.cardesk.superserver.MySuperServer \
            "$PKG" "$TOKEN" "$USER_ID" "$APP_UID" "logDir=$LOG_DIR" \
            >> "$LOGFILE" 2>&1
        CODE=$?
        echo "[$(date)] MySuperServer exited code=$CODE" >> "$LOGFILE"
        sleep 2
    else
        sleep 5
    fi
done
