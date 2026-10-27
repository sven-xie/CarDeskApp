package com.sven.cardesk.core.base;

public class CommonLogUtils {

    public static void logE(String s, Throwable e) {
        if (onLogPrintCallback != null) {
            onLogPrintCallback.onLog(s + " Exception: " + e.getMessage(), true);
        }
    }

    public static void logE(String msg) {
        if (onLogPrintCallback != null) {
            onLogPrintCallback.onLog(msg, true);
        }
    }

    public interface OnLogPrintCallback {
        public void onLog(String msg, boolean isSave);
    }

    private static OnLogPrintCallback onLogPrintCallback;


    public static OnLogPrintCallback getOnLogPrintCallback() {
        return onLogPrintCallback;
    }

    public static void setOnLogPrintCallback(OnLogPrintCallback onLogPrintCallback) {
        CommonLogUtils.onLogPrintCallback = onLogPrintCallback;
    }

    public static void logI(String msg) {
        if (onLogPrintCallback != null) {
            onLogPrintCallback.onLog(msg, true);
        }
    }

    public static void logI(String msg, Throwable t) {
        if (onLogPrintCallback != null) {
            onLogPrintCallback.onLog(msg + ";error=" + t, true);
        }
    }

    public static void i(String msg) {
        if (onLogPrintCallback != null) {
            onLogPrintCallback.onLog(msg, false);
        }
    }
}
