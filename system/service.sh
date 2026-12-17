#!/system/bin/sh
# MyCarDesk Magisk / KernelSU 开机脚本。
#
# 1. 安装 MySuperServer 的 root 常驻看护脚本，并在开机阶段拉起；
# 2. MyCarDesk 使用非平台签名时，部分 signature|role 权限在干净重装后会丢失，
#    在开机完成后用 root 重新授予，保证 CAPTURE_SECURE_VIDEO_OUTPUT 等能力可用。
#
# 注意：纯 signature 权限（INJECT_EVENTS、INTERNAL_SYSTEM_WINDOW 等）无法通过
# pm grant 授予；它们依赖平台签名或服务端 root 进程兜底。

MODDIR=${MODDIR:-${0%/*}}

# ---------------------------------------------------------------------------
# MySuperServer：root 环境下固定常驻，APP 不再依赖 ADB / app_process 启动。
# ---------------------------------------------------------------------------
if [ -f "$MODDIR/superserver.jar" ] && [ -f "$MODDIR/run_superserver.sh" ]; then
    mkdir -p /data/adb/mycardesk

    # APP 升级后可能已经在 /data/adb/mycardesk 放了更新版本的 Jar。
    # 只有模块 Jar 与现有 Jar 不一致时才覆盖，并删除 version 标记，
    # 让 APP 下次启动重新部署自己的 Jar，避免模块旧 Jar 回退服务端协议。
    MOD_HASH=$(sha256sum "$MODDIR/superserver.jar" 2>/dev/null | awk '{print $1}')
    DST_HASH=$(sha256sum /data/adb/mycardesk/superserver.jar 2>/dev/null | awk '{print $1}')
    if [ ! -f /data/adb/mycardesk/superserver.jar ] || [ "$MOD_HASH" != "$DST_HASH" ]; then
        cp -f "$MODDIR/superserver.jar" /data/adb/mycardesk/superserver.jar
        rm -f /data/adb/mycardesk/version
    fi
    if [ ! -f /data/adb/mycardesk/run_superserver.sh ]; then
        cp -f "$MODDIR/run_superserver.sh" /data/adb/mycardesk/run_superserver.sh
    fi
    chmod 644 /data/adb/mycardesk/superserver.jar
    chmod 755 /data/adb/mycardesk/run_superserver.sh

    if [ ! -f /data/adb/mycardesk/config.sh ]; then
        cat > /data/adb/mycardesk/config.sh <<'MYCARDESK_CONFIG'
PKG=com.sven.cardesk
TOKEN=com.sven.cardesk.superserver.binder.v1
USER_ID=0
APP_UID=0
LOG_DIR=/storage/emulated/0/Android/media/com.sven.cardesk/log
MYCARDESK_CONFIG
        chmod 600 /data/adb/mycardesk/config.sh
    else
        sed "s|^LOG_DIR=.*|LOG_DIR=/storage/emulated/0/Android/media/com.sven.cardesk/log|" /data/adb/mycardesk/config.sh > /data/adb/mycardesk/config.sh.tmp 2>/dev/null \
            && mv -f /data/adb/mycardesk/config.sh.tmp /data/adb/mycardesk/config.sh
    fi
    chmod 600 /data/adb/mycardesk/config.sh

    setsid /system/bin/sh /data/adb/mycardesk/run_superserver.sh >/dev/null 2>&1 &
fi

# ---------------------------------------------------------------------------
# 开机后补授可 grant 的权限。
# ---------------------------------------------------------------------------
(
    until [ "$(getprop sys.boot_completed)" = "1" ]; do
        sleep 2
    done
    sleep 3
    for permission in \
        android.permission.CAPTURE_SECURE_VIDEO_OUTPUT \
        android.permission.DEVICE_POWER \
        android.permission.ADD_TRUSTED_DISPLAY \
        android.permission.ADD_ALWAYS_UNLOCKED_DISPLAY \
        android.permission.REMOVE_TASKS; do
        /system/bin/pm grant com.sven.cardesk "$permission" >/dev/null 2>&1
    done
) &
