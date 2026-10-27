package com.sven.cardesk.order;

import android.view.MotionEvent;

import java.util.concurrent.ConcurrentHashMap;

public class TouchHelper {

    /** Desktop bridge: injects a synthesized pointer event into the window's virtual display. */
    public interface TouchInjector {
        void inject(MotionEvent event);
    }

    private static final ConcurrentHashMap<Integer, TouchInjector> sInjectors =
            new ConcurrentHashMap<>();

    public static void setTouchInjector(int windowUUID, TouchInjector injector) {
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