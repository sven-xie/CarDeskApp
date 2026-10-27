package com.sven.cardesk.order;

import com.sven.cardesk.core.base.CommonLogUtils;
import com.sven.cardesk.data.BaseBean;

import java.nio.ByteBuffer;
import java.util.LinkedHashSet;
import java.util.concurrent.LinkedBlockingDeque;

public class PhonePushVideoInfo extends BaseBean {

    private String pkgActName = "";
    private int windowUUID = 0;
    private double windowRadio = 0.0;
    private int deviceType = 0;
    private int videoPushSize = 1280;
    private int videoBitRate = 300 * 10000;
    private int videoFrameRate = 20;

    private int carWidth = 1920;
    private int carHeight = 1080;
    private int carDpi = 160;
    private float carDensity = 3.0F;

    private boolean isPhoneWholeCast = false;

    private boolean isUdpTransOk = false;

    private int videoPushWidth = 0;
    private int videoPushHeight = 0;

    private int displayId = 0;

    private int displayRotation = 0;

    // 是否流转到主窗口
    private boolean isFlowToMainDisplay = false;

    private int lastDisplayImePolicy = -1;

    private boolean isWindowRadioChanged;

    private int processUid;

    private LinkedBlockingDeque<ByteBuffer> sendVideoDeque = new LinkedBlockingDeque<>();

    private LinkedHashSet<Integer> taskIdSet = new LinkedHashSet<>();

    private MyRobotOrderBean curRobotOrderBean = new MyRobotOrderBean();
    private OpenGLRunner openGLRunner;

    public long lastHandleTouchTime = 0L;

    public int expectRobotOrderType = -1;

    public PhonePushVideoInfo() {
    }

    public PhonePushVideoInfo(String pkgActName, int windowUUID, double windowRadio,
                              boolean isUdpTransOk, int deviceType,
                              int videoPushSize, int videoBitRate, int videoFrameRate) {
        this.pkgActName = pkgActName;
        this.windowUUID = windowUUID;
        this.windowRadio = windowRadio;
        this.isUdpTransOk = isUdpTransOk;
        this.deviceType = deviceType;
        this.videoPushSize = videoPushSize;
        this.videoBitRate = videoBitRate;
        this.videoFrameRate = videoFrameRate;
    }

    public String getPkgActName() {
        return pkgActName;
    }

    public void setPkgActName(String pkgActName) {
        this.pkgActName = pkgActName;
    }

    public int getWindowUUID() {
        return windowUUID;
    }

    public void setWindowUUID(int windowUUID) {
        this.windowUUID = windowUUID;
    }

    public int getVideoPushWidth() {
        return videoPushWidth;
    }

    public void setVideoPushWidth(int videoPushWidth) {
        this.videoPushWidth = videoPushWidth;
    }

    public int getVideoPushHeight() {
        return videoPushHeight;
    }

    public void setVideoPushHeight(int videoPushHeight) {
        this.videoPushHeight = videoPushHeight;
    }

    public double getWindowRadio() {
        return windowRadio;
    }

    public void setWindowRadio(double windowRadio) {
        this.windowRadio = windowRadio;
    }

    public boolean isUdpTransOk() {
        return isUdpTransOk;
    }

    public void setUdpTransOk(boolean udpTransOk) {
        isUdpTransOk = udpTransOk;
    }

    public int getDeviceType() {
        return deviceType;
    }

    public void setDeviceType(int deviceType) {
        this.deviceType = deviceType;
    }

    public int getVideoPushSize() {
        return videoPushSize;
    }

    public void setVideoPushSize(int videoPushSize) {
        this.videoPushSize = videoPushSize;
    }

    public int getVideoBitRate() {
        return videoBitRate;
    }

    public void setVideoBitRate(int videoBitRate) {
        this.videoBitRate = videoBitRate;
    }

    public int getVideoFrameRate() {
        return videoFrameRate;
    }

    public void setVideoFrameRate(int videoFrameRate) {
        this.videoFrameRate = videoFrameRate;
    }

    public int getDisplayId() {
        return displayId;
    }

    public void setDisplayId(int displayId) {
        this.displayId = displayId;
    }

    public LinkedBlockingDeque<ByteBuffer> getSendVideoDeque() {
        return sendVideoDeque;
    }

    public void setSendVideoDeque(LinkedBlockingDeque<ByteBuffer> sendVideoDeque) {
        this.sendVideoDeque = sendVideoDeque;
    }

    public boolean isWindowRadioChanged() {
        return isWindowRadioChanged;
    }

    public void setWindowRadioChanged(boolean windowRadioChanged) {
        isWindowRadioChanged = windowRadioChanged;
    }

    public int getCarWidth() {
        return carWidth;
    }

    public void setCarWidth(int carWidth) {
        this.carWidth = carWidth;
    }

    public int getCarHeight() {
        return carHeight;
    }

    public void setCarHeight(int carHeight) {
        this.carHeight = carHeight;
    }

    public int getCarDpi() {
        return carDpi;
    }

    public void setCarDpi(int carDpi) {
        this.carDpi = carDpi;
    }

    public float getCarDensity() {
        return carDensity;
    }

    public void setCarDensity(float carDensity) {
        this.carDensity = carDensity;
    }

    public boolean isPhoneWholeCast() {
        return isPhoneWholeCast;
    }

    public void setPhoneWholeCast(boolean phoneWholeCast) {
        isPhoneWholeCast = phoneWholeCast;
    }

    public boolean isFlowToMainDisplay() {
        return isFlowToMainDisplay;
    }

