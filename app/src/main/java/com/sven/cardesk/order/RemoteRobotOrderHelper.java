package com.sven.cardesk.order;

import android.os.Build;
import android.os.SharedMemory;
import android.text.TextUtils;
import android.util.SparseArray;
import android.view.accessibility.AccessibilityWindowInfo;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.sven.cardesk.core.base.CommonCastUtils;
import com.sven.cardesk.core.base.CommonLogUtils;
import com.sven.cardesk.core.base.Dispatcher;
import com.sven.cardesk.core.base.NamedRunnable;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;

public class RemoteRobotOrderHelper {
    private PhonePushVideoInfo curRobotOrderPhonePushVideoInfo;
    // 主要用于自动点击确认按钮，当窗口还有【休息】和【继续接单】的时候，可以双击下一曲自动确认；
    private PhonePushVideoInfo autoConfirmPhonePushVideoInfo;
    private static volatile RemoteRobotOrderHelper sInstance;
    public boolean isRobotOrderOpen = false;
    public String robotOrderDisablePackageNames = "";

    public static RemoteRobotOrderHelper getInstance() {
        if (sInstance == null) {
            synchronized (RemoteRobotOrderHelper.class) {
                if (sInstance == null) {
                    sInstance = new RemoteRobotOrderHelper();
                }
            }
        }
        return sInstance;
    }


    public String getCurRobotOrderPackageName() {
        if (curRobotOrderPhonePushVideoInfo != null) {
            return curRobotOrderPhonePushVideoInfo.getPkgActName();
        }
        return null;
    }

    public PhonePushVideoInfo getCurRobotOrderInfo() {
        return curRobotOrderPhonePushVideoInfo;
    }


    private long lastDelayTime = 0L;
    public String accessibilityPackageName = "";
//    private final Runnable mRunnable = new Runnable() {
//        private String accessibilityType = "PhoneNum";
//
//        public void setAccessibilityType(String accessibilityType) {
//            this.accessibilityType = accessibilityType;
//        }
//
//        @Override
//        public void run() {
//            try {
//                PhonePushVideoInfo curRobotPhonePushVideoInfo = curRobotOrderPhonePushVideoInfo;
//                if (curRobotPhonePushVideoInfo != null) {
//                    // 获取手机尾号；系统输入法弹出的时候触发；只通过无障碍服务检测全屏获取手机尾号；
//                    SparseArray<List<AccessibilityWindowInfo>> allAccessibilityWindow = AccessibilityServiceHelper.getInstance().getAllAccessibilityWindow();
//                    if (allAccessibilityWindow == null) {
//                        return;
//                    }
//                    String packageName = curRobotPhonePushVideoInfo.getPkgActName();
//                    int displayId = curRobotPhonePushVideoInfo.getDisplayId();
//                    CommonLogUtils.logI("RemoteRobotOrderHelper getRobotWholePageInfoForAccessibility getPhoneNum pkgActName=" + packageName);
//                    List<AccessibilityWindowInfo> accessibilityWindowInfos = allAccessibilityWindow.get(displayId);
//                    MyRobotOrderBean myRobotOrderBean = AccessibilityServiceHelper.getInstance()
//                            .checkAndGetRobotOrderWindowInfo(accessibilityWindowInfos, curRobotPhonePushVideoInfo, 3);
//                    if (myRobotOrderBean != null && myRobotOrderBean.type > 0) {
//                        dealWithMyRobotOrderBean(myRobotOrderBean);
//                    }
//                } else {
//                    // 无障碍服务检测到页面发生了变化；可能是行程变化；
//                    // 页面变化了；去底部截图更新行程状态；（统一采用底部截图OCR方式，因为底部按钮很多APP会被限制无障碍服务获取，导致无法检测到）
//                    String packageName = accessibilityPackageName;
//                    if (!TextUtils.isEmpty(packageName)) {
//                        PhonePushVideoInfo phonePushVideoInfo = RemoteAdbManager.getInstance().getPhonePushVideoInfo(packageName);
//                        if (phonePushVideoInfo == null) {
//                            phonePushVideoInfo = RemoteAdbManager.getInstance().getPhonePushVideoInfo(CommonConstants.CAST_MAIN_WINDOW_UUID);
//                        }
//                        if (phonePushVideoInfo != null && phonePushVideoInfo.getOpenGLRunner() != null) {
//                            OpenGLRunner openGLRunner = phonePushVideoInfo.getOpenGLRunner();
//                            CommonLogUtils.logI("RemoteRobotOrderHelper getRobotWholePageInfoForAccessibility captureOrderBottom pkgActName=" + packageName);
//                            openGLRunner.captureBottomOrderPageInfoByDelay(500);
//                        }
//                    }
//                }
//            } catch (Throwable t) {
//                CommonLogUtils.logI("RemoteRobotOrderHelper getRobotWholePageInfoForAccessibility error10=" + t);
//            }
//        }
//    };

