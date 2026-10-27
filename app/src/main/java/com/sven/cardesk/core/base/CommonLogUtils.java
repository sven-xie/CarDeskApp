package com.sven.cardesk.core.base;

import com.sven.cardesk.core.log.AppLog;

public class CommonLogUtils {

    public static void logE(String msg, Throwable t) {
        AppLog.INSTANCE.i(msg + ";error=" + t);
    }

    public static void logE(String msg) {
        AppLog.INSTANCE.i(msg);
    }

    public static void logI(String msg) {
        AppLog.INSTANCE.i(msg);
    }

    public static void logI(String msg, Throwable t) {
        AppLog.INSTANCE.i(msg + ";error=" + t);
    }

    public static void i(String msg) {
        AppLog.INSTANCE.i(msg);
    }
}
