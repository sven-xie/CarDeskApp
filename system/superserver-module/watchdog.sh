#!/system/bin/sh
# CarDesk MySuperServer 看护进程。
#
# 该脚本由 Magisk 模块 service.sh、/data/adb/service.d 开机脚本或 APP 的
# RootSuperServerManager 以 root 身份启动。它只负责保证
# run_superserver.sh 常驻：看护脚本本身被系统回收后，下一次开机 / 下次
# APP 拉起会重新启动它；看护脚本存活期间，run_superserver.sh 退出会被
# 自动重启。
#
# 注意：本脚本不直接启动 MySuperServer；进程级重启由 run_superserver.sh
# 负责，这样 app_process 异常退出和看护脚本异常退出分别有兜底。

DIR=/data/adb/mycardesk
PIDFILE="$DIR/watchdog.pid"
LOCKFILE="$DIR/watchdog.lock"
SUPERVISOR="$DIR/run_superserver.sh"
LOGFILE="$DIR/watchdog.log"

mkdir -p "$DIR" 2>/dev/null

# 用“临时文件 + ln”原子创建锁文件，避免开机脚本、模块 service.sh
# 和 APP 重复拉起多个看护循环，同时不做慢速的 /proc 遍历。
acquire_lock() {
    TMP="$DIR/.watchdog.lock.$$"
    echo $$ > "$TMP" 2>/dev/null || return 1
    if ln "$TMP" "$LOCKFILE" 2>/dev/null; then
        rm -f "$TMP" 2>/dev/null
        return 0
    fi
    rm -f "$TMP" 2>/dev/null

    OLD_PID=$(cat "$LOCKFILE" 2>/dev/null)
    if [ -n "$OLD_PID" ] && kill -0 "$OLD_PID" 2>/dev/null; then
        if [ -r "/proc/$OLD_PID/cmdline" ] && \
            tr '\0' ' ' < "/proc/$OLD_PID/cmdline" | grep -q "watchdog.sh"; then
            return 1
        fi
    fi

    rm -f "$LOCKFILE" 2>/dev/null
    TMP="$DIR/.watchdog.lock.$$"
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
    if [ "$(cat "$LOCKFILE" 2>/dev/null)" = "$$" ]; then
        rm -f "$LOCKFILE" 2>/dev/null
    fi
    if [ "$(cat "$PIDFILE" 2>/dev/null)" = "$$" ]; then
        rm -f "$PIDFILE" 2>/dev/null
    fi
}
trap cleanup EXIT
trap 'cleanup; exit 0' INT TERM HUP

# root 进程尽量不被低内存回收；run_superserver.sh 和 app_process 会继承该值。
echo -1000 > /proc/self/oom_score_adj 2>/dev/null

echo "[$(date)] watchdog started, uid=$(id -u)" >> "$LOGFILE"

while true; do
    ALIVE=0
    SUP_PID=$(cat "$DIR/supervisor.lock" 2>/dev/null)
    if [ -z "$SUP_PID" ]; then
        # 兼容旧版本 supervisor 只写 pidfile 的情况。
        SUP_PID=$(cat "$DIR/supervisor.pid" 2>/dev/null)
    fi
    if [ -n "$SUP_PID" ] && kill -0 "$SUP_PID" 2>/dev/null; then
        if [ -r "/proc/$SUP_PID/cmdline" ] && \
            tr '\0' ' ' < "/proc/$SUP_PID/cmdline" | grep -q "run_superserver.sh"; then
            ALIVE=1
        fi
    fi

    if [ "$ALIVE" -ne 1 ]; then
        echo "[$(date)] supervisor not running, restart" >> "$LOGFILE"
        SKIP_BOOT_WAIT=${SKIP_BOOT_WAIT:-0} \
            setsid /system/bin/sh "$SUPERVISOR" >> "$LOGFILE" 2>&1 < /dev/null &
    fi

    sleep 10
done