    // delayTime 单位是秒 获取全屏截图整个屏幕的信息；专门是无障碍服务捕获页面变化的时候去解析页面信息
    public void getRobotWholePageInfoForAccessibility(String type) {
        CommonLogUtils.logI("RemoteRobotOrderHelper getRobotWholePageInfoForAccessibility type=" + type);
        if (type.startsWith("accessibilityEvent_normal")) {
            // 普通的无障碍检测到页面变化；检测页面底部变化；
//            if (!TextUtils.isEmpty(accessibilityPackageName)) {
//                PhonePushVideoInfo phonePushVideoInfo = RemoteAdbManager.getInstance().getPhonePushVideoInfo(accessibilityPackageName);
//                if (phonePushVideoInfo == null) {
//                    phonePushVideoInfo = RemoteAdbManager.getInstance().getPhonePushVideoInfo(CommonConstants.CAST_MAIN_WINDOW_UUID);
//                }
//                if (phonePushVideoInfo != null && phonePushVideoInfo.getOpenGLRunner() != null) {
//                    OpenGLRunner openGLRunner = phonePushVideoInfo.getOpenGLRunner();
//                    CommonLogUtils.logI("RemoteRobotOrderHelper getRobotWholePageInfoForAccessibility captureOrderBottom pkgActName=" + accessibilityPackageName);
//                    openGLRunner.captureBottomOrderPageInfoByDelay();
//                }
//            }
        } else if (type.startsWith("accessibilityEvent_imeInput")) {
            // 键盘弹出，判断是否需要输入手机尾号；
            PhonePushVideoInfo robotOrderInfo = curRobotOrderPhonePushVideoInfo;
            if (robotOrderInfo != null) {
                CommonLogUtils.logI("RemoteRobotOrderHelper getRobotWholePageInfoForAccessibility getPhoneNum pkgActName=" + robotOrderInfo.getPkgActName());
                checkAndCaptureOrderPageInfo(robotOrderInfo, false, MyRobotOrderBean.ORDER_ROBOT_FROM_TYPE_PHONE_NUMBER);
            }
        }
    }


//    // 截图整个页面的来获取页面的消息；一般车机主动触发；和需要获取手机尾号的时候；
//    public void checkAndSendForWholePageInfo(PhonePushVideoInfo phonePushVideoInfo, boolean isNeedAutoClick) {
//        if (phonePushVideoInfo == null) {
//            return;
//        }
//        SparseArray<List<AccessibilityWindowInfo>> allAccessibilityWindow = AccessibilityServiceHelper.getInstance().getAllAccessibilityWindow();
//        if (allAccessibilityWindow == null) {
//            return;
//        }
//        String packageName = phonePushVideoInfo.getPkgActName();
//        int displayId = phonePushVideoInfo.getDisplayId();
//        CommonLogUtils.logI("RemoteRobotOrderHelper checkAndSendForWholePageInfo pkgActName=" + packageName + ";isNeedAutoClick=" + isNeedAutoClick);
//        List<AccessibilityWindowInfo> accessibilityWindowInfos = allAccessibilityWindow.get(displayId);
//        int fromType = 11;
//        if (isNeedAutoClick) {
//            fromType = 111;
//        }
//        MyRobotOrderBean myRobotOrderBean = AccessibilityServiceHelper.getInstance()
//                .checkAndGetRobotOrderWindowInfo(accessibilityWindowInfos, phonePushVideoInfo, fromType);
//        if (myRobotOrderBean != null && myRobotOrderBean.type > 0) {
//            dealWithMyRobotOrderBean(myRobotOrderBean);
//        } else {
//            OpenGLRunner.CaptureCallback captureCallback = new OpenGLRunner.CaptureCallback() {
//                @Override
//                public void onCaptured(SharedMemory sharedMemory, int width, int height) {
//                    if (sharedMemory == null) {
//                        CommonLogUtils.logI("RemoteRobotOrderHelper screenShotByOpenGL sharedMemory is null");
//                        return;
//                    }
//                    int fromType = 1;
//                    if (isNeedAutoClick) {
//                        fromType = 111;
//                    }
////                    MyCommonUtils.performSaveImage(bitmap, "robotOrder", "robot_order_screenshot_whole.jpg");
//                    sendBitmapToPhone4OCR(phonePushVideoInfo, fromType, sharedMemory, width, height);
//                }
//            };
//            SurfaceEncoder surfaceEncoder = phonePushVideoInfo.getSurfaceEncoder();
//            if (surfaceEncoder != null) {
//                surfaceEncoder.getCaptureByteBuffer(captureCallback);
//            } else {
//                PhoneWholeStartAppHelper.startCaptureScreen(packageName, captureCallback);
//            }
//        }
//    }


    // 获取订单页面的底部的页面信息；
//    public void checkAndSendForBottomRoiChanged(PhonePushVideoInfo phonePushVideoInfo, boolean isNeedAutoClick) {
//        if (phonePushVideoInfo == null) {
//            return;
//        }
//        String pkgActName = phonePushVideoInfo.getPkgActName();
//        int displayId = phonePushVideoInfo.getDisplayId();
//        if (displayId < 0) {
//            return;
//        }
//        if (TextUtils.isEmpty(pkgActName)) {
//            return;
//        }
//        CommonLogUtils.logI("RemoteRobotOrderHelper checkAndSendForBottomRoiChanged pkgActName=" + pkgActName + ";isNeedAutoClick=" + isNeedAutoClick);
//        Dispatcher.with().enqueue(new NamedRunnable("RemoteRobotOrderHelper_checkAndSendForBottomRoiChanged") {
//            @Override
//            protected void execute() throws Exception {
//                int fromType = 10;
//                if (isNeedAutoClick) {
//                    fromType = 100;
//                }
//                MyRobotOrderBean myRobotOrderBean = null;
//                SparseArray<List<AccessibilityWindowInfo>> allAccessibilityWindow = AccessibilityServiceHelper.getInstance().getAllAccessibilityWindow();
//                if (allAccessibilityWindow != null) {
//                    List<AccessibilityWindowInfo> accessibilityWindowInfos = allAccessibilityWindow.get(displayId);
//                    myRobotOrderBean = AccessibilityServiceHelper.getInstance()
//                            .checkAndGetRobotOrderWindowInfo(accessibilityWindowInfos, phonePushVideoInfo, fromType);
//                }
//
//                if (myRobotOrderBean != null && myRobotOrderBean.type > 0) {
//                    dealWithMyRobotOrderBean(myRobotOrderBean);
//                } else {
//                    OpenGLRunner.CaptureCallback captureCallback = new OpenGLRunner.CaptureCallback() {
//                        @Override
//                        public void onCaptured(SharedMemory sharedMemory, int width, int height) {
//                            int fromTypeTemp = 0;
//                            if (isNeedAutoClick) {
//                                fromTypeTemp = 100;
//                            }
////                            MyCommonUtils.performSaveImage(bitmap, "robotOrder", "robot_order_screenshot_bottom.jpg");
//                            RemoteRobotOrderHelper.getInstance().sendBitmapToPhone4OCR(phonePushVideoInfo, fromTypeTemp, sharedMemory, width, height);
//                        }
//                    };
//                    SurfaceEncoder surfaceEncoder = phonePushVideoInfo.getSurfaceEncoder();
//                    if (surfaceEncoder != null) {
//                        surfaceEncoder.getCaptureForBottomRioHash(captureCallback);
//                    } else {
//                        PhoneWholeStartAppHelper.getCaptureForBottomRioHash(pkgActName, captureCallback);
//                    }
//                }
//            }
//        });
//    }


//    // 获取订单页面的顶部的页面信息；（获取行程距离目的地的剩余距离）
//    public void checkAndSendRobotOrderDistanceInfo(PhonePushVideoInfo phonePushVideoInfo) {
//        if (phonePushVideoInfo == null) {
//            return;
//        }
//        String pkgActName = phonePushVideoInfo.getPkgActName();
//        int displayId = phonePushVideoInfo.getDisplayId();
//        MyRobotOrderBean curRobotOrderBean = phonePushVideoInfo.getCurRobotOrderBean();
//        if (displayId < 0) {
//            return;
//        }
//        if (TextUtils.isEmpty(pkgActName)) {
//            return;
//        }
//        if (curRobotOrderBean != null && curRobotOrderBean.type == CommonConstants.ORDER_ROBOT_TYPE_CAR_ARRIVE_END_POS) {
//            // 只有去送乘客的到终点的时候；才去获取行程剩余距离；
//            CommonLogUtils.logI("RemoteRobotOrderHelper checkAndSendRobotOrderDistanceInfo pkgActName=" + pkgActName);
//            Dispatcher.with().enqueue(new NamedRunnable("RemoteRobotOrderHelper_checkAndSendForBottomRoiChanged") {
//                @Override
//                protected void execute() throws Exception {
//                    SparseArray<List<AccessibilityWindowInfo>> allAccessibilityWindow = AccessibilityServiceHelper.getInstance().getAllAccessibilityWindow();
//                    if (allAccessibilityWindow == null) {
//                        return;
//                    }
//                    List<AccessibilityWindowInfo> accessibilityWindowInfos = allAccessibilityWindow.get(displayId);
//                    MyRobotOrderBean myRobotOrderBean = AccessibilityServiceHelper.getInstance()
//                            .checkAndGetRobotOrderWindowInfo(accessibilityWindowInfos, phonePushVideoInfo, 12);
//                    if (myRobotOrderBean != null && myRobotOrderBean.type > 0) {
//                        dealWithMyRobotOrderBean(myRobotOrderBean);
//                    } else {
//                        OpenGLRunner.CaptureCallback captureCallback = new OpenGLRunner.CaptureCallback() {
//                            @Override
//                            public void onCaptured(SharedMemory sharedMemory, int width, int height) {

