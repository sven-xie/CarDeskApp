package com.sven.cardesk.superserver;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.sven.cardesk.superserver.utils.MyLogUtils;

/**
 * 前台常驻通知被用户划掉 / 清除时立即重新显示，保证通知持续存在。
 * Android 13+ 允许用户滑动移除前台服务通知，这里用 deleteIntent 兜底恢复。
 */
public class SuperServerNotificationReceiver extends BroadcastReceiver {

    private static final String TAG = "SuperServerNotificationReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        MyLogUtils.logI(TAG + " notification removed by user, restoring");
        Context app = context.getApplicationContext();
        try {
            Intent service = new Intent(app, SuperServerService.class);
            service.setAction(SuperServerService.ACTION_RESTORE_NOTIFICATION);
            app.startService(service);
        } catch (Throwable throwable) {
            MyLogUtils.logW(TAG + " restart service to restore notification failed: " + throwable);
        }
        try {
            SuperServerKeepAlive.restoreNotification(app);
        } catch (Throwable throwable) {
            MyLogUtils.logW(TAG + " restore notification failed: " + throwable);
        }
    }
}
