package com.sven.cardesk.order;

import com.sven.cardesk.data.BaseBean;

public class MyTouchItemBean extends BaseBean {
    private int action;
    private int pointerId;
    private float x;
    private float y;
    private int offTime;

    // 全参数构造函数
    public MyTouchItemBean(int action, int pointerId, float x, float y,
                           int offTime) {
        this.action = action;
        this.pointerId = pointerId;
        this.x = x;
        this.y = y;
        this.offTime = offTime;
    }

    public int getAction() {
        return action;
    }

    public void setAction(int action) {
        this.action = action;
    }

    public int getPointerId() {
        return pointerId;
    }

    public void setPointerId(int pointerId) {
        this.pointerId = pointerId;
    }

    public float getX() {
        return x;
    }

    public void setX(float x) {
        this.x = x;
    }

    public float getY() {
        return y;
    }

    public void setY(float y) {
        this.y = y;
    }

    public int getOffTime() {
        return offTime;
    }

    public void setOffTime(int offTime) {
        this.offTime = offTime;
    }

    @Override
    public String toString() {
        return "MyTouchItemBean{" +
                "x=" + x +
                ", y=" + y +
                ", pointerId=" + pointerId +
                ", action=" + action +
                ", offTime=" + offTime +
                '}';
    }
}