    /// /                            MyCommonUtils.performSaveImage(bitmap, "robotOrder", "robot_order_screenshot_top.jpg");
//                                RemoteRobotOrderHelper.getInstance().sendBitmapToPhone4OCR(phonePushVideoInfo, 2, sharedMemory, width, height);
//                            }
//                        };
//                        SurfaceEncoder surfaceEncoder = phonePushVideoInfo.getSurfaceEncoder();
//                        if (surfaceEncoder != null) {
//                            surfaceEncoder.getCaptureForTopRioHash(captureCallback);
//                        } else {
//                            PhoneWholeStartAppHelper.getCaptureForTopRioHash(pkgActName, captureCallback);
//                        }
//                    }
//                }
//            });
//        }
//    }

    // 获取订单页面的获取行程页面信息；
    // fromType 类型： 0-获取底部信息；1-获取整个屏幕手机尾号或者二次确认弹窗；2-获取行程剩余时间；
    public void checkAndCaptureOrderPageInfo(PhonePushVideoInfo phonePushVideoInfo, boolean isNeedAutoClick, int fromType) {
        if (phonePushVideoInfo == null) {
            return;
        }
        String pkgActName = phonePushVideoInfo.getPkgActName();
        int displayId = phonePushVideoInfo.getDisplayId();
        if (displayId < 0) {
            return;
        }

        OpenGLRunner openGLRunner = phonePushVideoInfo.getOpenGLRunner();
        if (openGLRunner != null && (!openGLRunner.isDriverApp || !isRobotOrderOpen)) {
            return;
        }
        if (TextUtils.isEmpty(pkgActName)) {
            return;
        }
//        if (MyRobotOrderBean.isOrderDistance(fromType)) {
//            // 获取行程剩余距离；当前不是前往终点的状态；不去截图获取页面信息；
//            MyRobotOrderBean curRobotOrderBean = phonePushVideoInfo.getCurRobotOrderBean();
//            if (curRobotOrderBean == null || curRobotOrderBean.type != CommonConstants.ORDER_ROBOT_TYPE_CAR_ARRIVE_END_POS) {
//                return;
//            }
//        }
        CommonLogUtils.logI("RemoteRobotOrderHelper checkAndCaptureOrderPageInfo fromType=" + fromType + ";pkgActName=" + pkgActName + ";isNeedAutoClick=" + isNeedAutoClick);
        Dispatcher.with().enqueue(new NamedRunnable("RemoteRobotOrderHelper_checkAndCaptureOrderPageInfo") {
            @Override
            protected void execute() throws Exception {
                MyRobotOrderBean myRobotOrderBean = null;
                if (!MyRobotOrderBean.isCaptureBottomRioHash(fromType)) {
                    SparseArray<List<AccessibilityWindowInfo>> allAccessibilityWindow = AccessibilityServiceHelper.getInstance().getAllAccessibilityWindow();
                    if (allAccessibilityWindow != null) {
                        List<AccessibilityWindowInfo> accessibilityWindowInfos = allAccessibilityWindow.get(displayId);
                        myRobotOrderBean = AccessibilityServiceHelper.getInstance()
                                .checkAndGetRobotOrderWindowInfo(accessibilityWindowInfos, phonePushVideoInfo, fromType);
                    }
                }
                if (myRobotOrderBean != null && myRobotOrderBean.type > 0) {
                    myRobotOrderBean.pixRioHash = phonePushVideoInfo.getOpenGLRunner().getCurrentPixRioHash();
                    if (myRobotOrderBean.fromType < 10) {
                        myRobotOrderBean.fromType = myRobotOrderBean.fromType + 10;
                    }
                    if (isNeedAutoClick && myRobotOrderBean.fromType < 100) {
                        myRobotOrderBean.fromType = myRobotOrderBean.fromType + 100;
                    }
                    myRobotOrderBean.captureTime = System.currentTimeMillis();
                    dealWithMyRobotOrderBean(myRobotOrderBean);
                } else {
                    OpenGLRunner.CaptureCallback captureCallback = new OpenGLRunner.CaptureCallback() {
                        @Override
                        public void onCaptured(SharedMemory sharedMemory, int width, int height, float capturePosY, float captureHeight, float pixRioHash) {
                            int fromTypeTemp = fromType;
                            if (isNeedAutoClick) {
                                fromTypeTemp = fromTypeTemp + 100;
                            }
//                            MyCommonUtils.performSaveImage(bitmap, "robotOrder", "robot_order_screenshot_bottom.jpg");
                            RemoteRobotOrderHelper.getInstance().sendBitmapToPhone4OCR(phonePushVideoInfo,
                                    fromTypeTemp, sharedMemory,
                                    width, height,
                                    capturePosY,
                                    captureHeight,
                                    pixRioHash);
                        }
                    };
                    OpenGLRunner openGLRunner = phonePushVideoInfo.getOpenGLRunner();
                    if (openGLRunner != null) {
                        openGLRunner.requestCapture(fromType, captureCallback);
                    }
                }
            }
        });
    }

