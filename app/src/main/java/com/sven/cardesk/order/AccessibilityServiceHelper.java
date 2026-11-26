package com.sven.cardesk.order;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.annotation.SuppressLint;
import android.graphics.Rect;
import android.os.Build;
import android.os.Looper;
import android.util.SparseArray;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import com.google.gson.Gson;
import com.sven.cardesk.core.base.CommonLogUtils;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * 适用于 app_process / scrcpy 环境的 UI 节点获取工具
 * uiautomator dump /sdcard/view.xml
 * dumpsys window windows | grep -E "Window #|mFrame|mLastFrame" > /sdcard/view.txt
 * dumpsys activity top > /sdcard/view.txt
 * dumpsys window windows | grep -A 50 "Window #.*com.jryg.driver" > /sdcard/view.txt
 * dumpsys activity com.jryg.driver com.jryg.driver.activity.joinhome.YGAJoinedHomePageActivity --views > /sdcard/view.txt
 * dumpsys activity com.jryg.driver com.jryg.driver.activity.joinhome.YGAJoinedHomePageActivity -a > /sdcard/view.txt
 * dumpsys activity com.jryg.driver com.jryg.driver.activity.joinhome.YGAJoinedHomePageActivity -a > /sdcard/view.txt
 * dumpsys activity com.One.WoodenLetter.activitys.ToolsActivity -a > /sdcard/view.txt
 * dumpsys activity com.sven.mycar -a > /sdcard/view.txt
 * adb shell dumpsys window -a > /sdcard/view.txt
 * dumpsys activity top | grep -A 10 "View" > /sdcard/view.txt
 * dumpsys activity top | sed -n  com.jryg.driver.activity.joinhome.YGAJoinedHomePageActivity + "/,/^$/p' | sed -n '/View Hierarchy:/,/^$/p' > /sdcard/view.txt
 */
public class AccessibilityServiceHelper {
    private Object uiAutomation; // 实际上是 android.app.UiAutomation 实例
    private static volatile AccessibilityServiceHelper sInstance;
    private boolean lastKeyboardVisible = false;
    private int lastKeyboardVisibleDisplayId = 0;

    // UiAutomation.connect() 仅对 shell/root 调用者可用（在 CarPhoneExtention 中它运行于 Shizuku
    // adb server 内）。在普通应用进程中会抛异常，因此这里记住结果，后续回退到 OpenGL 截图 + OCR，
    // 而不是每次启动都重试/重复打日志。
    private volatile boolean connected = false;
    private volatile boolean initTried = false;

    /**
     * 无障碍窗口提供方。
     *
     * <p>普通 App 进程无法反射构造 {@code UiAutomation}（隐藏 API 拦截，会抛
     * {@code NoSuchMethodException}）；唯一受支持的方式是复用系统绑定到
     * {@link android.accessibilityservice.AccessibilityService} 的连接。由
     * OrderAccessibilityService 在 {@code onServiceConnected()} 时注册进来，
     * 这样本类在 App 进程里也能拿到所有 display 的窗口树。</p>
     */
    public interface WindowProvider {
        SparseArray<List<AccessibilityWindowInfo>> getWindowsOnAllDisplaysCompat();
    }

    private volatile WindowProvider windowProvider;

    public void attachWindowProvider(WindowProvider provider) {
        this.windowProvider = provider;
        CommonLogUtils.logI("AccessibilityServiceHelper attachWindowProvider from AccessibilityService");
    }

    public void detachWindowProvider(WindowProvider provider) {
        if (this.windowProvider == provider) {
            this.windowProvider = null;
            CommonLogUtils.logI("AccessibilityServiceHelper detachWindowProvider");
        }
    }

    /** 当前进程是否为 shell/root（只有这类进程才能反射构造 UiAutomation）。 */
    private static boolean isShellProcess() {
        int uid = android.os.Process.myUid();
        return uid == android.os.Process.ROOT_UID || uid == android.os.Process.SHELL_UID;
    }

    public static AccessibilityServiceHelper getInstance() {
        if (sInstance == null) {
            synchronized (AccessibilityServiceHelper.class) {
                if (sInstance == null) {
                    sInstance = new AccessibilityServiceHelper();
                }
            }
        }
        return sInstance;
    }

