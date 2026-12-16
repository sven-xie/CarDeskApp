package com.sven.cardesk.superserver;

import android.annotation.SuppressLint;
import android.hardware.display.DisplayManager;
import android.os.Build;

import com.sven.cardesk.userservice.UserMyLogUtils;

public class DisplayFlagHelper {

    private final static String TAG = "DisplayFlagHelper";

    private static final int VIRTUAL_DISPLAY_FLAG_PUBLIC = android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC;
    private static final int VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY = android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY;
    private static final int VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH = 1 << 6;
    private static final int VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT = 1 << 7;
    private static final int VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 << 8;
    private static final int VIRTUAL_DISPLAY_FLAG_TRUSTED = 1 << 10;
    private static final int VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP = 1 << 11;
    private static final int VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED = 1 << 12;
    private static final int VIRTUAL_DISPLAY_FLAG_TOUCH_FEEDBACK_DISABLED = 1 << 13;
    @SuppressLint("WrongConstant")
    private static final int VIRTUAL_DISPLAY_FLAG_OWN_FOCUS = 1 << 14;
    @SuppressLint("WrongConstant")
    private static final int VIRTUAL_DISPLAY_FLAG_DEVICE_DISPLAY_GROUP = 1 << 15;

    private DisplayFlagHelper() { /* no-op */ }

    /**
     * 基础 flags：不包含任何需要系统权限的 trusted / secure 位。
     *
     * <p>Adb shell（uid=2000）在部分 ROM（例如华为 Android 12）上没有
     * {@code ADD_TRUSTED_DISPLAY} 权限，带 TRUSTED 创建会直接 SecurityException，
     * 因此默认降级路径只能使用这一组。</p>
     */
    public static int getDisplayFlag() {
        return baseFlags();
    }

    /**
     * shell 进程确认持有 {@code ADD_TRUSTED_DISPLAY} 时使用。
     *
     * <p>只加 trusted 与同 display group 所需的最小特权位；ALWAYS_UNLOCKED /
     * OWN_FOCUS 等其余标志仍只给 root，避免 shell 缺权限时创建失败。</p>
     */
    public static int getDisplayFlagForTrusted() {
        UserMyLogUtils.logI(TAG, "MyUserService getDisplayFlagForTrusted");
        return getDisplayFlagForTrusted(true);
    }

    /**
     * shell 进程创建的 trusted 虚拟屏 flags。
     *
     * <p>Android 14（API 34）起必须同时带 {@code OWN_FOCUS}，虚拟屏才会拥有
     * 自己的焦点；否则会与主屏共享焦点，主屏（桌面 Activity）持有焦点时虚拟屏
     * 里的应用窗口拿不到 window focus。系统输入法的文本提交走 InputConnection
     * 不受影响，但删除 / 回车等通过 IME {@code sendKeyEvent} 派发的按键会被
     * ViewRootImpl 以 “no window focus” 丢弃，表现为键盘删除键无效。
     * {@code OWN_FOCUS} 只要求虚拟屏同时带 {@code TRUSTED}，不额外校验权限。</p>
     */
    public static int getDisplayFlagForTrusted(boolean ownFocus) {
        UserMyLogUtils.logI(TAG, "MyUserService getDisplayFlagForTrusted ownFocus=" + ownFocus);
        int flags = baseFlags();
        if (Build.VERSION.SDK_INT >= 31) {
            flags |= VIRTUAL_DISPLAY_FLAG_TRUSTED
                    | VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP;
            if (Build.VERSION.SDK_INT >= 33) {
                flags |= VIRTUAL_DISPLAY_FLAG_TOUCH_FEEDBACK_DISABLED;
            }
            if (Build.VERSION.SDK_INT >= 34 && ownFocus) {
                flags |= VIRTUAL_DISPLAY_FLAG_OWN_FOCUS
                        | VIRTUAL_DISPLAY_FLAG_DEVICE_DISPLAY_GROUP;
            }
        }
        return flags;
    }