    // 发送图片给手机端做OCR识别；
    public void sendBitmapToPhone4OCR(PhonePushVideoInfo phonePushVideoInfo,
                                      int fromType, SharedMemory sharedMemory,
                                      int bitmapWidth, int bitmapHeight,
                                      float capturePosY, float captureHeight,
                                      float pixRioHash) {
        Dispatcher.with().enqueue(new NamedRunnable("RemoteRobotOrderHelper_sendBitmapToPhone4OCR") {
            @Override
            protected void execute() throws Exception {
                try {
//                    MyCommonUtils.performSaveImage(bitmap, "robotOrder", "robot_order_screenshot.jpg");
                    String pkgActName = phonePushVideoInfo.getPkgActName();
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                        CommonLogUtils.logI("RemoteRobotOrderHelper sendBitmapToPhone4OCR sharedMemory size=" + sharedMemory.getSize() + ";pkgActName=" + pkgActName);
                    }
                    RobotOrderOcrBean robotOrderOcrBean = new RobotOrderOcrBean();
                    robotOrderOcrBean.setPackageName(pkgActName);
                    robotOrderOcrBean.setTaxiPackageName(pkgActName);
                    robotOrderOcrBean.setFromType(fromType);
                    robotOrderOcrBean.setPixRioHash(pixRioHash);
                    robotOrderOcrBean.setSharedMemory(sharedMemory);
                    robotOrderOcrBean.setCaptureTime(System.currentTimeMillis());
                    robotOrderOcrBean.setBitmapWidth(bitmapWidth);
                    robotOrderOcrBean.setBitmapHeight(bitmapHeight);
                    robotOrderOcrBean.setVideoPushWidth(phonePushVideoInfo.getVideoPushWidth());
                    robotOrderOcrBean.setVideoPushHeight(phonePushVideoInfo.getVideoPushHeight());
                    robotOrderOcrBean.setCapturePosYScale(capturePosY);
                    robotOrderOcrBean.setCaptureHeightScale(captureHeight);
                    robotOrderOcrBean.setExpectRobotOrderType(phonePushVideoInfo.expectRobotOrderType);
                    phonePushVideoInfo.expectRobotOrderType = -1;
                    RemoteAdbManager.getInstance().checkAndSyncOCRResultToCar(robotOrderOcrBean);
                } catch (Throwable t) {
                    CommonLogUtils.logI("RemoteRobotOrderHelper sendBitmapToPhone4OCR error=" + t);
                } finally {

                }
            }
        });
    }


    // 接单助手的开关设置；
    public void dealWithCommonSettingFromCar(boolean isRobotOrderOpen, String robotOrderDisablePackageNames) {
        try {
            CommonLogUtils.logI("RemoteRobotOrderHelper dealWithCommonSettingFromCar robotOrderDisablePackageNames=" + robotOrderDisablePackageNames);
            CommonLogUtils.logI("RemoteRobotOrderHelper dealWithCommonSettingFromCar isRobotOrderOpen=" + isRobotOrderOpen);
            if (this.isRobotOrderOpen == isRobotOrderOpen) {
                return;
            }
            if (!isRobotOrderOpen) {
                // 关闭接单助手；
                curRobotOrderPhonePushVideoInfo = null;
                autoConfirmPhonePushVideoInfo = null;
                stopRobotOrderTaskThread();
            } else {
                startRobotOrderTaskThread();
            }
            this.isRobotOrderOpen = isRobotOrderOpen;

            ConcurrentHashMap<Integer, PhonePushVideoInfo> phonePushVideoInfoMap = RemoteAdbManager.getInstance().getPhonePushVideoInfoMap();
            try {
                for (PhonePushVideoInfo item : phonePushVideoInfoMap.values()) {
                    OpenGLRunner openGLRunner = item.getOpenGLRunner();
                    if (openGLRunner != null) {
                        openGLRunner.resetRobotOrderStatus(isRobotOrderOpen);
                    }
                }
            } catch (Throwable t) {
                CommonLogUtils.logI("RemoteRobotOrderHelper dealWithCommonSettingFromCar error1=" + t);
            }

        } catch (Throwable t) {
            CommonLogUtils.logI("RemoteRobotOrderHelper dealWithCommonSettingFromCar error=" + t);
        }
    }


    // 手机端OCR的结果处理
    public void dealWithOcrResultFromPhone(String jsonStr) {
        try {
//            CommonLogUtils.logI("RemoteRobotOrderHelper dealWithOcrResultFromPhone jsonStr=" + jsonStr);
            MyRobotOrderBean myRobotOrderBean =
                    new Gson().fromJson(jsonStr,
                            new TypeToken<MyRobotOrderBean>() {
                            }.getType());
            if (myRobotOrderBean == null) {
                CommonLogUtils.logI("RemoteRobotOrderHelper dealWithOcrResultFromPhone 解析结果为空，忽略处理");
                return;
            }
            CommonLogUtils.logI("RemoteRobotOrderHelper dealWithOcrResultFromPhone 收到 OCR 结果 type=" + myRobotOrderBean.type
                    + ";fromType=" + myRobotOrderBean.fromType);
            dealWithMyRobotOrderBean(myRobotOrderBean);
        } catch (Throwable t) {
            CommonLogUtils.logI("RemoteRobotOrderHelper dealWithOcrResultFromPhone error=" + t);
        }
    }


    private long lastStartAllWindowToListeningOrderTime = 0L;

    // 行程结束；重新打开其他的窗口听单；
    private void startAllWindowToListeningOrder(PhonePushVideoInfo phonePushVideoInfo) {
        if (phonePushVideoInfo == null) {
            return;
        }
        String listenPackageName = phonePushVideoInfo.getPkgActName();
        long nowTime = System.currentTimeMillis();
        if (nowTime - lastStartAllWindowToListeningOrderTime < 10_000) {
            return;
        }
        lastStartAllWindowToListeningOrderTime = nowTime;
        ConcurrentHashMap<Integer, PhonePushVideoInfo> phonePushVideoInfoMap = RemoteAdbManager.getInstance().getPhonePushVideoInfoMap();
        CommonLogUtils.logI("RemoteRobotOrderHelper startAllWindowToListeningOrder start");
        try {
            for (PhonePushVideoInfo clickItem : phonePushVideoInfoMap.values()) {
                MyRobotOrderBean curRobotOrderBean = clickItem.getCurRobotOrderBean();
                if (clickItem.getPkgActName().equals(listenPackageName)) {
                    continue;
                }
                CommonLogUtils.logI("RemoteRobotOrderHelper startAllWindowToListeningOrder curRobotOrderBean=" + curRobotOrderBean);
                if (curRobotOrderBean != null) {
                    if (curRobotOrderBean.type == CommonConstants.ORDER_ROBOT_TYPE_NEED_START_LISTEN_ORDER) {
                        addAutoClickTask(clickItem);
                    } else {
                        clickItem.expectRobotOrderType = CommonConstants.ORDER_ROBOT_TYPE_NEED_START_LISTEN_ORDER;
                        clickItem.startCheckOrderBottomUtilStatusChanged(50);
                    }
                }
            }
        } catch (Throwable t) {
            CommonLogUtils.logI("RemoteRobotOrderHelper startAllWindowToListeningOrder error=" + t);
        }

        // 二次确认出车；
        MyNewServer.mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                // 二次确认出车；有些是状态切换，可能需要二次确认，比如神州出行 需要点击状态切换；
                checkAndChangeAgainOrderStatus(false);
            }
        }, 2500);

        MyNewServer.mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                checkAllWindowCloseListen(false, phonePushVideoInfo);
            }
        }, 5000);
    }

    private long lastStopOtherWindowToListeningOrderTime = 0L;

    // 有订单开始行程；停止其他的窗口听单；
    public void stopAllWindowToListeningOrder(PhonePushVideoInfo phonePushVideoInfo) {
        CommonLogUtils.logI("RemoteRobotOrderHelper stopAllWindowToListeningOrder start");
        if (phonePushVideoInfo == null) {
            return;
        }
        long nowTime = System.currentTimeMillis();
        if (nowTime - lastStopOtherWindowToListeningOrderTime < 10_000) {
            return;
        }
        lastStopOtherWindowToListeningOrderTime = nowTime;
        String listenPackageName = phonePushVideoInfo.getPkgActName();
        ConcurrentHashMap<Integer, PhonePushVideoInfo> phonePushVideoInfoMap = RemoteAdbManager.getInstance().getPhonePushVideoInfoMap();
        try {
            CommonLogUtils.logI("RemoteRobotOrderHelper stopAllWindowToListeningOrder listenPackageName=" + listenPackageName);
            for (PhonePushVideoInfo clickItem : phonePushVideoInfoMap.values()) {
                MyRobotOrderBean curRobotOrderBean = clickItem.getCurRobotOrderBean();
                if (clickItem.getPkgActName().equals(listenPackageName)) {
                    continue;
                }
                CommonLogUtils.logI("RemoteRobotOrderHelper stopAllWindowToListeningOrder curRobotOrderBean=" + curRobotOrderBean);
                if (curRobotOrderBean != null) {
                    if (curRobotOrderBean.type == CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER) {
                        addAutoClickTask(clickItem);
                    } else {
                        clickItem.expectRobotOrderType = CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER;
                        clickItem.startCheckOrderBottomUtilStatusChanged(50);
                    }
                }
            }
        } catch (Throwable t) {
            CommonLogUtils.logI("RemoteRobotOrderHelper stopAllWindowToListeningOrder error=" + t);
        }
        // 二次确认停止听单；
        MyNewServer.mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                // 二次确认停止听单；弹窗在屏幕正中间；
                checkAndChangeAgainOrderStatus(true);
            }
        }, 1000);

        // 二次确认停止听单；
        MyNewServer.mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                // 二次确认停止听单；弹窗在屏幕正中间；
                checkAndChangeAgainOrderStatus(true);
            }
        }, 2500);

        MyNewServer.mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                checkAllWindowCloseListen(true, curRobotOrderPhonePushVideoInfo);
            }
        }, 5000);
    }


    private void checkAllWindowCloseListen(boolean isToStopListen, PhonePushVideoInfo phonePushVideoInfo) {
        if (phonePushVideoInfo == null) {
            return;
        }
        ArrayList<PhonePushVideoInfo> listeningList = new ArrayList<>();
        ArrayList<PhonePushVideoInfo> disListenList = new ArrayList<>();
        ConcurrentHashMap<Integer, PhonePushVideoInfo> phonePushVideoInfoMap = RemoteAdbManager.getInstance().getPhonePushVideoInfoMap();
        try {
            String listenPackageName = phonePushVideoInfo.getPkgActName();
            CommonLogUtils.logI("RemoteRobotOrderHelper checkAllWindowCloseListen listenPackageName=" + listenPackageName);
            for (PhonePushVideoInfo pushVideoInfo : phonePushVideoInfoMap.values()) {
                MyRobotOrderBean curRobotOrderBean = pushVideoInfo.getCurRobotOrderBean();
                if (pushVideoInfo.getPkgActName().equals(listenPackageName)) {
                    continue;
                }
                CommonLogUtils.logI("RemoteRobotOrderHelper checkAllWindowCloseListen curRobotOrderBean=" + curRobotOrderBean);
                if (curRobotOrderBean != null) {
                    if (curRobotOrderBean.type == CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER) {
                        listeningList.add(pushVideoInfo);
                    } else if (curRobotOrderBean.type == CommonConstants.ORDER_ROBOT_TYPE_NEED_START_LISTEN_ORDER) {
                        disListenList.add(pushVideoInfo);
                    }
                }
            }
        } catch (Throwable t) {
            CommonLogUtils.logI("RemoteRobotOrderHelper checkAllWindowCloseListen error=" + t);
        }
        CommonLogUtils.logI("RemoteRobotOrderHelper checkAllWindowCloseListen end isToStopListen=" + isToStopListen);
        if (isToStopListen) {
            if (disListenList.size() == phonePushVideoInfoMap.size() - 1) {
                // 所有窗口都关闭了；
            } else if (!listeningList.isEmpty()) {
                // 还有窗口没有关闭听车
                CommonLogUtils.logI("RemoteRobotOrderHelper checkAllWindowCloseListen listeningList=" + listeningList);
                RemoteAdbManager.getInstance().sendStatusDataToOthers("ACTION_PHONE_REMOTE_ADB_TIPS_TOAST", "robot_order_close_listen_error");
            }
        } else {
            if (listeningList.size() == phonePushVideoInfoMap.size() - 1) {
                // 所有窗口都打开；
            } else if (!disListenList.isEmpty()) {
                // 还有窗口没有打开听车
                CommonLogUtils.logI("RemoteRobotOrderHelper checkAllWindowCloseListen disListenList=" + disListenList);
                RemoteAdbManager.getInstance().sendStatusDataToOthers("ACTION_PHONE_REMOTE_ADB_TIPS_TOAST", "robot_order_open_listen_error");
            }
        }
    }


    public void addAutoClickTask(PhonePushVideoInfo phonePushVideoInfo) {
        CommonLogUtils.logI("RemoteRobotOrderHelper addAutoClickTask phonePushVideoInfo=" + phonePushVideoInfo);
        MyRobotOrderBean curRobotOrderBean1 = phonePushVideoInfo.getCurRobotOrderBean();
        if (curRobotOrderBean1 == null) {
            return;
        }

        // 被禁用的窗口不自动确认；
        String pkgActName = phonePushVideoInfo.getPkgActName();
        if (robotOrderDisablePackageNames.contains(pkgActName)) {
            CommonLogUtils.logI("RemoteRobotOrderHelper addAutoClickTask 跳过：该窗口已被禁用 pkgActName=" + pkgActName);
            return;
        }

        while (true) {
            PhonePushVideoInfo peek = robotOrderQueue.peek();
            if (peek == null) {
                break;
            }
            MyRobotOrderBean curRobotOrderBean = peek.getCurRobotOrderBean();
            if (peek.getPkgActName().equals(phonePushVideoInfo.getPkgActName())
                    && curRobotOrderBean.type == curRobotOrderBean1.type
                    && curRobotOrderBean.mainTextStr.equals(curRobotOrderBean1.mainTextStr)
            ) {
                // 已经添加进去了；
                CommonLogUtils.logI("RemoteRobotOrderHelper addAutoClickTask 跳过：队列中已存在相同任务 pkgActName=" + pkgActName);
                return;
            }
        }
        robotOrderQueue.offer(phonePushVideoInfo);
        CommonLogUtils.logI("RemoteRobotOrderHelper addAutoClickTask 已加入自动点击队列 pkgActName=" + pkgActName
                + ";queueSize=" + robotOrderQueue.size());
    }


    private Thread robotOrderTaskThread;
    private final LinkedBlockingQueue<PhonePushVideoInfo> robotOrderQueue = new LinkedBlockingQueue<>();

    private void startRobotOrderTaskThread() {
        CommonLogUtils.logI("RemoteRobotOrderHelper startRobotOrderTaskThread start");
        stopRobotOrderTaskThread();
        robotOrderTaskThread = new Thread(new Runnable() {
            @Override
            public void run() {
                robotOrderQueue.clear();
                CommonLogUtils.logI("RemoteRobotOrderHelper startRobotOrderTaskThread while start");
                while (!Thread.interrupted()) {
                    try {
                        PhonePushVideoInfo phonePushVideoInfo = robotOrderQueue.take();
                        if (phonePushVideoInfo != null) {
                            if (phonePushVideoInfo.getWindowUUID() == -1000) {
                                // 退出停止；
                                break;
                            } else {
                                // 自动点击处理；
                                AutoClickHelper.checkAndAutoClick(phonePushVideoInfo);
                            }
                        }
//                        long nowTime = System.currentTimeMillis();
//                        if (nowTime - nextGetOrderDistanceInfoTime > 0) {
//                            // 到了时间；获取行程的距离目的地的信息；
//                            // 确保下次一定会执行；
//                            nextGetOrderDistanceInfoTime = nowTime + 5_000;
//                            PhonePushVideoInfo robotOrderInfo = curRobotOrderPhonePushVideoInfo;
//                            if (robotOrderInfo != null
//                                    && robotOrderInfo.getCurRobotOrderBean() != null
//                                    && robotOrderInfo.getCurRobotOrderBean().type == CommonConstants.ORDER_ROBOT_TYPE_CAR_ARRIVE_END_POS
//                            ) {
//                                checkAndCaptureOrderPageInfo(robotOrderInfo, false, MyRobotOrderBean.ORDER_ROBOT_FROM_TYPE_DISTANCE);
//                            }
//                        }
                    } catch (Throwable t) {
                        CommonLogUtils.logI("RemoteRobotOrderHelper startRobotOrderTaskThread error=" + t);
                    }
                }
                CommonLogUtils.logI("RemoteRobotOrderHelper startRobotOrderTaskThread while end");
            }
        });
        robotOrderTaskThread.start();
    }

    private void stopRobotOrderTaskThread() {
        if (robotOrderTaskThread != null) {
            CommonLogUtils.logI("RemoteRobotOrderHelper stopRobotOrderTaskThread start");
            robotOrderQueue.clear();
            PhonePushVideoInfo phonePushVideoInfo = new PhonePushVideoInfo();
            phonePushVideoInfo.setWindowUUID(-1000);
            robotOrderQueue.offer(phonePushVideoInfo);
            robotOrderTaskThread.interrupt();
            robotOrderTaskThread = null;
            CommonLogUtils.logI("RemoteRobotOrderHelper stopRobotOrderTaskThread 完成");
        }
    }


