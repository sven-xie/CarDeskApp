package com.sven.cardesk.order;

import android.view.MotionEvent;

import com.sven.cardesk.core.base.CommonLogUtils;

import java.util.concurrent.ConcurrentHashMap;

public class TouchHelper {

    /** 桌面端桥接：向窗口的虚拟 display 注入合成 pointer 事件。 */
    public interface TouchInjector {
        void inject(MotionEvent event);
    }

    private static final ConcurrentHashMap<Integer, TouchInjector> sInjectors =
            new ConcurrentHashMap<>();

    public static void setTouchInjector(int windowUUID, TouchInjector injector) {
        CommonLogUtils.i("TouchHelper 设置触控注入器，windowUUID=" + windowUUID + ";injector=" + injector);
        if (injector == null) {
            sInjectors.remove(windowUUID);
        } else {
            sInjectors.put(windowUUID, injector);
        }
    }

    public static void handleTouch(MyTouchBean myTouchBean) {
        if (myTouchBean == null || myTouchBean.getList() == null || myTouchBean.getList().isEmpty()) {
            return;
        }
        int windowUUID = myTouchBean.getWindowUUID();
        PhonePushVideoInfo phonePushVideoInfo = RemoteAdbManager.getInstance()
                .getPhonePushVideoInfoMap().get(windowUUID);
        if (phonePushVideoInfo == null) {
            return;
        }
        RemoteAdbManager.getInstance().curTopWindowUUID = windowUUID;
        for (MyTouchItemBean touchItemBean : myTouchBean.getList()) {
            touchItemBean.setX(touchItemBean.getX() * phonePushVideoInfo.getVideoPushWidth());
            touchItemBean.setY(touchItemBean.getY() * phonePushVideoInfo.getVideoPushHeight());
        }
        MotionEvent event = TouchEventHelper.handleTouch(myTouchBean);
        if (event == null) {
            return;
        }
        TouchInjector injector = sInjectors.get(windowUUID);
        if (injector != null) {
            try {
                injector.inject(event);
            } finally {
                event.recycle();
            }
        } else {
            event.recycle();
        }
    }
}