package com.sven.cardesk.order;

import android.graphics.Rect;

import com.sven.cardesk.core.base.CommonCastUtils;
import com.sven.cardesk.data.BaseBean;

public class MyRobotOrderBean extends BaseBean {

    public static final int ORDER_ROBOT_FROM_TYPE_BOTTOM = 0;
    public static final int ORDER_ROBOT_FROM_TYPE_WHOLE = 1;
    public static final int ORDER_ROBOT_FROM_TYPE_DISTANCE = 2;
    public static final int ORDER_ROBOT_FROM_TYPE_PHONE_NUMBER = 3;
    public static final int ORDER_ROBOT_FROM_TYPE_CHECK_AGAIN = 4;
    public static final int ORDER_ROBOT_FROM_TYPE_BOTTOM_FOR_RIO_HASH = 5;

    public String packageName = "";
    public int displayId = -1;
    public int type = -1;
    // 比如手机尾号后两位；出发七点和目的地
    public int fromType = 0;
    public String robotTipStr = "";
    public String mainTextStr = "";
    public Rect mainTextRect = new Rect();
    public String taxiPackageName = "";
    public int expectRobotOrderType = -1;

    public float pixRioHash = -1f;
    public long captureTime = 0L;

    public MyRobotOrderBean() {
    }

    public MyRobotOrderBean(String packageName) {
        this.packageName = packageName;
    }

    @Override
    public String toString() {
        return "MyRobotOrderBean{" +
                "packageName='" + packageName +
                ", type=" + type +
                ", fromType=" + fromType +
                ", pixRioHash=" + pixRioHash +
                ", captureTime=" + captureTime +
                ", displayId=" + displayId +
                ", robotTipStr=" + robotTipStr +
                ", mainTextStr=" + mainTextStr +
                ", taxiPackageName=" + taxiPackageName +
                ", expectRobotOrderType=" + expectRobotOrderType +
                ", mainTextRect=" + mainTextRect.toString();
    }


    public static boolean isAccessibility(int fromType) {
        // 十位数上不是0的时候；就说明是无障碍服务方式获取的；
        return Math.abs(fromType) >= 10 && (Math.abs(fromType) / 10 % 10) != 0;
    }

    public static boolean isOrderDistance(int fromType) {
        return fromType % 10 == ORDER_ROBOT_FROM_TYPE_DISTANCE;
    }

    public static boolean isCaptureWhole(int fromType) {
        return fromType % 10 == ORDER_ROBOT_FROM_TYPE_WHOLE;
    }

    public static boolean isCapturePhoneNum(int fromType) {
        return fromType % 10 == ORDER_ROBOT_FROM_TYPE_PHONE_NUMBER;
    }

    public static boolean isAgainCheck(int fromType) {
        return fromType % 10 == ORDER_ROBOT_FROM_TYPE_CHECK_AGAIN;
    }

    public static boolean isCaptureBottom(int fromType) {
        return fromType % 10 == ORDER_ROBOT_FROM_TYPE_BOTTOM;
    }

    public static boolean isCaptureBottomRioHash(int fromType) {
        return fromType % 10 == ORDER_ROBOT_FROM_TYPE_BOTTOM_FOR_RIO_HASH;
    }

    public static boolean isNeedAutoClick(int fromType) {
        return fromType >= 100;
    }

    public void resetTaxiPackageName(String curMainWindowAppPackageName) {
        taxiPackageName = packageName;
    }


    public static boolean isMainRectSamePos(MyRobotOrderBean myRobotOrderBean, MyRobotOrderBean curRobotOrderBean) {
        if (myRobotOrderBean == null || curRobotOrderBean == null) {
            return false;
        }
        if (Math.abs(myRobotOrderBean.mainTextRect.centerY() - curRobotOrderBean.mainTextRect.centerY()) < 20
                && Math.abs(myRobotOrderBean.mainTextRect.centerX() - curRobotOrderBean.mainTextRect.centerX()) < 20) {
            return true;
        }
        return false;
    }

    public static boolean isMainTextTipsSame(MyRobotOrderBean myRobotOrderBean, MyRobotOrderBean curRobotOrderBean) {
        if (myRobotOrderBean == null
                || curRobotOrderBean == null
                || myRobotOrderBean.mainTextStr == null) {
            return false;
        }
        if (myRobotOrderBean.mainTextStr.equals(curRobotOrderBean.mainTextStr)) {
            return true;
        }
        return false;
    }


    public boolean isCaptureTimeOk() {
        return System.currentTimeMillis() - captureTime < 3000;
    }


    public MyRobotOrderBean copy() {
        MyRobotOrderBean item = this;
        MyRobotOrderBean myRobotOrderBean = new MyRobotOrderBean();
        myRobotOrderBean.packageName = item.packageName;
        myRobotOrderBean.displayId = item.displayId;
        myRobotOrderBean.type = item.type;
        myRobotOrderBean.fromType = item.fromType;
        myRobotOrderBean.robotTipStr = item.robotTipStr;
        myRobotOrderBean.mainTextStr = item.mainTextStr;
        myRobotOrderBean.mainTextRect = new Rect(item.mainTextRect);
        myRobotOrderBean.taxiPackageName = item.taxiPackageName;
        myRobotOrderBean.expectRobotOrderType = item.expectRobotOrderType;
        myRobotOrderBean.pixRioHash = item.pixRioHash;
        myRobotOrderBean.captureTime = item.captureTime;

        return myRobotOrderBean;
    }


}