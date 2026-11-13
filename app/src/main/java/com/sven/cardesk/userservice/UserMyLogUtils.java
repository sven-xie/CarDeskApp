package com.sven.cardesk.userservice;

import android.text.format.DateFormat;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.util.Date;
import java.util.Locale;

/**
 ./gradlew :superserver:assembleRelease
 * MySuperServer 进程日志工具。
 *
 * <p>日志同时输出到 logcat 和文件。默认目录：
 * {@code /storage/emulated/0/Android/data/com.sven.cardesk/files/log/super_yyyyMMdd.log}。
 * 该目录属于 APP 自身的外部文件目录，APP 上报日志时可以直接读取；
 * 公共 Documents 目录下的文件由 shell / root 进程创建，受分区存储限制
 * APP 可能看不到，因此只作为回退目录。可通过 {@link #setLogDir(String)}
 * 覆盖（MySuperServer 启动参数 logDir=...）。</p>
 */
public class UserMyLogUtils {

    private static final String TAG = "xie";
    private static final boolean IS_DEBUG = true;

    private static final String DEFAULT_LOG_DIR =
            "/storage/emulated/0/Android/data/com.sven.cardesk/files/log";
    private static final String[] FALLBACK_LOG_DIRS = new String[]{
            "/storage/emulated/0/Documents/carDesk/log",
            "/data/local/tmp/carDesk/log"
    };

    private static volatile String sLogDir = DEFAULT_LOG_DIR;

    /** 1 是本地输出；2 是仅缓存到存储卡；文件始终会写。 */
    public static int logMode = 0;

    private static PrintStream fileOut;
    private static String currentLogFilePath;
    private static String currentLogDate;

    private UserMyLogUtils() {
    }

    public static void setLogDir(String logDir) {
        if (logDir == null || logDir.trim().isEmpty()) {
            return;
        }
        sLogDir = logDir.trim();
        closeFile();
    }

    public static void i(String message) {
        if (IS_DEBUG) {
            Log.i(TAG, message);
        }
    }

    public static void i(String fmt, Object... args) {
        if (IS_DEBUG) {
            i(String.format(Locale.ENGLISH, fmt, args));
        }
    }

    public static void e(String message) {
        if (IS_DEBUG) {
            Log.e(TAG, message);
        }
    }

    public static void logI(String fmt, Object... args) {
        logI(String.format(Locale.ENGLISH, fmt, args));
    }

    public static void logI(String message) {
        StringBuilder sb = new StringBuilder();
        sb.append("INFO: ");
        sb.append("<").append(DateFormat.format("HH:mm:ss", new Date())).append("> ");
        sb.append(message);
        i(message);
        flush(sb);
    }

    public static void logD(String message) {
        StringBuilder sb = new StringBuilder();
        sb.append("DEBUG: ");
        sb.append("<").append(DateFormat.format("HH:mm:ss", new Date())).append("> ");
        sb.append(message);
        if (IS_DEBUG) {
            Log.d(TAG, message);
        }
        flush(sb);
    }

    public static void logD(String fmt, Object... args) {
        logD(String.format(Locale.ENGLISH, fmt, args));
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
            Log.w(TAG, message, throwable);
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
            Log.e(TAG, message, throwable);
        }
        flush(sb);
    }

    public static void logE(String message) {
        logE(message, null);
    }

    public static void logE(Throwable throwable) {
        logE("", throwable);
    }

    public static synchronized void flush(StringBuilder sb) {
        if (logMode != 2) {
            System.out.println(sb);
            System.out.flush();
        }

        try {
            Date now = new Date();
            String date = DateFormat.format("yyyyMMdd", now).toString();
            File logFile = new File(sLogDir, "super_" + date + ".log");
            if (fileOut == null
                    || !date.equals(currentLogDate)
                    || !logFile.getAbsolutePath().equals(currentLogFilePath)) {
                openFile(logFile, date);
            }
            if (fileOut != null) {
                fileOut.println(sb);
                // PrintStream 默认带缓冲，必须 flush 才能立即写入文件。
                fileOut.flush();
            }
        } catch (Throwable throwable) {
            Log.e(TAG, "flush log error: " + throwable);
            closeFile();
        }
    }

    private static void openFile(File logFile, String date) {
        closeFile();
        File dir = logFile.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs()) {
            // ignore
        }
        if (dir == null || !dir.isDirectory() || !dir.canWrite()) {
            if (!openFallbackFile(logFile.getName(), date)) {
                return;
            }
            return;
        }
        try {
            if (!logFile.exists() && !logFile.createNewFile()) {
                if (!openFallbackFile(logFile.getName(), date)) {
                    return;
                }
                return;
            }
            fileOut = new PrintStream(new FileOutputStream(logFile, true), true);
            makeReadable(logFile);
            currentLogFilePath = logFile.getAbsolutePath();
            currentLogDate = date;
            cleanupOldLogs(dir);
        } catch (Throwable throwable) {
            Log.e(TAG, "open log file error: " + throwable);
            if (!openFallbackFile(logFile.getName(), date)) {
                closeFile();
            }
        }
    }

    private static boolean openFallbackFile(String fileName, String date) {
        for (String fallbackDir : FALLBACK_LOG_DIRS) {
            if (fallbackDir.equals(sLogDir)) {
                continue;
            }
            try {
                File dir = new File(fallbackDir);
                if (!dir.exists() && !dir.mkdirs()) {
                    continue;
                }
                if (!dir.isDirectory() || !dir.canWrite()) {
                    continue;
                }
                File logFile = new File(dir, fileName);
                if (!logFile.exists() && !logFile.createNewFile()) {
                    continue;
                }
                fileOut = new PrintStream(new FileOutputStream(logFile, true), true);
                makeReadable(logFile);
                currentLogFilePath = logFile.getAbsolutePath();
                currentLogDate = date;
                cleanupOldLogs(dir);
                Log.i(TAG, "log fallback to " + logFile.getAbsolutePath());
                return true;
            } catch (Throwable throwable) {
                Log.e(TAG, "open fallback log error: " + fallbackDir + " " + throwable);
            }
        }
        return false;
    }

    /**
     * 上报日志由 APP 进程读取文件完成，而 superServer 以 root / shell 身份运行，
     * 其 umask 可能让日志只有服务端自己可读。这里创建后显式放开读权限，
     * 保证反馈上报时 APP 能读取 superServer 生成的日志文件。
     */
    private static void makeReadable(File file) {
        try {
            // ownerOnly=false：所有用户可读。
            //noinspection ResultOfMethodCallIgnored
            file.setReadable(true, false);
        } catch (Throwable ignore) {
            // 权限调整失败不影响日志写入。
        }
    }

    private static void cleanupOldLogs(File dir) {
        File[] files = dir.listFiles();
        if (files == null || files.length <= 3) {
            return;
        }
        long oldestTime = Long.MAX_VALUE;
        File oldest = null;
        for (File file : files) {
            if (!file.isFile()) {
                continue;
            }
            long time = file.lastModified();
            if (time < oldestTime) {
                oldestTime = time;
                oldest = file;
            }
        }
        if (oldest != null) {
            //noinspection ResultOfMethodCallIgnored
            oldest.delete();
        }
    }

    private static void closeFile() {
        if (fileOut != null) {
            try {
                fileOut.flush();
                fileOut.close();
            } catch (Throwable ignore) {
                // ignore
            }
            fileOut = null;
        }
        currentLogFilePath = null;
        currentLogDate = null;
    }
}