    public boolean init() {
        if (connected || windowProvider != null) {
            return true;
        }
        if (initTried) {
            // 之前的尝试已失败（例如不是 shell/root 调用者）；继续使用 OCR 方案。
            return false;
        }
        initTried = true;
        if (!isShellProcess()) {
            // 普通 App 进程无法通过反射连接 UiAutomation（隐藏 API 会直接抛
            // NoSuchMethodException），这里静默跳过，等待 OrderAccessibilityService
            // 通过 attachWindowProvider() 提供窗口树；没有服务时由 OCR 兜底。
            CommonLogUtils.i("AccessibilityServiceHelper 当前为普通 App 进程(uid="
                    + android.os.Process.myUid() + ")，不反射 UiAutomation，等待无障碍服务绑定");
            return false;
        }
        try {

            CommonLogUtils.i("AccessibilityServiceHelper init start");

            // 2. 实例化隐藏类 android.app.UiAutomationConnection
            Class<?> connClass = Class.forName("android.app.UiAutomationConnection");
            Object connection = connClass.getDeclaredConstructor().newInstance();

            // 3. 实例化 android.app.UiAutomation
            // 构造函数：UiAutomation(Looper looper, IUiAutomationConnection connection)
            Class<?> uiAutoClass = Class.forName("android.app.UiAutomation");
            Class<?> iConnClass = Class.forName("android.app.IUiAutomationConnection");
            Constructor<?> constructor = uiAutoClass.getDeclaredConstructor(Looper.class, iConnClass);
            constructor.setAccessible(true);
            Looper looper = Looper.myLooper();
            if (looper == null) {
                looper = Looper.getMainLooper();
            }
            if (looper == null) {
                CommonLogUtils.i("AccessibilityServiceHelper init skipped: no Looper in current process");
                return false;
            }
            uiAutomation = constructor.newInstance(looper, connection);
            CommonLogUtils.i("AccessibilityServiceHelper init uiAutomation=" + uiAutomation);
            // 4. 反射调用 connect() 建立 Binder 连接
            @SuppressLint("SoonBlockedPrivateApi")
            Method connectMethod = uiAutoClass.getDeclaredMethod("connect");
            connectMethod.setAccessible(true);
            connectMethod.invoke(uiAutomation);

            // 5. 配置 ServiceInfo，否则 getRootInActiveWindow() 会返回 null
            configureServiceInfo();


            try {
                CommonLogUtils.logI("AccessibilityServiceHelper startWatching start");
                // 获取内部接口的 Class 对象
                Class<?> listenerClass = Class.forName("android.app.UiAutomation$OnAccessibilityEventListener");

                // 动态代理：因为我们无法在代码里直接 implements 一个隐藏接口
                Object proxyListener = java.lang.reflect.Proxy.newProxyInstance(
                        listenerClass.getClassLoader(),
                        new Class<?>[]{listenerClass},
                        (proxy, method, args) -> {
                            try {
                                AccessibilityEvent event = (AccessibilityEvent) args[0];
                                handleAccessibilityEvent(event);
                            } catch (Throwable t) {
                                CommonLogUtils.i("AccessibilityServiceHelper startWatching error10=" + t);
                            }
                            return null;
                        }
                );
                CommonLogUtils.logI("AccessibilityServiceHelper startWatching start1");
                // 反射调用 setOnAccessibilityEventListener
                Method setListenerMethod = uiAutoClass.getMethod("setOnAccessibilityEventListener", listenerClass);
                CommonLogUtils.logI("AccessibilityServiceHelper startWatching start2");
                setListenerMethod.setAccessible(true);
                setListenerMethod.invoke(uiAutomation, proxyListener);
                CommonLogUtils.logI("AccessibilityServiceHelper startWatching 监听已成功注册");
            } catch (Exception e) {
                CommonLogUtils.logI("AccessibilityServiceHelper startWatching error=" + e);
            }

            CommonLogUtils.i("AccessibilityServiceHelper init end");
            connected = true;
            return true;
        } catch (Throwable e) {
            Throwable cause = (e instanceof java.lang.reflect.InvocationTargetException)
                    ? ((java.lang.reflect.InvocationTargetException) e).getTargetException()
                    : e.getCause();
            CommonLogUtils.i("AccessibilityServiceHelper init failed, UiAutomation unavailable"
                    + " (expected for non-shell apps); falling back to OCR. error=" + e
                    + ";cause=" + cause);
            uiAutomation = null;
            return false;
        }
    }

    public boolean isConnected() {
        return connected || windowProvider != null;
    }

    /**
     * 使用由 {@link android.accessibilityservice.AccessibilityService} 提供的 UiAutomation。
     *
     * <p>普通应用无法自行连接 {@code UiAutomationConnection}（该能力仅保留给 shell/root）；
     * 唯一受支持的方式是复用已绑定的 AccessibilityService 返回的实例。这里不执行反射
     * {@code connect()} 或重新配置 service info，因为该状态已由服务持有。</p>
     */
    public void attachUiAutomation(Object automation) {
        if (automation == null) {
            return;
        }
        this.uiAutomation = automation;
        this.connected = true;
        this.initTried = true;
        CommonLogUtils.logI("AccessibilityServiceHelper attachUiAutomation from AccessibilityService");
    }

    public void detachUiAutomation() {
        CommonLogUtils.i("AccessibilityServiceHelper 解除 UiAutomation 绑定");
        connected = false;
        uiAutomation = null;
    }

