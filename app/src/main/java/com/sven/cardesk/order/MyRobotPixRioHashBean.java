package com.sven.cardesk.order;

import android.os.Build;
import android.util.Pair;

import com.sven.cardesk.core.base.CommonLogUtils;
import com.sven.cardesk.data.BaseBean;

import java.util.ArrayList;

public class MyRobotPixRioHashBean extends BaseBean {
    private int type;
    private ArrayList<MyRobotOrderBean> pixRioHashList = new ArrayList<>();
    private MyRobotOrderBean tempRobotOrderBean;

    public int getType() {
        return type;
    }

    public void setType(int type) {
        this.type = type;
    }

    public void addPixRioHashList(MyRobotOrderBean myRobotOrderBean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return;
        }
        if (pixRioHashList == null) {
            pixRioHashList = new ArrayList<>();
        }

        float pixRioHash = myRobotOrderBean.pixRioHash;
        if (checkPixRioHashIsSame(pixRioHash) == null) {
            pixRioHashList.add(myRobotOrderBean);
            CommonLogUtils.logI("OpenGLRunner addPixRioHashList pixRioHash=" + pixRioHash + ";");
        }
    }


//    public MyRobotOrderBean checkPixRioHashIsListen(float pixRioHash) {
//        if (type != CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER) {
//            return null;
//        }
//        if (pixRioHashList != null) {
//            for (MyRobotOrderBean item : pixRioHashList) {
//                float pixRioHashItem = item.pixRioHash;
//                if (pixRioHash >= pixRioHashItem - 0.0025 && pixRioHash <= pixRioHashItem + 0.0025) {
//                    return item;
//                }
//            }
//        }
//        return null;
//    }


    public MyRobotOrderBean checkPixRioHashIsSame(float pixRioHash) {
        float hashGap = 0.0F;
        if (type == CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER) {
            hashGap = 0.0025F;
        }
        if (pixRioHashList != null) {
            for (MyRobotOrderBean item : pixRioHashList) {
                float pixRioHashItem = item.pixRioHash;
                if (pixRioHash >= pixRioHashItem - hashGap && pixRioHash <= pixRioHashItem + hashGap) {
                    return item;
                }
            }
        }
        return null;
    }


    public Pair<Float, Float> getMinMaxPixRioHash() {
        float min = 0F;
        float max = 0F;
        if (pixRioHashList != null) {
            for (MyRobotOrderBean item : pixRioHashList) {
                float pixRioHashItem = item.pixRioHash;
                if (max == 0 || min == 0) {
                    min = pixRioHashItem;
                    max = pixRioHashItem;
                } else {
                    if (pixRioHashItem < min) {
                        min = pixRioHashItem;
                    } else if (pixRioHashItem > max) {
                        max = pixRioHashItem;
                    }
                }
            }
        }
        return new Pair<>(min, max);
    }


//    public boolean checkPixRioHashIsNotListen(float pixRioHash) {
//        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
//            return false;
//        }
//        if (type != CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER) {
//            return false;
//        }
//
//        if (pixRioHashList == null || pixRioHashList.isEmpty()) {
//            return false;
//        }
//
//        for (MyRobotOrderBean item : pixRioHashList) {
//            float pixRioHashItem = item.pixRioHash;
//            if (pixRioHash >= pixRioHashItem - 0.06 && pixRioHash <= pixRioHashItem + 0.06) {
//                return false;
//            }
//        }
//        return true;
//    }

    public void resetPixRioHashList() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return;
        }
        if (type != CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER) {
            return;
        }
        if (pixRioHashList != null) {
            pixRioHashList.clear();
        }
    }

    public MyRobotOrderBean getMyRobotOrderBean(float pixRioHash) {
        if (pixRioHashList.isEmpty()) {
            return null;
        }
        return checkPixRioHashIsSame(pixRioHash);
    }

    public MyRobotOrderBean getOneRobotOrderBean() {
        if (pixRioHashList.isEmpty()) {
            return null;
        }
        return pixRioHashList.get(0);
    }

    public MyRobotOrderBean getTempRobotOrderBean() {
        return tempRobotOrderBean;
    }

    public void setTempRobotOrderBean(MyRobotOrderBean tempRobotOrderBean) {
        this.tempRobotOrderBean = tempRobotOrderBean;
    }

    @Override
    public String toString() {
        return "MyRobotPixRioHashBean{" +
                "type=" + type +
                ", tempRobotOrderBean=" + tempRobotOrderBean +
                ", pixRioHashList=" + pixRioHashList +
                '}';
    }
}