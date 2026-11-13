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

    /**
     * 使用调用方显式指定的 VirtualDisplay flags 创建虚拟屏。
     *
     * <p>只有运行在 root/system 身份下的 MySuperServer 才会使用调用方传入的
     * SECURE / TRUSTED 等特权 flag；shell 身份会自动降级为普通 flags。</p>
     */
    int createVirtualDisplayWithFlags(in String name, in int width, in int height,
                                      in int dpi, in Surface surface, in int flags) = 11;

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
}