    public void configureServiceInfo() {
        try {
            CommonLogUtils.i("AccessibilityServiceHelper configureServiceInfo start");
            Method getServiceInfoMethod = uiAutomation.getClass().getDeclaredMethod("getServiceInfo");
            AccessibilityServiceInfo info = (AccessibilityServiceInfo) getServiceInfoMethod.invoke(uiAutomation);
            if (info == null) info = new AccessibilityServiceInfo();

//        // 关键权限标识：获取窗口内容、包含非重要视图、获取交互窗口
//        info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
//        info.flags |= AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
//        info.eventTypes = -1; // 全部事件
            // 1. 关键：模拟 TalkBack 行为
            info.feedbackType = AccessibilityServiceInfo.FEEDBACK_SPOKEN |
                    AccessibilityServiceInfo.FEEDBACK_HAPTIC;

            // 2. 强制要求：包含不重要视图 + 汇报 View ID + 获取交互窗口
            info.flags |= AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
            info.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
            info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            // 3. 监听所有事件，让 App 觉得你正在严密监控它
//            info.eventTypes = AccessibilityEvent.TYPES_ALL_MASK;
//            info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED |
//                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED;
//            info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED;
            info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    | AccessibilityEvent.TYPE_VIEW_FOCUSED;
//            info.notificationTimeout = 300;
            // 这个 AccessibilityEvent.TYPE_WINDOWS_CHANGED 不会触发回调；没有办法来监听键盘收起
//            info.eventTypes = AccessibilityEvent.TYPE_WINDOWS_CHANGED;

//            ArrayList<String> packageNameList = new ArrayList<>();
//            for (PhonePushVideoInfo item : RemoteAdbManager.getInstance().getPhonePushVideoInfoMap().values()) {
//                if (item.getPkgActName().startsWith("com.sdu.didi.psnger")) {
//                    packageNameList.add(item.getPkgActName());
//                }
//            }
//
//            info.packageNames = packageNameList.toArray(new String[0]);

            Method setServiceInfoMethod = uiAutomation.getClass().getDeclaredMethod("setServiceInfo", AccessibilityServiceInfo.class);
            setServiceInfoMethod.invoke(uiAutomation, info);
            CommonLogUtils.i("AccessibilityServiceHelper configureServiceInfo end");
        } catch (Throwable t) {
            CommonLogUtils.i("AccessibilityServiceHelper configureServiceInfo error=" + t);
        }
    }


    private static class KeyBroadCastRunnable implements Runnable {
        public int displayId = 0;

        @Override
        public void run() {
            sendToCarImeInputStatus(true, displayId);
            // 只有是接单APP；触发系统输入法的时候；才主动去弹出语音识别；
            PhonePushVideoInfo phonePushVideoInfo = RemoteAdbManager.getInstance().getPhonePushVideoInfoByDisplayId(displayId);
            if (phonePushVideoInfo != null) {
                RemoteRobotOrderHelper.getInstance().accessibilityPackageName = phonePushVideoInfo.getPkgActName();
                OpenGLRunner openGLRunner = phonePushVideoInfo.getOpenGLRunner();
                if (openGLRunner == null || !openGLRunner.isDriverApp) {
                    return;
                }
            }
            // 键盘弹出的时候；需要去检测获取一下robotOrder窗口信息；检测是不是需要输入手机尾号；
            // 需要延迟一点时间再去OCR；因为键盘弹出的时候，手机尾号可能还没显示出来；
            MyNewServer.mainHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    RemoteRobotOrderHelper.getInstance().getRobotWholePageInfoForAccessibility("accessibilityEvent_imeInput");
                }
            }, 1000);
        }
    }

    private final KeyBroadCastRunnable keyBroadCastRunnable = new KeyBroadCastRunnable();

    /**
     * 处理无障碍事件（窗口变化 / 输入法弹出）。
     *
     * <p>由 OrderAccessibilityService.onAccessibilityEvent 转发调用；普通 App 进程里
     * 没有 UiAutomation 监听器，这里是唯一的事件入口。</p>
     */
    public void handleAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) {
            return;
        }
        // 只监听窗口变化
        AccessibilityNodeInfo source = event.getSource();
        if (source == null) return;
        int eventType = event.getEventType();
        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                && eventType != AccessibilityEvent.TYPE_VIEW_FOCUSED) {
            return;
        }

        try {
            // ======================== 核心判断开始 ========================
            CharSequence pkgName = source.getPackageName();
            CharSequence classNameSeq = source.getClassName();
            String pkg = pkgName == null ? "" : pkgName.toString();
            String className = classNameSeq == null ? "" : classNameSeq.toString();
            int displayId = 0;


            boolean hasFocus = source.isFocused();
            boolean isShowing = source.isVisibleToUser();
            CommonLogUtils.i("AccessibilityServiceHelper pkg=" + pkg
                    + ";eventType=" + eventType
                    + ";className=" + className
                    + ";hasFocus=" + hasFocus
                    + ";isShowing=" + isShowing
            );

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                displayId = event.getDisplayId();
            } else {
                PhonePushVideoInfo phonePushVideoInfo = RemoteAdbManager.getInstance().getPhonePushVideoInfo(pkg);
                if (phonePushVideoInfo != null) {
                    displayId = phonePushVideoInfo.getDisplayId();
                } else {
                    PhonePushVideoInfo curPhonePushVideoInfo = RemoteAdbManager.getInstance().getCurPhonePushVideoInfo();
                    if (curPhonePushVideoInfo != null) {
                        displayId = curPhonePushVideoInfo.getDisplayId();
                    }
                }
            }

            // 系统输入法包名（所有手机/车机通用）
            boolean isInputMethodPkg = isImeInputPackageName(pkg);
            RemoteRobotOrderHelper.getInstance().accessibilityPackageName = pkg;
            // 三个条件满足一个 = 输入法窗口
            if (isInputMethodPkg) {
                if (isShowing) {
                    keyBroadCastRunnable.displayId = displayId;
                    MyNewServer.mainHandler.removeCallbacks(keyBroadCastRunnable);
                    MyNewServer.mainHandler.postDelayed(keyBroadCastRunnable, 300);
                }
            } else {
                if (pkg.startsWith("com.android")) {
                    return;
                }

                if (!RemoteAdbManager.getInstance().isDriverApp(pkg)) {
                    return;
                }

                Rect rootRect = new Rect();
                source.getBoundsInScreen(rootRect);
                if (rootRect.width() == 0 || rootRect.height() == 0) {
                    CommonLogUtils.logI("AccessibilityServiceHelper handleAccessibilityEvent rootRect is zero");
                    return;
                }
            }

        } finally {
            source.recycle();
        }
    }


