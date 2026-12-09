package com.sven.cardesk.userservice;

import android.content.Intent;
import android.os.IBinder;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import com.sven.cardesk.userservice.MyDisplayInfo;

/**
 * APP 定义的 UserService 接口。
 *
 * <p>实现类位于 APP APK 中，由 MySuperServer 进程通过 UserService.create
 * 加载并实例化，因此方法以 MySuperServer 的身份（shell/root）执行。</p>
 */
interface IMyUserService {

    /** Shizuku 兼容的保留销毁事务码。 */
    void destroy() = 16777114;

    int getUid() = 1;

    String execShell(in String command) = 2;

    /**
     * 在指定 display 上启动 Activity。
     */
    boolean startActivity(in Intent intent, in int displayId) = 3;

    /**
     * 在 MySuperServer 进程中创建 VirtualDisplay，并渲染到 APP 传入的 Surface。
     *
     * @return displayId；失败返回 -1。
     */
    int createVirtualDisplay(in String name, in int width, in int height,
                             in int dpi, in Surface surface) = 4;

    void releaseVirtualDisplay(in int displayId) = 5;

    /** 调整 superServer 进程中的 VirtualDisplay 尺寸。 */
    void resizeVirtualDisplay(in int displayId, in int width, in int height, in int dpi) = 6;

    /** 切换 superServer 进程中的 VirtualDisplay 输出 Surface。 */
    void setVirtualDisplaySurface(in int displayId, in Surface surface) = 7;

    /** APP 进程 Binder，用于 APP 异常退出时自动释放其创建的所有 VirtualDisplay。 */
    void attachAppBinder(in IBinder appBinder) = 8;

    /**
     * 在 superServer shell 进程中设置 displayId 并注入触摸事件。
     *
     * @return 系统 InputDispatcher 的真实注入结果；false 表示事件被丢弃。
     */
    boolean injectTouch(in MotionEvent event, in int displayId) = 9;

    /**
     * 在 superServer shell 进程中设置 displayId 并注入按键事件。
     *
     * @return 系统 InputDispatcher 的真实注入结果；false 表示事件被丢弃。
     */
    boolean injectKey(in KeyEvent event, in int displayId) = 10;


    /**
     * 注册窗口正在承载的第三方 APP，供服务端监听其进程是否被系统回收。
     */
    void registerWindowApp(in String packageName,in int userId, in int displayId) = 12;

    /** 窗口关闭 / 切换应用时注销。 */
    void unregisterWindowApp(in int displayId) = 13;

    MyDisplayInfo getDiaplayInfo(in int displayId) = 14;

    /**
     * 在 MySuperServer 的 shell 进程中写入系统剪贴板。
     *
     * Flutter / WebView 输入框无法通过无障碍 ACTION_SET_TEXT 写入中文，
     * 需要 APP 侧执行 ACTION_PASTE 或注入 KEYCODE_PASTE；shell 进程不受
     * Android 10+ “后台应用不能访问剪贴板”的前台焦点限制。
     */
    boolean setClipboardText(in String text) = 15;

    /**
     * 指定 display 当前最上层获得焦点的 Activity，格式 `packageName/className`。
     *
     * 用于语音“打乘客电话”延迟判断是否已经进入拨号 / 通话 Activity，不依赖 OCR。
     */
    String getTopActivity(in int displayId) = 16;

    /**
     * 参考 CarPhoneExtention 的 NEW_PARAM_CAR_IME_INPUT，用 shell 的 adb `input`
     * 命令向目标 display 输入文本，全部任务在 UserService 内单线程串行执行。
     *
     * text 非空：
     * - keyCode == -2 且全为 ASCII：`input -d <displayId> text <text>`；
     * - 其它：写剪贴板后 `input -d <displayId> keyevent 279`。
     * text 为空且 keyCode >= 0：`input -d <displayId> keyevent <keyCode>`。
     *
     * @return 任务是否已成功加入输入队列。
     */
    boolean keyboardInput(in String text, in int keyCode, in int displayId) = 17;

    /**
     * 在 MySuperServer 的 root / shell 进程中注册 / 注销全局媒体键监听。
     *
     * 普通安装的 APP 没有 SET_MEDIA_KEY_LISTENER 签名权限，但 shell(2000)
     * 与 root(0) 有这个权限，因此由 UserService 代为监听方向盘上下一曲。
     *
     * @return 是否成功注册 / 注销。
     */
    boolean setMediaKeyRoutingEnabled(
            boolean enabled,
            boolean voiceEnabled,
            boolean orderAssistantEnabled) = 18;
}
