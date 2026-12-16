package com.sven.cardesk.superserver;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import com.sven.cardesk.superserver.utils.MyLogUtils;

/**
 * 开机启动 SuperServer 前台服务，保证车小伴未启动时服务也已常驻。
 */
public class SuperServerBootReceiver extends BroadcastReceiver {

    private static final String TAG = "SuperServerBootReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent != null ? intent.getAction() : null;
        MyLogUtils.logI(TAG + " onReceive action=" + action);
        try {
            Intent service = new Intent(context, SuperServerService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(service);
            } else {
                context.startService(service);
            }
        } catch (Throwable throwable) {
            MyLogUtils.logW(TAG + " start SuperServerService failed: " + throwable);
        }
    }
}
