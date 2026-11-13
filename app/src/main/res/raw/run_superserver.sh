#!/system/bin/sh
# MyCarDesk MySuperServer root supervisor.
#
# 该脚本由 APP 或 Magisk/KernelSU 的 service.d 以 root 身份启动。
# 它只做两件事：
#   1. 保证 MySuperServer 以 root(uid=0) 的 app_process 常驻；
#   2. 进程退出后自动重新拉起（开机后固定一直运行）。
#
# 业务 APP 不需要 ADB，也不需要 app_process 的启动参数：
# 服务端通过 ContentProvider 把 Binder 回传给 APP，并监听 APP 进程生命周期，
# 在 APP 进程创建 / 回到前台时重新发送，不做周期性轮询。
#
# 配置由 APP 写入 /data/adb/mycardesk/config.sh；模块单独安装时也可手写。

DIR=/data/adb/mycardesk
CONFIG="$DIR/config.sh"
JAR="$DIR/superserver.jar"
PIDFILE="$DIR/supervisor.pid"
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

# 同一时间只允许一个看护进程。APP 和开机脚本会重复调用本脚本，
# 这里通过 pid 文件 + /proc cmdline 校验避免启动多个看护循环。
if [ -f "$PIDFILE" ]; then
    OLD_PID=$(cat "$PIDFILE" 2>/dev/null)
    if [ -n "$OLD_PID" ] && kill -0 "$OLD_PID" 2>/dev/null; then
        if [ -r "/proc/$OLD_PID/cmdline" ] && \
            tr '\0' ' ' < "/proc/$OLD_PID/cmdline" | grep -q "run_superserver.sh"; then
            exit 0
        fi
    fi
fi

echo $$ > "$PIDFILE"
trap 'rm -f "$PIDFILE"' EXIT INT TERM HUP

# 开机阶段 system_server / DisplayManagerService 可能尚未就绪。
# APP 主动拉起时设置 SKIP_BOOT_WAIT=1，避免无谓等待。
if [ "${SKIP_BOOT_WAIT:-0}" != "1" ]; then
    while [ "$(getprop sys.boot_completed)" != "1" ]; do
        sleep 2
    done
    sleep 2
fi

if [ -f "$LOGFILE" ]; then
    LOG_SIZE=$(wc -c < "$LOGFILE" 2>/dev/null)
    if [ -n "$LOG_SIZE" ] && [ "$LOG_SIZE" -gt 1048576 ]; then
        mv -f "$LOGFILE" "$LOGFILE.1"
    fi
fi

echo "[$(date)] supervisor started, uid=$(id -u), jar=$JAR" >> "$LOGFILE"

while true; do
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