//    private long nextGetOrderDistanceInfoTime = 0;
//    // 开始获取行程的距离目的地的信息；
//    private void checkAndGetOrderDistanceInfo(MyRobotOrderBean myRobotOrderBean) {
//        if (curRobotOrderPhonePushVideoInfo == null) {
//            return;
//        }
//        String robotTipStr = myRobotOrderBean.robotTipStr;
//        int time = -1;
//        long nowTime = System.currentTimeMillis();
//        try {
//            time = Integer.parseInt(robotTipStr);
//        } catch (Throwable ignore) {
//            // 忽略异常
//        }
//        if (time < 0) {
//            // time < 0 导航显示的大图；时间被隐藏了，需要一段时间去重新获取；
//            nextGetOrderDistanceInfoTime = nowTime + 5 * 1000L;
//        } else if (time < 3) {
//            // 已经开始播报即将达到目的地；后面不需要再去获取；
//        } else {
//            if (time < 5) {
//                nextGetOrderDistanceInfoTime = nowTime + 20_000;
//            } else if (time < 8) {
//                nextGetOrderDistanceInfoTime = nowTime + 30_000;
//            } else {
//                nextGetOrderDistanceInfoTime = nowTime + 120_000;
//            }
//        }
//    }


    public void dealWithAutoClickForConfirm() {
        PhonePushVideoInfo phonePushVideoInfo = autoConfirmPhonePushVideoInfo;
        CommonLogUtils.logI("RemoteRobotOrderHelper dealWithAutoClickForConfirm");
        if (phonePushVideoInfo == null) {
            return;
        }
        String robotOrderPackageName = phonePushVideoInfo.getPkgActName();
        MyRobotOrderBean curRobotOrderBean = phonePushVideoInfo.getCurRobotOrderBean();
        CommonLogUtils.logI("RemoteRobotOrderHelper dealWithAutoClickForConfirm phonePushVideoInfo="
                + robotOrderPackageName
                + ";curRobotOrderBean=" + curRobotOrderBean);
        if (curRobotOrderBean == null) {
            return;
        }
        try {
            if (curRobotOrderBean.type == CommonConstants.ORDER_ROBOT_TYPE_START_NEW_ORDER
                    || curRobotOrderBean.type == CommonConstants.ORDER_ROBOT_TYPE_CAR_ARRIVE_END_POS) {
                addAutoClickTask(phonePushVideoInfo);
            }
        } catch (Throwable t) {
            CommonLogUtils.logI("RemoteRobotOrderHelper startAllWindowToListeningOrder error=" + t);
        }
    }


    private void checkAndChangeAgainOrderStatus(boolean isToStopOrder) {
        CommonLogUtils.logI("RemoteRobotOrderHelper checkAndChangeAgainOrderStatus isToStopOrder=" + isToStopOrder);
        ConcurrentHashMap<Integer, PhonePushVideoInfo> phonePushVideoInfoMap = RemoteAdbManager.getInstance().getPhonePushVideoInfoMap();
        if (isToStopOrder) {
            // 检测并关闭其他的窗口的听单
            for (PhonePushVideoInfo item : phonePushVideoInfoMap.values()) {
                MyRobotOrderBean curRobotOrderBean = item.getCurRobotOrderBean();
                if (curRobotOrderPhonePushVideoInfo != null
                        && curRobotOrderPhonePushVideoInfo.getPkgActName().equals(item.getPkgActName())) {
                    continue;
                }
                if (curRobotOrderBean != null) {
                    // 有些情况点击收车后，休息按钮会变为loading；同时弹出一个二次确认弹窗，这个时候type是-1；需要改为不等于ORDER_ROBOT_TYPE_NEED_START_LISTEN_ORDER
                    // 就去截图再去判断点击确认手车；
                    if (curRobotOrderBean.type != CommonConstants.ORDER_ROBOT_TYPE_NEED_START_LISTEN_ORDER) {
                        // 这个时候有些收车，需要二次确认弹窗；全屏OCR；需要再次判断二次点击确认；
                        item.expectRobotOrderType = CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER;
                        CommonLogUtils.logI("RemoteRobotOrderHelper checkAndChangeAgainOrderStatus checkAgain curRobotOrderBean=" + curRobotOrderBean);
                        checkAndCaptureOrderPageInfo(item, true, MyRobotOrderBean.ORDER_ROBOT_FROM_TYPE_CHECK_AGAIN);
                    }
                }
            }
        } else {
            // 检测并打开其他的窗口的听单
            // 目前只处理神州出行情况；
            for (PhonePushVideoInfo item : phonePushVideoInfoMap.values()) {
                MyRobotOrderBean curRobotOrderBean = item.getCurRobotOrderBean();
                if (curRobotOrderBean != null) {
                    if (item.getPkgActName().equals("com.szzc.ucar.ptdriver")) {
                        // 目前只单独处理神州出行APP； 神州出行需要点击状态切换，然后再点击小弹窗内的接单按钮
                        if (curRobotOrderBean.type == CommonConstants.ORDER_ROBOT_TYPE_NEED_START_LISTEN_ORDER) {
                            CommonLogUtils.logI("RemoteRobotOrderHelper checkAndChangeAgainOrderStatus checkAgain curRobotOrderBean=" + curRobotOrderBean);
                            item.expectRobotOrderType = CommonConstants.ORDER_ROBOT_TYPE_NEED_START_LISTEN_ORDER;
                            checkAndCaptureOrderPageInfo(item, true, MyRobotOrderBean.ORDER_ROBOT_FROM_TYPE_CHECK_AGAIN);
                        }
                    }
                }
            }
        }
    }


    // 统一处理获取的订单页面信息；
    public void dealWithMyRobotOrderBean(MyRobotOrderBean myRobotOrderBean) {
        try {
            if (myRobotOrderBean == null) {
                return;
            }
            CommonLogUtils.logI("RemoteRobotOrderHelper dealWithMyRobotOrderBean " +
                    "curRobotOrderPackageName=" + getCurRobotOrderPackageName() +
                    ";myRobotOrderBean=" + myRobotOrderBean
            );
            String packageName = myRobotOrderBean.packageName;
            PhonePushVideoInfo phonePushVideoInfo = RemoteAdbManager.getInstance().getPhonePushVideoInfo(packageName);
            if (phonePushVideoInfo == null) {
                return;
            }
            int curType = myRobotOrderBean.type;

            if (MyRobotOrderBean.isCaptureBottomRioHash(myRobotOrderBean.fromType)) {
                // 用来计算RioHash的辅助；
                phonePushVideoInfo.getOpenGLRunner().setCurRobotOrderBean(myRobotOrderBean);
                return;
            }

            if (MyRobotOrderBean.isAgainCheck(myRobotOrderBean.fromType)) {
                int expectRobotOrderType = myRobotOrderBean.expectRobotOrderType;
                // 用来判断是否需要二次点击确认；
                if (curType == expectRobotOrderType) {
                    CommonLogUtils.logI("RemoteRobotOrderHelper dealWithMyRobotOrderBean check again expectRobotOrderType=" + expectRobotOrderType);
                    PhonePushVideoInfo copy = phonePushVideoInfo.copy();
                    copy.setCurRobotOrderBean(myRobotOrderBean);
                    if (myRobotOrderBean.isCaptureTimeOk()) {
                        addAutoClickTask(copy);
                    }
                }
                return;
            }

            if (curType == CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER) {
                // 主要是订单底部出现二次确认的情况；
                if (myRobotOrderBean.mainTextStr.contains("确认")
                        || myRobotOrderBean.mainTextStr.contains("确定")
                        || myRobotOrderBean.mainTextStr.contains("仍要")
                        || myRobotOrderBean.mainTextStr.contains("继续")) {
                    // 二次确认收车；
                    // 需要关闭听单，需要打开收车；
                    //该窗口需要二次确认停止听单；
                    // 采用ORDER_ROBOT_FROM_TYPE_CHECK_AGAIN；这样点击的时候会采用最新的rect位置点击；
                    myRobotOrderBean.fromType = MyRobotOrderBean.ORDER_ROBOT_FROM_TYPE_CHECK_AGAIN;
                    CommonLogUtils.logI("RemoteRobotOrderHelper dealWithMyRobotOrderBean stop listen click again");
                    PhonePushVideoInfo copy = phonePushVideoInfo.copy();
                    copy.setCurRobotOrderBean(myRobotOrderBean);
                    if (myRobotOrderBean.isCaptureTimeOk()) {
                        addAutoClickTask(copy);
                    }
                    return;
                }
            }

            if (curType == CommonConstants.ORDER_ROBOT_TYPE_START_NEW_ORDER) {
                // 接到了新的订单；
                CommonLogUtils.logI("RemoteRobotOrderHelper dealWithMyRobotOrderBean 状态迁移：接到新订单 packageName=" + packageName);
                phonePushVideoInfo.setCurRobotOrderBean(myRobotOrderBean);
                boolean isNeedStopListenOrder = curRobotOrderPhonePushVideoInfo == null;
                curRobotOrderPhonePushVideoInfo = phonePushVideoInfo;
                PhonePushVideoInfo temp = phonePushVideoInfo.copy();
                temp.setCurRobotOrderBean(myRobotOrderBean);
                autoConfirmPhonePushVideoInfo = temp;
                if (isNeedStopListenOrder && myRobotOrderBean.isCaptureTimeOk()) {
                    stopAllWindowToListeningOrder(phonePushVideoInfo);
                }
            } else if (curType == CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER) {
                // 正在听单中；
                phonePushVideoInfo.setCurRobotOrderBean(myRobotOrderBean);
                PhonePushVideoInfo temp = curRobotOrderPhonePushVideoInfo;
                if (temp != null) {
                    if (temp.getPkgActName().equals(packageName)) {
                        lastStartAllWindowToListeningOrderTime = 0L;
                        lastStopOtherWindowToListeningOrderTime = 0L;
                        if (myRobotOrderBean.isCaptureTimeOk()) {
                            // 加个延迟1000执行；排除子窗口页面跑到主窗口情况，导致主窗口无法自动确认出车问题；
                            MyNewServer.mainHandler.postDelayed(new Runnable() {
                                @Override
                                public void run() {
                                    startAllWindowToListeningOrder(temp);
                                }
                            }, 1000);
                        }
                        curRobotOrderPhonePushVideoInfo = null;
                        // 之前正在跑的订单；已经跑完了，开始重新听单；
                        CommonLogUtils.logI("RemoteRobotOrderHelper dealWithMyRobotOrderBean robot order end1");
                    }
                }
            } else if (curType == CommonConstants.ORDER_ROBOT_TYPE_NEED_START_LISTEN_ORDER) {
                // 待出车，待开启听单；
                phonePushVideoInfo.setCurRobotOrderBean(myRobotOrderBean);
                if (curRobotOrderPhonePushVideoInfo != null) {
                    if (curRobotOrderPhonePushVideoInfo.getPkgActName().equals(packageName)) {
                        // 之前正在跑的订单；已经跑完了，开始重新听单；
                        CommonLogUtils.logI("RemoteRobotOrderHelper dealWithMyRobotOrderBean robot order end2");
                        lastStartAllWindowToListeningOrderTime = 0L;
                        lastStopOtherWindowToListeningOrderTime = 0L;
                    }
                }
            } else if (curType == CommonConstants.ORDER_ROBOT_TYPE_CAR_ARRIVE_END_POS) {
                phonePushVideoInfo.setCurRobotOrderBean(myRobotOrderBean);
                boolean isNeedStopListenOrder = curRobotOrderPhonePushVideoInfo == null;
                curRobotOrderPhonePushVideoInfo = phonePushVideoInfo;
                PhonePushVideoInfo temp = phonePushVideoInfo.copy();
                temp.setCurRobotOrderBean(myRobotOrderBean);
                autoConfirmPhonePushVideoInfo = temp;
                if (isNeedStopListenOrder && myRobotOrderBean.isCaptureTimeOk()) {
                    stopAllWindowToListeningOrder(phonePushVideoInfo);
                }
            } else if (curType == CommonConstants.ORDER_ROBOT_TYPE_PHONE_NUMBER) {
                if (curRobotOrderPhonePushVideoInfo == null
                        || !curRobotOrderPhonePushVideoInfo.getPkgActName().equals(myRobotOrderBean.packageName)) {
                    // 只有当前有行程的情况；才需要去输入手机尾号；
                    return;
                }
            }

            // type=-1的情况也同步phonePushVideoInfo；这样type=-1的情况下；不会自动点击下方的按钮；不会出现想要收车，但是预约单抢单的弹出的时候
            // 会误点击到抢订单，导致被系统误判是作弊，导致惩罚；
            // 第二个好处： 假如当前是需要自动收车和出车，但是没有识别到当前的状态，这个时候，会再去识别一遍，再去自动确认，更有实时性；
            //  clickItem.expectRobotOrderType = CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER;
            //                        clickItem.startCheckOrderBottomUtilStatusChanged(50);
            phonePushVideoInfo.checkAndReCaptureOrderPageInfo(myRobotOrderBean);
            phonePushVideoInfo.setCurRobotOrderBean(myRobotOrderBean);

            if (curType >= 0) {
                String jsonStr = new Gson().toJson(myRobotOrderBean);
                RemoteAdbManager.getInstance().sendStatusDataToOthers("ACTION_ROBOT_ORDER_WINDOW_INFO", jsonStr);
            }
        } catch (Throwable t) {
            CommonLogUtils.logI("RemoteRobotOrderHelper dealWithMyRobotOrderBean error=" + t);
        }
    }


