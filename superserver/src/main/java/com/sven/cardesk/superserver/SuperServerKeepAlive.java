package com.sven.cardesk.superserver;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import com.sven.cardesk.superserver.utils.MyLogUtils;

import java.lang.reflect.Method;

/**
 * SuperServer APP 后台常驻辅助：
 * - 创建低优先级常驻通知渠道并 startForeground；
 * - 通过隐藏 DeviceIdleController 接口把自身加入电池优化白名单（系统 APP 持有
 *   DEVICE_POWER 权限即可；失败时依赖 Magisk 模块 service.sh 的 cmd deviceidle 兜底）。
 */
public final class SuperServerKeepAlive {

    private static final String TAG = "SuperServerKeepAlive";
    public static final String CHANNEL_ID = "cardesk_superserver_foreground";
    public static final int NOTIFICATION_ID = 10001;

    private SuperServerKeepAlive() {
    }

    public static void ensureForeground(Service service) {
        try {
            NotificationManager nm = service.getSystemService(NotificationManager.class);
            if (nm != null) {
                NotificationChannel channel = new NotificationChannel(
                        CHANNEL_ID,
                        "车小伴系统服务",
                        NotificationManager.IMPORTANCE_HIGH
                );
                channel.setDescription("保持 车小伴 系统服务后台常驻");
                channel.setShowBadge(false);
                channel.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
                nm.createNotificationChannel(channel);
            }
        } catch (Throwable throwable) {
            MyLogUtils.logW(TAG + " create notification channel failed: " + throwable);
        }

        Notification notification = buildNotification(service);
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                service.startForeground(
                        NOTIFICATION_ID,
                        notification,
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                );
            } else {
                service.startForeground(NOTIFICATION_ID, notification);
            }
            MyLogUtils.logI(TAG + " startForeground ok");
        } catch (Throwable throwable) {
            MyLogUtils.logW(TAG + " startForeground failed: " + throwable);
        }
    }

    public static Notification buildNotification(Context context) {
        Intent deleteIntent = new Intent(context, SuperServerNotificationReceiver.class);
        deleteIntent.setAction("com.sven.cardesk.superserver.action.NOTIFICATION_DELETED");
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent deletePendingIntent = PendingIntent.getBroadcast(
                context, 10002, deleteIntent, flags);

        Notification.Builder builder = new Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_superserver_notification)
                .setContentTitle("车小伴系统服务 运行中")
                .setContentText("正在为车小伴提供系统服务")
                .setOngoing(true)
                .setAutoCancel(false)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setDeleteIntent(deletePendingIntent);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        Notification notification = builder.build();
        // 常驻通知：FLAG_NO_CLEAR 防止清除；Android 13+ 强制允许滑动移除前台服务
        // 通知，由 deleteIntent -> SuperServerNotificationReceiver 立即重新显示。
        notification.flags |= Notification.FLAG_NO_CLEAR
                | Notification.FLAG_ONGOING_EVENT;
        return notification;
    }

    /** 通知被用户划掉后立即重新 post。 */
    public static void restoreNotification(Context context) {
        if (context == null) {
            return;
        }
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.notify(NOTIFICATION_ID, buildNotification(context));
            MyLogUtils.logI(TAG + " notification restored after dismiss");
        }
    }

    /** 尝试把 SuperServer 自身加入 Doze / 电池优化白名单。 */
    public static void applyBatteryWhitelist(Context context) {
        if (context == null) {
            return;
        }
        try {
            PowerManager pm = context.getSystemService(PowerManager.class);
            if (pm != null && pm.isIgnoringBatteryOptimizations(context.getPackageName())) {
                MyLogUtils.logI(TAG + " already in battery optimization whitelist");
                return;
            }
        } catch (Throwable ignore) {
            // ignore
        }
        String pkg = context.getPackageName();
        boolean whitelisted = false;
        String error = "";
        try {
            Class<?> smClass = Class.forName("android.os.ServiceManager");
            Method getService = smClass.getDeclaredMethod("getService", String.class);
            getService.setAccessible(true);
            IBinder binder = (IBinder) getService.invoke(null, "deviceidle");
            if (binder != null) {
                Class<?> stubClass = Class.forName("android.os.IDeviceIdleController$Stub");
                Method asInterface = stubClass.getDeclaredMethod("asInterface", IBinder.class);
                asInterface.setAccessible(true);
                Object controller = asInterface.invoke(null, binder);
                if (controller != null) {
                    Method add = controller.getClass().getMethod(
                            "addPowerSaveWhitelistApp", String.class);
                    add.invoke(controller, pkg);
                    whitelisted = true;
                }
            }
        } catch (Throwable throwable) {
            error = String.valueOf(throwable);
        }
        MyLogUtils.logI(TAG + " applyBatteryWhitelist pkg=" + pkg
                + " whitelisted=" + whitelisted
                + (error.isEmpty() ? "" : " error=" + error));
    }
}
