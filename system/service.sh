#!/system/bin/sh
# MyCarDesk 使用非平台签名时，部分 signature|role 权限在干净重装后会丢失。
# 在开机完成后用 root 重新授予，保证 CAPTURE_SECURE_VIDEO_OUTPUT 等能力可用。
#
# 注意：纯 signature 权限（INJECT_EVENTS、INTERNAL_SYSTEM_WINDOW 等）无法通过
# pm grant 授予；它们依赖平台签名或应用内的 root app_process 兜底。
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