//    public void checkAndChangeAgainOrderStatusWhenAutoClick(PhonePushVideoInfo clickItem) {
//        if (clickItem == null || clickItem.getCurRobotOrderBean() == null) {
//            return;
//        }
//        PhonePushVideoInfo phonePushVideoInfo = curRobotOrderPhonePushVideoInfo;
//        boolean isRobotOrderWorking = phonePushVideoInfo != null;
//        CommonLogUtils.logI("RemoteRobotOrderHelper checkAndChangeAgainOrderStatus isRobotOrderWorking=" + isRobotOrderWorking);
//        MyRobotOrderBean clickItemCurRobotOrderBean = clickItem.getCurRobotOrderBean();
//        if (isRobotOrderWorking) {
//            // 检测并关闭其他的窗口的听单
//            String robotOrderPackageName = phonePushVideoInfo.getPkgActName();
//            CommonLogUtils.logI("RemoteRobotOrderHelper checkAndChangeAgainOrderStatus checkAgain" +
//                    " robotOrderPackageName=" + robotOrderPackageName +
//                    ";clickItemCurRobotOrderBean=" + clickItemCurRobotOrderBean
//            );
//            if (clickItem.getPkgActName().equals(robotOrderPackageName)) {
//                if (clickItemCurRobotOrderBean.type == CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER) {
//                    clickItemCurRobotOrderBean.type = -1;
//                    checkAndSendForWholePageInfo(clickItem, true);
//                }
//            } else {
//                checkAndSendForBottomRoiChanged(clickItem, false);
//            }
//        } else {
//            // 检测并打开其他的窗口的听单
//            if (clickItemCurRobotOrderBean.type == CommonConstants.ORDER_ROBOT_TYPE_NEED_START_LISTEN_ORDER) {
//                CommonLogUtils.logI("RemoteRobotOrderHelper checkAndChangeAgainOrderStatus checkAgain" +
//                        ";clickItemCurRobotOrderBean=" + clickItemCurRobotOrderBean
//                );
//                clickItemCurRobotOrderBean.type = -1;
//                checkAndSendForBottomRoiChanged(clickItem, true);
//            }
//        }
//    }


