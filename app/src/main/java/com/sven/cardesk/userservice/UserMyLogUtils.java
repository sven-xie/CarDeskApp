package com.sven.cardesk.userservice;

import android.text.format.DateFormat;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

/**
 * ./gradlew :superserver:assembleRelease
 * MySuperServer 进程日志工具。
 *
 * <p>日志同时输出到 logcat 和文件。固定目录：
 * {@code /storage/emulated/0/Android/media/com.sven.cardesk/log/super_yyyyMMdd.log}，
 * 与 APP 日志统一保存在共享媒体目录，APP / SuperServer APP / root 进程均可读写并由 APP 上报。
 * 该目录不可写时只记录错误，不再回退到其它目录。可通过
 * {@link #setLogDir(String)} 覆盖（MySuperServer 启动参数 logDir=...）。</p>
 */
public class UserMyLogUtils {

    private static final String TAG = "xie";
    private static final boolean IS_DEBUG = true;

    public static final String SHARED_LOG_DIR =
            "/storage/emulated/0/Android/media/com.sven.cardesk/log";

    private static final String DEFAULT_LOG_DIR = SHARED_LOG_DIR;

    private static volatile String sLogDir = DEFAULT_LOG_DIR;

    /**
     * 1 是本地输出；2 是仅缓存到存储卡；文件始终会写。
     */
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

    public static void i(String tag, Object... args) {
        if (IS_DEBUG) {
            StringBuilder sb = new StringBuilder();
            if (tag != null && !tag.isEmpty()) sb.append(tag).append(": ");
            if (args != null) {
                for (int i = 0; i < args.length; i++) {
                    if (i > 0) sb.append(" ");
                    sb.append(args[i]);
                }
            }
            i(sb.toString());
        }
    }

    public static void e(String message) {
        if (IS_DEBUG) {
            Log.e(TAG, message);
        }
    }

    public static void e(String message, Throwable t) {
        if (IS_DEBUG) {
            Log.e(TAG, message + t.getMessage());
        }
    }

    public static void logI(String tag, Object... args) {
        StringBuilder sb = new StringBuilder();
        if (tag != null && !tag.isEmpty()) sb.append(tag).append(": ");
        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                if (i > 0) sb.append(" ");
                sb.append(args[i]);
            }
        }
        logI(sb.toString());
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

    public static void logD(String tag, Object... args) {
        logD(tag + Arrays.toString(args));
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
            Log.e(TAG, "log dir not writable: "
                    + (dir == null ? "null" : dir.getAbsolutePath()));
            return;
        }
        try {
            if (!logFile.exists() && !logFile.createNewFile()) {
                Log.e(TAG, "create log file failed: " + logFile.getAbsolutePath());
                return;
            }
            fileOut = new PrintStream(new FileOutputStream(logFile, true), true);
            makeReadable(logFile);
            currentLogFilePath = logFile.getAbsolutePath();
            currentLogDate = date;
            cleanupOldLogs(dir);
        } catch (Throwable throwable) {
            Log.e(TAG, "open log file error: " + throwable);
            closeFile();
        }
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
        // 与 APP 日志共用同一个目录，只清理 superServer 自己的 super_*.log，
        // 避免误删 app-*.log。
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        int count = 0;
        long oldestTime = Long.MAX_VALUE;
        File oldest = null;
        for (File file : files) {
            if (!file.isFile() || !file.getName().startsWith("super_")) {
                continue;
            }
            count++;
            long time = file.lastModified();
            if (time < oldestTime) {
                oldestTime = time;
                oldest = file;
            }
        }
        if (count <= 3 || oldest == null) {
            return;
        }
        //noinspection ResultOfMethodCallIgnored
        oldest.delete();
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
