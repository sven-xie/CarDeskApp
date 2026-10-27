package com.sven.cardesk.order;

import android.graphics.Rect;
import android.view.MotionEvent;

import androidx.annotation.WorkerThread;

import com.sven.cardesk.core.base.CommonLogUtils;

import java.util.HashMap;
import java.util.Random;

public class AutoClickHelper {

    private static final HashMap<String, Long> mainTextClickTimeMap = new HashMap<>();

    @WorkerThread
    public static void checkAndAutoClick(PhonePushVideoInfo phonePushVideoInfo) throws Exception {
        String pkgActName = phonePushVideoInfo.getPkgActName();
        int videoPushWidth = phonePushVideoInfo.getVideoPushWidth();
        int videoPushHeight = phonePushVideoInfo.getVideoPushHeight();
        int displayId = phonePushVideoInfo.getDisplayId();
        int windowUUID = phonePushVideoInfo.getWindowUUID();
        MyRobotOrderBean curRobotOrderBean = phonePushVideoInfo.getCurRobotOrderBean();
        CommonLogUtils.logI("AutoClickHelper checkAndAutoClick pkgActName=" + pkgActName + ";curRobotOrderBean=" + curRobotOrderBean);
        if (curRobotOrderBean == null) {
            return;
        }
        Rect mainTextRect = curRobotOrderBean.mainTextRect;
        String mainTextStr = curRobotOrderBean.mainTextStr;
        if (mainTextRect.height() <= 0 || mainTextRect.width() <= 0) {
            return;
        }

        if (phonePushVideoInfo.getOpenGLRunner() != null && !phonePushVideoInfo.getOpenGLRunner().isDriverApp) {
            // 不是网约车APP的不生效自动点击；
            return;
        }

        int type = curRobotOrderBean.type;
        if (type == CommonConstants.ORDER_ROBOT_TYPE_CAR_ARRIVE_END_POS
                || type == CommonConstants.ORDER_ROBOT_TYPE_START_NEW_ORDER) {
            checkAndAutoClickForConfirmOrder(phonePushVideoInfo);
        } else if (type == CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER
                || type == CommonConstants.ORDER_ROBOT_TYPE_NEED_START_LISTEN_ORDER
        ) {
            checkAndAutoClickForListenOrder(phonePushVideoInfo, curRobotOrderBean);
        }
        // 自动点击完；主动触发延迟500毫秒；截图更新行程状态；以防止rioHash检测不出来；导致行程状态不更新
        phonePushVideoInfo.startCheckOrderBottomUtilStatusChanged(500);
    }