//    private boolean isScreenShotWorking = false;
//    public void startScreenShot(String packageName, int displayId) {
//        if (isScreenShotWorking) {
//            return;
//        }
//        isScreenShotWorking = true;
//        Dispatcher.with().enqueue(new NamedRunnable("RemoteRobotOrderHelper_startScreenShot") {
//            @Override
//            protected void execute() throws Exception {
//                try {
//                    CommonLogUtils.i("RemoteRobotOrderHelper startScreenShot 0");
//                    String iconBase64 = CaptureScreenHelper.captureSecureWindow(packageName, displayId, 800);
//                    if (iconBase64 == null) {
//                        CommonLogUtils.logI("RemoteRobotOrderHelper startScreenShot iconBase64 is null");
//                        return;
//                    }
//                    CommonLogUtils.logI("RemoteRobotOrderHelper startScreenShot iconBase64 size=" + iconBase64.length());
//                    JSONObject jsonObject = new JSONObject();
//                    jsonObject.put("packageName", packageName);
//                    jsonObject.put("pageBase64", iconBase64);
//                    jsonObject.put("curSpeedKmh", MySpeedMonitor.curSpeedKmh);
//                    RemoteAdbManager.getInstance().checkAndSyncOCRResultToCar(jsonObject.toString());
//                } catch (Throwable t) {
//                    CommonLogUtils.logI("RemoteRobotOrderHelper startScreenShot error=" + t);
//                } finally {
//                    isScreenShotWorking = false;
//                }
//            }
//        });
//    }

}