//    public void detectKeyboardState(SparseArray<List<AccessibilityWindowInfo>> sparseArray) {
//        CommonLogUtils.logI("AccessibilityServiceHelper detectKeyboardState start");
//        boolean keyboardVisible = false;
//        int displayId = 0;
//        for (int i = 0; i < sparseArray.size(); i++) {
//            displayId = sparseArray.keyAt(i);
//            List<AccessibilityWindowInfo> windows = sparseArray.valueAt(i);
//            if (windows != null) {
//                for (AccessibilityWindowInfo window : windows) {
//                    if (window.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
//                        keyboardVisible = true;
//                        break;
//                    }
//                    AccessibilityNodeInfo root = window.getRoot();
//                    if (root != null && root.getPackageName() != null) {
//                        String pkg = root.getPackageName().toString();
//                        if (isImeInputPackageName(pkg)) {
//                            keyboardVisible = true;
//                            break;
//                        }
//                    }
//                }
//                if (keyboardVisible) {
//                    lastKeyboardVisibleDisplayId = displayId;
//                    break;
//                }
//            }
//        }
//        if (!lastKeyboardVisible && keyboardVisible) {
//            CommonLogUtils.logI("AccessibilityServiceHelper KeyboardMonitor 键盘弹出");
//            sendToCarImeInputStatus(true, displayId);
//        }
//
//        if (lastKeyboardVisible && !keyboardVisible) {
//            CommonLogUtils.logI("AccessibilityServiceHelper KeyboardMonitor 键盘关闭");
//            sendToCarImeInputStatus(false, lastKeyboardVisibleDisplayId);
//        }
//
//        lastKeyboardVisible = keyboardVisible;
//    }


    // 去获取robotOrder信息；这里不能完全信任；有些情况下；他获取不到行程的信息；他获取的只是页面的局部信息；导致判断出错；需要二次截图OCR识别确认；
    public MyRobotOrderBean checkAndGetRobotOrderWindowInfo(List<AccessibilityWindowInfo> nodeList, PhonePushVideoInfo phonePushVideoInfo, int fromType) {
        CommonLogUtils.logI("AccessibilityServiceHelper checkAndGetRobotOrderWindowInfo start fromType=" + fromType);
        if (phonePushVideoInfo == null) {
            return null;
        }
        int displayId = phonePushVideoInfo.getDisplayId();
        String pkgActName = phonePushVideoInfo.getPkgActName();
        if (nodeList == null) {
            return null;
        }
        ArrayList<MyRobotOrderRuleBean> myRobotOrderRuleBeans = RemoteAdbManager.getInstance().getMyRobotOrderRuleBeans();
        CommonLogUtils.i("AccessibilityServiceHelper checkAndGetRobotOrderWindowInfo nodeList size=" + nodeList.size());
        for (AccessibilityWindowInfo windowInfo : nodeList) {
            try {
                int type = windowInfo.getType();
                if (type != AccessibilityWindowInfo.TYPE_APPLICATION) {
                    CommonLogUtils.i("AccessibilityServiceHelper checkAndGetRobotOrderWindowInfo type is not TYPE_APPLICATION");
                    continue;
                }
                AccessibilityNodeInfo rootNode = windowInfo.getRoot();
                if (rootNode == null) {
                    CommonLogUtils.logI("AccessibilityServiceHelper checkAndGetRobotOrderWindowInfo rootNode is null");
                    continue;
                }
                CommonLogUtils.i("AccessibilityServiceHelper checkAndGetRobotOrderWindowInfo rootNode=" + rootNode);
                if (rootNode.getChildCount() <= 0) {
                    CommonLogUtils.logI("AccessibilityServiceHelper checkAndGetRobotOrderWindowInfo rootNode count=" + rootNode.getChildCount());
                    continue;
                }

                Rect rootRect = new Rect();
                rootNode.getBoundsInScreen(rootRect);

                String nodePackageName = rootNode.getPackageName().toString();
                int totalWidth = rootRect.width();
                int totalHeight = rootRect.width();
                if (totalWidth == 0 || totalHeight == 0) {
                    CommonLogUtils.logI("AccessibilityServiceHelper checkAndGetRobotOrderWindowInfo rootRect is zero");
                    continue;
                }

                List<NodeTextLineInfo> nodeTextInfoList = AccessibilityNodeUtils.extractSortedTexts(rootNode);
                CommonLogUtils.i("AccessibilityServiceHelper checkAndGetRobotOrderWindowInfo nodeTextInfoList size=" + nodeTextInfoList.size());
                if (nodeTextInfoList.size() < 4) {
                    CommonLogUtils.logI("AccessibilityServiceHelper checkAndGetRobotOrderWindowInfo nodeTextInfoList is empty");
                    continue;
                }
                rootNode.recycle();
                MyRobotOrderBean myRobotOrderBean = new MyRobotOrderBean();
                myRobotOrderBean.fromType = fromType;
                myRobotOrderBean.packageName = pkgActName;
                myRobotOrderBean.taxiPackageName = pkgActName;

                if (MyRobotOrderBean.isCapturePhoneNum(myRobotOrderBean.fromType)) {
                    // 获取手机尾号
                    for (NodeTextLineInfo nodeTextInfo : nodeTextInfoList) {
                        String lineText = nodeTextInfo.lineText;
                        CommonLogUtils.i("AccessibilityServiceHelper nodeTextInfoList text=" + lineText);
                        if (nodeTextInfo.list.isEmpty()) {
                            continue;
                        }
                        // 计算这一行最大的行高；
                        Rect lineMaxRect = new Rect();
                        for (NodeTextInfo lineItem : nodeTextInfo.list) {
                            if (lineMaxRect.height() < lineItem.rect.height()) {
                                lineMaxRect = lineItem.rect;
                            }
                        }
                        for (MyRobotOrderRuleBean robotOrderRuleBean : myRobotOrderRuleBeans) {
                            if (robotOrderRuleBean.type == CommonConstants.ORDER_ROBOT_TYPE_PHONE_NUMBER) {
                                CommonLogUtils.logI("AccessibilityServiceHelper getOrderPhoneNum lineText=" + lineText);
                                for (String ruleText : robotOrderRuleBean.ruleTexts) {
                                    for (NodeTextInfo lineItem : nodeTextInfo.list) {
                                        String itemTextStr = lineItem.text;
                                        Rect itemTextRect = lineItem.rect;
                                        if (MyRobotOrderHelper.isKeywordsInOrder(itemTextStr, ruleText)) {
                                            CommonLogUtils.logI("AccessibilityServiceHelper getOrderPhoneNum itemTextStr1=" + itemTextStr);
                                            // 二次确认一般不是同一个位置
                                            myRobotOrderBean.type = robotOrderRuleBean.type;
                                            myRobotOrderBean.mainTextStr = itemTextStr;
                                            myRobotOrderBean.mainTextRect = itemTextRect;
                                        }
                                    }
                                }
                                break;
                            }
                        }
                    }

                    if (myRobotOrderBean.type == CommonConstants.ORDER_ROBOT_TYPE_PHONE_NUMBER) {
                        for (NodeTextLineInfo nodeTextInfo : nodeTextInfoList) {
                            if (nodeTextInfo.list.isEmpty()) {
                                continue;
                            }
                            // 计算这一行最大的行高；
                            Rect lineMaxRect = new Rect();
                            for (NodeTextInfo lineItem : nodeTextInfo.list) {
                                if (lineMaxRect.height() < lineItem.rect.height()) {
                                    lineMaxRect = lineItem.rect;
                                }
                            }
                            for (NodeTextInfo textInfo : nodeTextInfo.list) {
                                String itemTextStr = textInfo.text;
                                try {
                                    int phoneNumTemp = Integer.parseInt(itemTextStr);
                                    if (itemTextStr.length() + myRobotOrderBean.robotTipStr.length() <= 2) {
                                        myRobotOrderBean.robotTipStr += phoneNumTemp;
                                    }
                                } catch (Throwable ignore) {
                                }
                                if (myRobotOrderBean.robotTipStr.length() == 2) {
                                    break;
                                }
                            }
                            if (myRobotOrderBean.robotTipStr.length() == 2) {
                                break;
                            }
                        }
                        if (myRobotOrderBean.robotTipStr.length() == 2) {
                            myRobotOrderBean.type = CommonConstants.ORDER_ROBOT_TYPE_PHONE_NUMBER;
                        } else {
                            myRobotOrderBean.robotTipStr = "-1";
                            for (NodeTextLineInfo nodeTextInfo : nodeTextInfoList) {
                                String lineText = nodeTextInfo.lineText;
                                CommonLogUtils.i("AccessibilityServiceHelper nodeTextInfoList text=" + lineText);
                                if (lineText.contains("位")) {
                                    if (lineText.contains("前")) {
                                        myRobotOrderBean.robotTipStr = "-1";
                                        return myRobotOrderBean;
                                    } else if (lineText.contains("后")) {
                                        myRobotOrderBean.robotTipStr = "-2";
                                        return myRobotOrderBean;
                                    }
                                }
                            }
                        }
                        CommonLogUtils.logI("AccessibilityServiceHelper checkAndGetRobotOrderWindowInfo end2");
                        return myRobotOrderBean;
                    }
                } else if (MyRobotOrderBean.isAgainCheck(myRobotOrderBean.fromType)) {
                    // 获取二次确认收车信息
                    for (NodeTextLineInfo nodeTextInfo : nodeTextInfoList) {
                        String text = nodeTextInfo.lineText;
                        CommonLogUtils.i("AccessibilityServiceHelper nodeTextInfoList text=" + text);
                        if (nodeTextInfo.list.isEmpty()) {
                            continue;
                        }
                        // 计算这一行最大的行高；
                        Rect lineMaxRect = new Rect();
                        for (NodeTextInfo lineItem : nodeTextInfo.list) {
                            if (lineMaxRect.height() < lineItem.rect.height()) {
                                lineMaxRect = lineItem.rect;
                            }
                        }
                        if (lineMaxRect.centerY() < totalHeight * 0.5) {
                            continue;
                        }
                        MyRobotOrderBean curRobotOrderBean = phonePushVideoInfo.getCurRobotOrderBean();
                        if (curRobotOrderBean != null && curRobotOrderBean.type == CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER) {
                            Rect mainTextRect = curRobotOrderBean.mainTextRect;
                            for (MyRobotOrderRuleBean robotOrderRuleBean : myRobotOrderRuleBeans) {
                                if (robotOrderRuleBean.type == CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER) {
                                    for (String ruleText : robotOrderRuleBean.ruleTexts) {
                                        for (NodeTextInfo lineItem : nodeTextInfo.list) {
                                            String itemTextStr = lineItem.text;
                                            Rect itemTextRect = lineItem.rect;
                                            if (MyRobotOrderHelper.isKeywordsInOrder(itemTextStr, ruleText)
                                                    && ((itemTextStr.length() - ruleText.length()) <= 3
                                                    || MyRobotOrderHelper.isKeywordsInOrder(itemTextStr, "自动" + ruleText)
                                                    || MyRobotOrderHelper.isKeywordsInOrder(itemTextStr, "继续" + ruleText)
                                                    || MyRobotOrderHelper.isKeywordsInOrder(itemTextStr, "仍要" + ruleText)
                                                    || MyRobotOrderHelper.isKeywordsInOrder(itemTextStr, "确定" + ruleText)
                                                    || MyRobotOrderHelper.isKeywordsInOrder(itemTextStr, "确认" + ruleText))
                                                    && !(itemTextStr.contains("收车费"))
                                            ) {
                                                CommonLogUtils.logI("AccessibilityServiceHelper getOrderAgainCloseListen itemTextStr=" + itemTextStr);
                                                // 二次确认一般不是同一个位置
                                                myRobotOrderBean.type = robotOrderRuleBean.type;
                                                myRobotOrderBean.mainTextStr = itemTextStr;
                                                myRobotOrderBean.mainTextRect = itemTextRect;
                                                CommonLogUtils.logI("AccessibilityServiceHelper checkAndGetRobotOrderWindowInfo end3");
                                                return myRobotOrderBean;
                                            }
                                            if (myRobotOrderBean.type >= 0) {
                                                break;
                                            }
                                        }
                                    }
                                    break;
                                }
                            }
                        }
                    }
                } else {
                    // 获取底部行程信息状态
                    for (NodeTextLineInfo nodeTextInfo : nodeTextInfoList) {
                        String text = nodeTextInfo.lineText;
                        CommonLogUtils.i("AccessibilityServiceHelper nodeTextInfoList text=" + text);
                        if (nodeTextInfo.list.isEmpty()) {
                            continue;
                        }
                        // 计算这一行最大的行高；
                        Rect lineMaxRect = new Rect();
                        for (NodeTextInfo lineItem : nodeTextInfo.list) {
                            if (lineMaxRect.height() < lineItem.rect.height()) {
                                lineMaxRect = lineItem.rect;
                            }
                        }
                        for (NodeTextInfo lineItem : nodeTextInfo.list) {
                            String itemTextStr = lineItem.text;
                            Rect itemTextRect = lineItem.rect;
                            if (lineMaxRect.centerY() <= totalHeight * 0.8) {
                                continue;
                            }
                            for (MyRobotOrderRuleBean robotOrderRuleBean : myRobotOrderRuleBeans) {
                                if (robotOrderRuleBean.type == CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER) {
                                    for (String ruleText : robotOrderRuleBean.ruleTexts) {
                                        if (MyRobotOrderHelper.isKeywordsInOrder(itemTextStr, ruleText)
                                                && (itemTextStr.length() - ruleText.length()) <= 3
                                                && !(itemTextStr.contains("收车费"))
                                        ) {
                                            CommonLogUtils.logI("AccessibilityServiceHelper getOrderBottomStatus itemTextStr=" + itemTextStr);
                                            myRobotOrderBean.type = robotOrderRuleBean.type;
                                            myRobotOrderBean.mainTextStr = itemTextStr;
                                            myRobotOrderBean.mainTextRect = new Rect(
                                                    itemTextRect.left,
                                                    lineMaxRect.top,
                                                    itemTextRect.right,
                                                    lineMaxRect.bottom
                                            );
                                            if (myRobotOrderBean.type == CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER) {
                                                // 听单中；重新计算；缩小范围，减少因为雷达动画引发的检测影响；
                                                Rect mainTextRect = myRobotOrderBean.mainTextRect;
                                                if (mainTextRect.width() > 0 && mainTextRect.height() > 0) {
                                                    int height1 = mainTextRect.height();
                                                    int width1 = mainTextRect.width();
                                                    int minSize = Math.min(
                                                            height1,
                                                            width1
                                                    );
                                                    myRobotOrderBean.mainTextRect = new Rect(
                                                            (int) (mainTextRect.right - minSize * 0.7f),
                                                            (int) (mainTextRect.top + height1 * 0.1f),
                                                            mainTextRect.right,
                                                            (int) (mainTextRect.bottom - height1 * 0.1f)
                                                    );
                                                }
                                            }
                                            CommonLogUtils.logI("AccessibilityServiceHelper checkAndGetRobotOrderWindowInfo end4");
                                            return myRobotOrderBean;
                                        }
                                    }
                                }
                            }
                        }

                        if (lineMaxRect.centerY() <= totalHeight * 0.85) {
                            continue;
                        }
                        // 兼容处理一些小众平台，只要底部有到达；都判定为ORDER_ROBOT_TYPE_CAR_ARRIVE_END_POS
                        for (NodeTextInfo lineItem : nodeTextInfo.list) {
                            if (lineItem.text.startsWith("到达")) {
                                // 通用匹配；适配一些小平台，文案不规则；包含达到，并且在页面中间；
                                myRobotOrderBean.type = CommonConstants.ORDER_ROBOT_TYPE_CAR_ARRIVE_END_POS;
                                myRobotOrderBean.mainTextStr = lineItem.text;
                                myRobotOrderBean.mainTextRect = new Rect(
                                        lineItem.rect.left,
                                        lineMaxRect.top,
                                        lineItem.rect.right,
                                        lineMaxRect.bottom
                                );
                                CommonLogUtils.logI("AccessibilityServiceHelper checkAndGetRobotOrderWindowInfo end5");
                                return myRobotOrderBean;
                            }
                        }
                    }


                    if (myRobotOrderBean.taxiPackageName.startsWith("com.sdu.didi.gsui")) {
                        // 判断是否是提示订单还是抢单，统一交给OCR来识别判断；
                        myRobotOrderBean.type = -1;
                        return myRobotOrderBean;
                    }

                }
            } catch (Throwable t) {
                CommonLogUtils.logI("AccessibilityServiceHelper checkAndGetRobotOrderWindowInfo error=" + t);
            }
        }
        CommonLogUtils.logI("AccessibilityServiceHelper checkAndGetRobotOrderWindowInfo end9");
        return null;
    }

    private static void sendToCarImeInputStatus(Boolean imeInputShowing, int displayId) {
        MyRobotOrderBean myRobotOrderBean = new MyRobotOrderBean();
        if (imeInputShowing) {
            myRobotOrderBean.type = CommonConstants.ORDER_ROBOT_TYPE_IME_INPUT_SHOW;
        } else {
            myRobotOrderBean.type = CommonConstants.ORDER_ROBOT_TYPE_IME_INPUT_HIDE;
        }
        myRobotOrderBean.displayId = displayId;
        String jsonStr = new Gson().toJson(myRobotOrderBean);
        CommonLogUtils.logI("AccessibilityServiceHelper sendToCarImeInputStatus imeInputShowing=" + imeInputShowing);
        RemoteAdbManager.getInstance().sendStatusDataToOthers("ACTION_ROBOT_ORDER_WINDOW_INFO", jsonStr);
    }

    private Method getWindowsOnAllDisplaysMethod;

    public List<AccessibilityWindowInfo> getRootNodeByDisplayId(int displayId) {
        SparseArray<List<AccessibilityWindowInfo>> sparseArray = queryWindowsOnAllDisplays();
        if (sparseArray == null || sparseArray.size() == 0) {
            return null;
        }
        return sparseArray.get(displayId);
    }


    public SparseArray<List<AccessibilityWindowInfo>> getAllAccessibilityWindow() {
        return queryWindowsOnAllDisplays();
    }

    /**
     * 优先复用 AccessibilityService 提供的窗口树；只有 shell 进程里的
     * UiAutomation 兜底路径才会走反射。
     */
    private SparseArray<List<AccessibilityWindowInfo>> queryWindowsOnAllDisplays() {
        WindowProvider provider = windowProvider;
        if (provider != null) {
            try {
                SparseArray<List<AccessibilityWindowInfo>> windows =
                        provider.getWindowsOnAllDisplaysCompat();
                if (windows == null || windows.size() == 0) {
                    // 已绑定无障碍服务但当前没有可交互窗口：返回 null，
                    // 交给 RemoteRobotOrderHelper 回退到 OpenGL 截图 + OCR。
                    CommonLogUtils.i("AccessibilityServiceHelper queryWindowsOnAllDisplays empty");
                    return null;
                }
                return windows;
            } catch (Throwable t) {
                CommonLogUtils.i("AccessibilityServiceHelper queryWindowsOnAllDisplays provider error=" + t);
            }
        }
        if (!connected || uiAutomation == null) {
            // 没有无障碍桥接：RemoteRobotOrderHelper 会回退到 OpenGL 截图 + OCR。
            return null;
        }
        try {
            // 1. 获取所有窗口
            if (getWindowsOnAllDisplaysMethod == null) {
                getWindowsOnAllDisplaysMethod = uiAutomation.getClass().getMethod("getWindowsOnAllDisplays");
            }
            SparseArray<List<AccessibilityWindowInfo>> sparseArray = (SparseArray<List<AccessibilityWindowInfo>>) getWindowsOnAllDisplaysMethod.invoke(uiAutomation);
            CommonLogUtils.i("AccessibilityServiceHelper queryWindowsOnAllDisplays sparseArray=" + sparseArray);
            if (sparseArray == null || sparseArray.size() == 0) {
                return null;
            }
            return sparseArray;
        } catch (Exception e) {
            CommonLogUtils.i("AccessibilityServiceHelper queryWindowsOnAllDisplays error=" + e);
        }
        CommonLogUtils.i("AccessibilityServiceHelper queryWindowsOnAllDisplays null");
        return null;
    }


    public void release() {
        CommonLogUtils.i("AccessibilityServiceHelper 开始释放无障碍连接");
        try {
            if (uiAutomation != null) {
                Method disconnectMethod = uiAutomation.getClass().getDeclaredMethod("disconnect");
                disconnectMethod.invoke(uiAutomation);
            }
        } catch (Exception ignored) {
            CommonLogUtils.i("AccessibilityServiceHelper release error=" + ignored);
        }
    }


    private boolean isImeInputPackageName(String pkg) {
        boolean isInputMethodPkg =
                // 系统原生输入法
                pkg.contains("com.android.inputmethod")
                        || pkg.contains("com.google.android.inputmethod.latin")

                        // 微信键盘（你要的）
                        || pkg.contains("com.tencent.wetype")
                        || pkg.contains("com.tencent.qqpinyin")

                        // 搜狗输入法
                        || pkg.contains("com.sohu.inputmethod.sogou")

                        // 百度输入法
                        || pkg.contains("com.baidu.input")

                        // 讯飞输入法
                        || pkg.contains("com.iflytek.inputmethod")

                        // 豆包输入法
                        || pkg.contains("com.bytedance.android.doubaoime")

                        // 三星输入法
                        || pkg.contains("com.sec.android.inputmethod")

                        // 华为小艺输入法
                        || pkg.contains("com.huawei.ime")
                        || pkg.contains("com.huawei.hwinputmethod")

                        // 小米/红米输入法
                        || pkg.contains("com.miui.inputmethod")
                        || pkg.contains("com.xiaomi.ime")

                        // OPPO / vivo 输入法
                        || pkg.contains("com.coloros.inputmethod")
                        || pkg.contains("com.vivo.ime")
                        || pkg.contains("com.iqoo.ime")

                        // 魅族输入法
                        || pkg.contains("com.meizu.flyme.inputmethod")

                        // 金立/乐视/努比亚等小众
                        || pkg.contains("com.gionee.inputmethod")
                        || pkg.contains("com.letv.inputmethod")

                        // 腾讯/其他第三方
                        || pkg.contains("com.tencent.inputmethod.qqinput")

                        || pkg.contains("com.cootek.smartinput5")

                        // 【终极兜底】所有输入法都包含这个关键字
                        || pkg.contains("inputmethod")
//                        || pkg.contains("ime")
                ;
        return isInputMethodPkg;
    }

}