package com.sven.cardesk.order;

import com.sven.cardesk.data.BaseBean;

import java.util.List;

public class MyTouchBean extends BaseBean {
    public static final int KEY_TYPE_FINGER = -100;
    private int key = KEY_TYPE_FINGER;
    private int action;
    private int windowUUID;
    private List<MyTouchItemBean> list;


    public void setKey(int key) {
        this.key = key;
    }

    public void setAction(int action) {
        this.action = action;
    }

    public void setList(List<MyTouchItemBean> list) {
        this.list = list;
    }

    public int getWindowUUID() {
        return windowUUID;
    }

    public void setWindowUUID(int windowUUID) {
        this.windowUUID = windowUUID;
    }

    // Getters
    public int getKey() {
        return key;
    }

    public int getAction() {
        return action;
    }

    public List<MyTouchItemBean> getList() {
        return list;
    }


    public boolean isFingerTouch() {
        return key == KEY_TYPE_FINGER;
    }

    @Override
    public String toString() {
        return "MyTouchBean{" +
                ", key=" + key +
                ", action=" + action +
                ", windowUUID=" + windowUUID +
                ", list=" + list +
                '}';
    }
}