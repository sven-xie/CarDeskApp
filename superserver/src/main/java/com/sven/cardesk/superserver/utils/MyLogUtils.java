package com.sven.cardesk.superserver.utils;

import android.text.format.DateFormat;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.util.Date;
import java.util.Locale;

public class MyLogUtils {

    private static final boolean IS_DEBUG = true;

    public static void i(String message) {
        if (IS_DEBUG) {
            Log.i("xie", message);
        }
    }

    public static void i(String fmt, Object... args) {
        if (IS_DEBUG) {
            String string = String.format(Locale.ENGLISH, fmt, args);
            i(string);
        }
    }

    public static void e(String message) {
        if (IS_DEBUG) {
            Log.e("xie", message);
        }
    }

    public static void logI(String fmt, Object... args) {
        String string = String.format(Locale.ENGLISH, fmt, args);
        logI(string);
    }

    public static void logI(String message) {
        StringBuilder sb = new StringBuilder();
        sb.append("INFO: ");
        sb.append("<").append(DateFormat.format("HH:mm:ss", new Date())).append("> ");
        sb.append(message);
        flush(sb);
        i(message);
    }


    public static void logW(String message, Throwable throwable) {
        StringBuilder sb = new StringBuilder();
        sb.append("WARN: ");
        sb.append("<").append(DateFormat.format("HH:mm:ss", new Date())).append("> ");
        sb.append(message);
        if (throwable != null) {
            sb.append(": ").append(Log.getStackTraceString(throwable));
        }
        if (IS_DEBUG) {
            Log.w("xie", message, throwable);
        }
        flush(sb);
    }

    public static void logW(String message) {
        logW(message, null);
    }

    public static void logW(Throwable throwable) {
        logW("", throwable);
    }

    public static void logE(String message, Throwable throwable) {
        StringBuilder sb = new StringBuilder();
        sb.append("ERROR: ");
        sb.append("<").append(DateFormat.format("HH:mm:ss", new Date())).append("> ");
        sb.append(message);
        if (throwable != null) {
            sb.append(": ").append(Log.getStackTraceString(throwable));
        }
        if (IS_DEBUG) {
            Log.e("xie", message, throwable);
        }
        flush(sb);
    }

    public static void logE(String message) {
        logE(message, null);
    }

    public static void logE(Throwable throwable) {
        logE("", throwable);
    }

    // 1 是本地输出； 2 是缓存到存储卡
    public static int logMode = 0;

    private static PrintStream fileOut;

    private static long logDayTime;

    public static void flush(StringBuilder sb) {
        if (logMode != 2) {
            System.out.println(sb);
            System.out.flush();
        }

        try {
            long curDayTime = System.currentTimeMillis() / (24 * 60 * 60 * 1000L);
            if (fileOut == null || logDayTime != curDayTime) {
                logDayTime = curDayTime;
                // 检测和删除旧文件
                File file1 = new File("/storage/emulated/0/Documents/carDesk");
                if (!file1.exists()) {
                    boolean mkdirs = file1.mkdirs();
                }
                File file = new File("/storage/emulated/0/Documents/carDesk/log");
                if (!file.exists()) {
                    boolean mkdirs2 = file.mkdirs();
                }
                if (file.isDirectory()) {
                    File[] listFiles = file.listFiles();
                    if (listFiles != null && listFiles.length > 3) {
                        long lastTime = Long.MAX_VALUE;
                        File littlestFile = null;
                        for (File item : listFiles) {
                            long time = item.lastModified();
                            if (time < lastTime) {
                                littlestFile = item;
                                lastTime = time;
                            }
                        }
                        if (littlestFile != null) {
                            littlestFile.deleteOnExit();
                        }
                    }
                }
                String timeStr = DateFormat.format("yyyyMMdd", new Date()).toString();
                String path = "/storage/emulated/0/Documents/carDesk/log/super_" + timeStr + ".log";
                File logFile = new File(path);
                if (!logFile.exists()) {
                    logFile.createNewFile();
                }
                if (fileOut != null) {
                    fileOut.close();
                }
                fileOut = new PrintStream(new FileOutputStream(logFile.getPath(), true));
            }
            fileOut.println(sb);
        } catch (Exception e) {
            Log.e("xie", "flush error = " + e);
        }
    }
}