    @WorkerThread
    public static void checkAndAutoClickForListenOrder(PhonePushVideoInfo phonePushVideoInfo, MyRobotOrderBean robotOrderBean) throws Exception {
        String pkgActName = phonePushVideoInfo.getPkgActName();
        int videoPushWidth = phonePushVideoInfo.getVideoPushWidth();
        int videoPushHeight = phonePushVideoInfo.getVideoPushHeight();
        int displayId = phonePushVideoInfo.getDisplayId();
        int windowUUID = phonePushVideoInfo.getWindowUUID();
        boolean isAgainCloseListen = MyRobotOrderBean.isAgainCheck(robotOrderBean.fromType);
        MyRobotOrderBean curRobotOrderBean = phonePushVideoInfo.getClickCurRobotOrderBean();
        if (isAgainCloseListen) {
            // 二次确认关闭收车的按钮；直接采用当前的按钮点击；不要采用稳定的收车按钮点击；
            curRobotOrderBean = robotOrderBean;
        }
        CommonLogUtils.logI("AutoClickHelper checkAndAutoClickForListenOrder pkgActName=" + pkgActName + ";curRobotOrderBean=" + curRobotOrderBean);
        if (curRobotOrderBean == null) {
            return;
        }
        int type = curRobotOrderBean.type;
        Rect mainTextRect = curRobotOrderBean.mainTextRect;
        String mainTextStr = curRobotOrderBean.mainTextStr;
        int centerX = mainTextRect.centerX();
        int centerY = mainTextRect.centerY();
        if (mainTextRect.height() <= 0 || mainTextRect.width() <= 0) {
            return;
        }

        if (RemoteRobotOrderHelper.getInstance().getCurRobotOrderInfo() != null
                && type == CommonConstants.ORDER_ROBOT_TYPE_NEED_START_LISTEN_ORDER) {
            // 又来了新行程，出车按钮不需要再点击；
            return;
        }

        // 防止连续两次点击确认下线按钮；
        String clickTimeKey = pkgActName + mainTextStr;
        Long lastClickTime = mainTextClickTimeMap.get(clickTimeKey);
        if (lastClickTime == null) {
            lastClickTime = 0L;
        }
        if (System.currentTimeMillis() - lastClickTime < 1000) {
            return;
        }
        mainTextClickTimeMap.put(clickTimeKey, System.currentTimeMillis());
//        curRobotOrderBean.type = -1;
        float x = centerX * 1.0f / videoPushWidth;
        float y = centerY * 1.0f / videoPushHeight;

        CommonLogUtils.logI("AutoClickHelper checkAndAutoClickForListenOrder x=" + x
                + ";y=" + y
                + ";mainTextStr=" + mainTextStr
                + ";mainTextRect=" + mainTextRect
        );

        float touchCenterX = x;
        float touchCenterY = y;
        if (mainTextStr.contains("滑动")) {
            float startX = 0.1f;
            float endX = 0.9f;
            if (Math.abs(0.5f - touchCenterX) < 0.05f) {
                // 文本在正中间；从左到右滑动
                startX = 0.14f;
                endX = 0.86f;
            } else {
                if (touchCenterX > 0.5f) {
                    // 在靠右滑动；
                    startX = 0.98f - 2 * (0.95f - touchCenterX);
                    endX = 0.95f;
                } else {
                    // 在靠左滑动；
                    startX = 0.09f;
                    endX = touchCenterX * 2 - 0.02f;
                }
            }
            int loopNum = 10;
            int delayTime = 0;
            Random random = new Random();
            float step = (endX - startX) / (loopNum - 1);
            for (int i = 0; i < 10; i++) {
                int action = MotionEvent.ACTION_MOVE;
                if (i == 0) {
                    action = MotionEvent.ACTION_DOWN;
                } else if (i == loopNum - 1) {
                    action = MotionEvent.ACTION_UP;
                }
                float touchX = startX + step * i;
                float touchY = random.nextInt(5) * 1.0F / 1000 + touchCenterY;
                String touchStr = action + "_0_" + touchX + "_" + touchY + "_" + delayTime + "_" + windowUUID;
                CommonLogUtils.logI("AutoClickHelper checkAndAutoClickForListenOrder sweep touchStr=" + touchStr);
                MyTouchBean touchBean = TouchEventHelper.handleTouch(touchStr);
                TouchHelper.handleTouch(touchBean);
                int gap = random.nextInt(10) + 40;
                // 这里一定要加延迟；不然模拟触控不会生效；
                Thread.sleep(gap);
                delayTime += gap;
            }
            Thread.sleep(300);
        } else {
            boolean needDoubleClick = isNeedDoubleClick(phonePushVideoInfo);
            int clickNum = 1;
            if (needDoubleClick) {
                clickNum = 2;
            }
            for (int i = 0; i < clickNum; i++) {
                MyTouchBean down = TouchEventHelper.handleTouch(MotionEvent.ACTION_DOWN + "_0_" + x + "_" + y + "_0_" + windowUUID);
                TouchHelper.handleTouch(down);
                Thread.sleep(10);
                MyTouchBean up = TouchEventHelper.handleTouch(MotionEvent.ACTION_UP + "_0_" + x + "_" + y + "_10_" + windowUUID);
                TouchHelper.handleTouch(up);
                Thread.sleep(150);
            }
        }
    }