    /**
     * API 34+ 若 ROM 不接受 OWN_FOCUS / DEVICE_DISPLAY_GROUP 时的 trusted 兜底。
     */
    public static int getDisplayFlagForTrustedWithoutOwnFocus() {
        UserMyLogUtils.logI(TAG, "MyUserService getDisplayFlagForTrustedWithoutOwnFocus ");
        return getDisplayFlagForTrusted(false);
    }

    public static int getDisplayFlagForRoot() {
        UserMyLogUtils.logI(TAG, "MyUserService getDisplayFlagForRoot ");
        int flags = baseFlags() | DisplayManager.VIRTUAL_DISPLAY_FLAG_SECURE;
        if (Build.VERSION.SDK_INT >= 31) {
            // Android 12 起 trusted virtual display 才能设置 DISPLAY_IME_POLICY_LOCAL。
            // 旧代码从 33 才开始加 TRUSTED，导致 Android 12 / 12L 上即使 root
            // 创建出来的虚拟屏也是 untrusted，窗口内系统键盘永远不显示。
            flags |= VIRTUAL_DISPLAY_FLAG_TRUSTED
                    | VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP;
            if (Build.VERSION.SDK_INT >= 33) {
                flags |= VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED
                        | VIRTUAL_DISPLAY_FLAG_TOUCH_FEEDBACK_DISABLED;
            }
            if (Build.VERSION.SDK_INT >= 34) {
                flags |= VIRTUAL_DISPLAY_FLAG_OWN_FOCUS
                        | VIRTUAL_DISPLAY_FLAG_DEVICE_DISPLAY_GROUP;
            }
        }
        return flags;
    }

    /**
     * 系统签名但可能缺少部分特权权限时的 flags（普通安装 / 不在 priv-app）。
     *
     * @param secure         是否具备 CAPTURE_SECURE_VIDEO_OUTPUT
     * @param trusted        是否具备 ADD_TRUSTED_DISPLAY + INTERNAL_SYSTEM_WINDOW
     * @param alwaysUnlocked 是否具备 ADD_ALWAYS_UNLOCKED_DISPLAY
     */
    public static int getDisplayFlagForSystem(boolean secure, boolean trusted,
                                              boolean alwaysUnlocked) {
        UserMyLogUtils.logI(TAG, "MyUserService getDisplayFlagForSystem "
                + "secure=" + secure
                + "trusted=" + trusted
                + "alwaysUnlocked=" + alwaysUnlocked
        );
        int flags = baseFlags();
        if (secure) {
            flags |= DisplayManager.VIRTUAL_DISPLAY_FLAG_SECURE;
        }
        if (trusted && Build.VERSION.SDK_INT >= 31) {
            flags |= VIRTUAL_DISPLAY_FLAG_TRUSTED
                    | VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP;
            if (Build.VERSION.SDK_INT >= 33) {
                flags |= VIRTUAL_DISPLAY_FLAG_TOUCH_FEEDBACK_DISABLED;
                if (alwaysUnlocked) {
                    flags |= VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED;
                }
            }
            if (Build.VERSION.SDK_INT >= 34) {
                flags |= VIRTUAL_DISPLAY_FLAG_OWN_FOCUS
                        | VIRTUAL_DISPLAY_FLAG_DEVICE_DISPLAY_GROUP;
            }
        }
        return flags;
    }

    /**
     * 最小可创建组合：只保留“窗口自己承载内容 + 支持触摸 + 释放时清理任务”。
     *
     * <p>个别 ROM 会额外校验 {@code PUBLIC} 等 flag；前面的组合都失败时用它兜底，
     * 至少保证窗口能创建、APP 能被本 APP 启动（display owner 启动仍允许）。
     * 代价是其他应用无法向该屏启动 Activity，只作为最后降级。</p>
     */
    public static int getDisplayFlagMinimal() {
        UserMyLogUtils.logI(TAG, "MyUserService getDisplayFlagMinimal ");
        return VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                | VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH
                | VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL;
    }

    private static int baseFlags() {
        UserMyLogUtils.logI(TAG, "MyUserService baseFlags ");
        return VIRTUAL_DISPLAY_FLAG_PUBLIC
                | VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                | VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH
                | VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT
                | VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL;
    }
}
