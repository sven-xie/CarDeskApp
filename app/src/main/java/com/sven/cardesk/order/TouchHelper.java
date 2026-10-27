package com.sven.cardesk.order;

import android.view.MotionEvent;

public class TouchHelper {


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
        int displayId = phonePushVideoInfo.getDisplayId();
        for (MyTouchItemBean touchItemBean : myTouchBean.getList()) {
            touchItemBean.setX(touchItemBean.getX() * phonePushVideoInfo.getVideoPushWidth());
            touchItemBean.setY(touchItemBean.getY() * phonePushVideoInfo.getVideoPushHeight());
        }
        MotionEvent event = TouchEventHelper.handleTouch(myTouchBean);
        if (event != null) {
            event.recycle();
        }
    }
}