    @WorkerThread
    public static void checkAndAutoClickForConfirmOrder(PhonePushVideoInfo phonePushVideoInfo) throws Exception {
        String pkgActName = phonePushVideoInfo.getPkgActName();
        int videoPushWidth = phonePushVideoInfo.getVideoPushWidth();
        int videoPushHeight = phonePushVideoInfo.getVideoPushHeight();
        int displayId = phonePushVideoInfo.getDisplayId();
        int windowUUID = phonePushVideoInfo.getWindowUUID();
        MyRobotOrderBean curRobotOrderBean = phonePushVideoInfo.getClickCurRobotOrderBean();
        CommonLogUtils.logI("AutoClickHelper checkAndAutoClick pkgActName=" + pkgActName + ";curRobotOrderBean=" + curRobotOrderBean);
        if (curRobotOrderBean == null) {
            return;
        }
        int type = curRobotOrderBean.type;
        if (type != CommonConstants.ORDER_ROBOT_TYPE_CAR_ARRIVE_END_POS
                && type != CommonConstants.ORDER_ROBOT_TYPE_START_NEW_ORDER) {
            return;
        }
        Rect mainTextRect = curRobotOrderBean.mainTextRect;
        String mainTextStr = curRobotOrderBean.mainTextStr;
        int centerX = mainTextRect.centerX();
        int centerY = mainTextRect.centerY();

        float x = centerX * 1.0f / videoPushWidth;
        float y = centerY * 1.0f / videoPushHeight;

        CommonLogUtils.logI("AutoClickHelper checkAndAutoClick x=" + x
                + ";y=" + y
                + ";mainTextStr=" + mainTextStr
                + ";mainTextRect=" + mainTextRect
        );

        float touchCenterX = x;
        float touchCenterY = y;
        float clickPosX = touchCenterX;
        float clickPosY = touchCenterY;
        if (clickPosX < 0.7f) {
            clickPosX = 0.7f;
        }
        // 先模拟点击
        MyTouchBean down = TouchEventHelper.handleTouch(MotionEvent.ACTION_DOWN + "_0_" + clickPosX + "_" + clickPosY + "_0_" + windowUUID);
        TouchHelper.handleTouch(down);
        Thread.sleep(10);
        MyTouchBean up = TouchEventHelper.handleTouch(MotionEvent.ACTION_UP + "_0_" + clickPosX + "_" + clickPosY + "_10_" + windowUUID);
        TouchHelper.handleTouch(up);
        Thread.sleep(150);
        // 模拟滑动
        float startX = 0.1f;
        float endX = 0.9f;
        if (Math.abs(0.5f - touchCenterX) < 0.05f) {
            // 文本在正中间；从左到右滑动
            startX = 0.12f;
            endX = 0.89f;
        } else {
            if (touchCenterX > 0.5f) {
                // 在靠右滑动；
                startX = 0.98f - 2 * (0.95f - touchCenterX);
                endX = 0.95f;
            } else {
                // 在靠左滑动；
                startX = 0.09f;
                endX = touchCenterX * 2 - 0.02f;
            }
        }
        int loopNum = 10;
        int delayTime = 0;
        Random random = new Random();
        float step = (endX - startX) / (loopNum - 1);
        for (int i = 0; i < 10; i++) {
            int action = MotionEvent.ACTION_MOVE;
            if (i == 0) {
                action = MotionEvent.ACTION_DOWN;
            } else if (i == loopNum - 1) {
                action = MotionEvent.ACTION_UP;
            }
            float touchX = startX + step * i;
            float touchY = random.nextInt(5) * 1.0F / 1000 + touchCenterY;
            String touchStr = action + "_0_" + touchX + "_" + touchY + "_" + delayTime + "_" + windowUUID;
            CommonLogUtils.logI("AutoClickHelper checkAndAutoClick sweep touchStr=" + touchStr);
            MyTouchBean touchBean = TouchEventHelper.handleTouch(touchStr);
            TouchHelper.handleTouch(touchBean);
            int gap = random.nextInt(10) + 40;
            // 这里一定要加延迟；不然模拟触控不会生效；
            Thread.sleep(gap);
            delayTime += gap;
        }
        Thread.sleep(150);
    }


    public static boolean isNeedDoubleClick(PhonePushVideoInfo phonePushVideoInfo) {
        String pkgActName = phonePushVideoInfo.getPkgActName();
        MyRobotOrderBean curRobotOrderBean = phonePushVideoInfo.getCurRobotOrderBean();
        if (curRobotOrderBean == null) {
            return false;
        }
        if (pkgActName == null) {
            return false;
        }
        if (curRobotOrderBean.type != CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER) {
            return false;
        }
        return pkgActName.equals("com.wsecar.wsjcsj")
                || pkgActName.equals("com.wsecar.wsjc");
    }
}