    public void setFlowToMainDisplay(boolean flowToMainDisplay) {
        isFlowToMainDisplay = flowToMainDisplay;
    }

    public int getLastDisplayImePolicy() {
        return lastDisplayImePolicy;
    }

    public void setLastDisplayImePolicy(int lastDisplayImePolicy) {
        this.lastDisplayImePolicy = lastDisplayImePolicy;
    }

    public LinkedHashSet<Integer> getTaskIdSet() {
        return taskIdSet;
    }

    public void setTaskIdSet(LinkedHashSet<Integer> taskIdSet) {
        this.taskIdSet = taskIdSet;
    }


    public int getDisplayRotation() {
        return displayRotation;
    }

    public void setDisplayRotation(int displayRotation) {
        this.displayRotation = displayRotation;
    }

    public int getProcessUid() {
        return processUid;
    }

    public void setProcessUid(int processUid) {
        this.processUid = processUid;
    }

    public MyRobotOrderBean getCurRobotOrderBean() {
        return curRobotOrderBean;
    }

    public MyRobotOrderBean getClickCurRobotOrderBean() {
        if (openGLRunner != null) {
            int type = curRobotOrderBean.type;
            // 听单的按钮统一采用curPixRioHash获取MyRobotOrderBean; 因为收车按钮有些情况会识别到左边， 正常是在右边的，
            // 但是结束订单的时候，也会有个收车按钮（收车-继续接单情景）在左边，导致识别的位置不对；导致点击收车失效；
            MyRobotOrderBean clickCurRobotOrderBean = openGLRunner.getClickCurRobotOrderBean(type, openGLRunner.getCurrentPixRioHash());
            if (clickCurRobotOrderBean != null) {
                return clickCurRobotOrderBean;
            }
        }
        return curRobotOrderBean;
    }


    public void setCurRobotOrderBean(MyRobotOrderBean curRobotOrderBean) {
        this.curRobotOrderBean = curRobotOrderBean;
    }


    public void checkAndReCaptureOrderPageInfo(MyRobotOrderBean curRobotOrderBean) {
        if (curRobotOrderBean == null) {
            return;
        }
        if (openGLRunner != null) {
            openGLRunner.checkAndCaptureOrderPageInfo(curRobotOrderBean);
        }
    }

    public OpenGLRunner getOpenGLRunner() {
        return openGLRunner;
    }

    public void setOpenGLRunner(OpenGLRunner openGLRunner) {
        this.openGLRunner = openGLRunner;
    }

    public void startCheckOrderBottomUtilStatusChanged(long delayTime) {
        CommonLogUtils.logI("PhonePushVideoInfo startCheckOrderBottomUtilStatusChanged delayTime=" + delayTime);
        if (openGLRunner != null) {
            openGLRunner.startCheckOrderBottomUtilStatusChanged(false, MyRobotOrderBean.ORDER_ROBOT_FROM_TYPE_BOTTOM, delayTime);
        }
    }


    @Override
    public String toString() {
        return "PhoneShareDeviceInfo{" +
                "pkgActName='" + pkgActName + '\'' +
                ", windowUUID=" + windowUUID +
                ", videoShowWidth=" + videoPushWidth +
                ", videoShowHeight=" + videoPushHeight +
                ", windowRadio=" + windowRadio +
                ", isUdpTransOk=" + isUdpTransOk +
                ", deviceType=" + deviceType +
                ", maxPushSize=" + videoPushSize +
                ", videoBitRate=" + videoBitRate +
                ", videoFrameRate=" + videoFrameRate +
                ", displayId=" + displayId +
                ", carWidth=" + carWidth +
                ", carHeight=" + carHeight +
                ", carDpi=" + carDpi +
                ", carDensity=" + carDensity +
                ", displayRotation=" + displayRotation +
                ", isPhoneWholeCast=" + isPhoneWholeCast +
                ", isFlowToMainDisplay=" + isFlowToMainDisplay +
                ", lastDisplayImePolicy=" + lastDisplayImePolicy +
                ", processUid=" + processUid +
                '}';
    }


    public PhonePushVideoInfo copy() {
        PhonePushVideoInfo copy = new PhonePushVideoInfo();
        // 基本类型和String字段
        copy.pkgActName = this.pkgActName;
        copy.windowUUID = this.windowUUID;
        copy.windowRadio = this.windowRadio;
        copy.deviceType = this.deviceType;
        copy.videoPushSize = this.videoPushSize;
        copy.videoBitRate = this.videoBitRate;
        copy.videoFrameRate = this.videoFrameRate;
        copy.carWidth = this.carWidth;
        copy.carHeight = this.carHeight;
        copy.carDpi = this.carDpi;
        copy.carDensity = this.carDensity;
        copy.isPhoneWholeCast = this.isPhoneWholeCast;
        copy.isUdpTransOk = this.isUdpTransOk;
        copy.videoPushWidth = this.videoPushWidth;
        copy.videoPushHeight = this.videoPushHeight;
        copy.displayId = this.displayId;
        copy.displayRotation = this.displayRotation;
        copy.isFlowToMainDisplay = this.isFlowToMainDisplay;
        copy.lastDisplayImePolicy = this.lastDisplayImePolicy;
        copy.isWindowRadioChanged = this.isWindowRadioChanged;
        copy.processUid = this.processUid;

        if (this.curRobotOrderBean != null) {
            // 假设 MyRobotOrderBean 有 copy 方法
            copy.curRobotOrderBean = this.curRobotOrderBean;
        }

        if (this.taskIdSet != null) {
            copy.taskIdSet = new LinkedHashSet<>(this.taskIdSet);
        }
        return copy;
    }
}