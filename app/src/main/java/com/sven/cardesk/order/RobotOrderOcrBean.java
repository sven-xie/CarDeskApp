package com.sven.cardesk.order;


import android.os.Build;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.SharedMemory;
import android.util.Log;

import com.sven.cardesk.data.BaseBean;

import java.util.Objects;

/**
 * OCR识别请求Bean
 * 用于传递屏幕截图数据及OCR识别参数
 */
public class RobotOrderOcrBean extends BaseBean implements Parcelable {
    private static final String TAG = "RobotOrderOcrBean";

    // OCR识别类型常量
    public static final int TYPE_WHOLE_PAGE = 1;      // 整页识别
    public static final int TYPE_ORDER_DISTANCE = 2;  // 行程剩余时间
    public static final int TYPE_BOTTOM_BUTTON = 0;   // 底部按钮状态

    // 偏移量（用于区分不同类型的变体）
    public static final int OFFSET_NORMAL = 0;
    public static final int OFFSET_VARIANT = 10;

    // 字段
    private String packageName = "";
    private String taxiPackageName = "";
    private SharedMemory sharedMemory;
    private int videoPushWidth = 0;
    private int videoPushHeight = 0;

    private int bitmapWidth = 1;
    private int bitmapHeight = 1;
    private float capturePosYScale = 0.8f;
    private float captureHeightScale = 0.2f;
    private int fromType = -1;

    private long captureTime = 0;
    private float pixRioHash = 0;

    // 二次确认的时候希望识别到是对应的type 之后，马上就去点击的这个状态对应的按钮
    private int expectRobotOrderType = -1;

    public RobotOrderOcrBean() {
    }

    // ==================== Parcelable 实现 ====================

    protected RobotOrderOcrBean(Parcel in) {
        packageName = in.readString();
        taxiPackageName = in.readString();
        // SharedMemory 实现了 Parcelable，可直接读取
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            sharedMemory = in.readParcelable(SharedMemory.class.getClassLoader());
        }
        videoPushWidth = in.readInt();
        videoPushHeight = in.readInt();
        bitmapWidth = in.readInt();
        bitmapHeight = in.readInt();
        capturePosYScale = in.readFloat();
        captureHeightScale = in.readFloat();
        captureTime = in.readLong();
        fromType = in.readInt();
        pixRioHash = in.readFloat();
        expectRobotOrderType = in.readInt();
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeString(packageName);
        dest.writeString(taxiPackageName);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            dest.writeParcelable(sharedMemory, flags);
        }
        dest.writeInt(videoPushWidth);
        dest.writeInt(videoPushHeight);
        dest.writeInt(bitmapWidth);
        dest.writeInt(bitmapHeight);
        dest.writeFloat(capturePosYScale);
        dest.writeFloat(captureHeightScale);
        dest.writeLong(captureTime);
        dest.writeInt(fromType);
        dest.writeFloat(pixRioHash);
        dest.writeInt(expectRobotOrderType);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<RobotOrderOcrBean> CREATOR = new Creator<RobotOrderOcrBean>() {
        @Override
        public RobotOrderOcrBean createFromParcel(Parcel in) {
            return new RobotOrderOcrBean(in);
        }

        @Override
        public RobotOrderOcrBean[] newArray(int size) {
            return new RobotOrderOcrBean[size];
        }
    };

    // ==================== Getters & Setters ====================

    public String getPackageName() {
        return packageName == null ? "" : packageName;
    }

    public void setPackageName(String packageName) {
        this.packageName = packageName;
    }

    public String getTaxiPackageName() {
        return taxiPackageName;
    }

    public void setTaxiPackageName(String taxiPackageName) {
        this.taxiPackageName = taxiPackageName;
    }

    public SharedMemory getSharedMemory() {
        return sharedMemory;
    }

    public void setSharedMemory(SharedMemory sharedMemory) {
        this.sharedMemory = sharedMemory;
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

    public float getCapturePosYScale() {
        return capturePosYScale;
    }

    public void setCapturePosYScale(float capturePosYScale) {
        this.capturePosYScale = capturePosYScale;
    }

    public float getCaptureHeightScale() {
        return captureHeightScale;
    }

    public void setCaptureHeightScale(float captureHeightScale) {
        this.captureHeightScale = captureHeightScale;
    }

    public int getFromType() {
        return fromType;
    }

    public void setFromType(int fromType) {
        this.fromType = fromType;
    }

    // ==================== 业务判断方法 ====================

    /**
     * 获取基础类型（去掉偏移量）
     */
    public int getBaseType() {
        return fromType % 10;
    }

    /**
     * 判断是否为整页识别类型
     */
    public boolean isWholePage() {
        return getBaseType() == TYPE_WHOLE_PAGE;
    }

    /**
     * 判断是否为行程距离查询
     */
    public boolean isOrderDistance() {
        return getBaseType() == TYPE_ORDER_DISTANCE;
    }

    /**
     * 判断是否为底部按钮状态查询
     */
    public boolean isBottomButton() {
        return getBaseType() == TYPE_BOTTOM_BUTTON;
    }

    /**
     * 判断是否为变体类型（带偏移量）
     */
    public boolean isVariant() {
        return fromType >= OFFSET_VARIANT;
    }

    public int getBitmapWidth() {
        return bitmapWidth;
    }

    public void setBitmapWidth(int bitmapWidth) {
        this.bitmapWidth = bitmapWidth;
    }

    public int getBitmapHeight() {
        return bitmapHeight;
    }

    public void setBitmapHeight(int bitmapHeight) {
        this.bitmapHeight = bitmapHeight;
    }

    public long getCaptureTime() {
        return captureTime;
    }

    public void setCaptureTime(long captureTime) {
        this.captureTime = captureTime;
    }

    public float getPixRioHash() {
        return pixRioHash;
    }

    public void setPixRioHash(float pixRioHash) {
        this.pixRioHash = pixRioHash;
    }

    public int getExpectRobotOrderType() {
        return expectRobotOrderType;
    }

    public void setExpectRobotOrderType(int expectRobotOrderType) {
        this.expectRobotOrderType = expectRobotOrderType;
    }

    /**
     * 验证数据有效性
     */
    public boolean isValid() {
        return packageName != null && !packageName.isEmpty()
                && sharedMemory != null
                && videoPushWidth > 0
                && videoPushHeight > 0
                && fromType >= 0;
    }

    // ==================== 内存管理 ====================

    /**
     * 释放 SharedMemory
     */
    public void releaseSharedMemory() {
        if (sharedMemory != null) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    sharedMemory.close();
                }
            } catch (Exception e) {
                Log.e(TAG, "释放 SharedMemory 失败", e);
            } finally {
                sharedMemory = null;
            }
        }
    }

    /**
     * 深拷贝（共享内存除外，因为不能复制）
     */
    public RobotOrderOcrBean deepCopy() {
        RobotOrderOcrBean copy = new RobotOrderOcrBean();
        copy.packageName = this.packageName;
        copy.taxiPackageName = this.taxiPackageName;
        copy.sharedMemory = this.sharedMemory; // 注意：这是引用传递
        copy.videoPushWidth = this.videoPushWidth;
        copy.videoPushHeight = this.videoPushHeight;
        copy.capturePosYScale = this.capturePosYScale;
        copy.captureHeightScale = this.captureHeightScale;
        copy.captureTime = this.captureTime;
        copy.fromType = this.fromType;
        copy.pixRioHash = this.pixRioHash;
        copy.expectRobotOrderType = this.expectRobotOrderType;
        return copy;
    }

    // ==================== toString ====================

    @Override
    public String toString() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            return "RobotOrderOcrBean{" +
                    "packageName='" + packageName + '\'' +
                    "taxiPackageName='" + taxiPackageName + '\'' +
                    ", hasSharedMemory=" + (sharedMemory != null) +
                    ", sharedMemorySize=" + (sharedMemory != null ? sharedMemory.getSize() : 0) +
                    ", videoPushWidth=" + videoPushWidth +
                    ", videoPushHeight=" + videoPushHeight +
                    ", bitmapWidth=" + bitmapWidth +
                    ", bitmapHeight=" + bitmapHeight +
                    ", capturePosYScale=" + capturePosYScale +
                    ", captureHeightScale=" + captureHeightScale +
                    ", fromType=" + fromType +
                    ", captureTime=" + captureTime +
                    ", pixRioHash=" + pixRioHash +
                    ", expectRobotOrderType=" + expectRobotOrderType +
                    ", baseType=" + getBaseType() +
                    ", isWholePage=" + isWholePage() +
                    ", isOrderDistance=" + isOrderDistance() +
                    '}';
        }
        return "";
    }

    // ==================== equals & hashCode ====================

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;

        RobotOrderOcrBean that = (RobotOrderOcrBean) o;

        if (videoPushWidth != that.videoPushWidth) return false;
        if (videoPushHeight != that.videoPushHeight) return false;
        if (Float.compare(that.capturePosYScale, capturePosYScale) != 0) return false;
        if (Float.compare(that.captureHeightScale, captureHeightScale) != 0) return false;
        if (fromType != that.fromType) return false;
        return Objects.equals(packageName, that.packageName);
    }

    @Override
    public int hashCode() {
        int result = packageName != null ? packageName.hashCode() : 0;
        result = 31 * result + videoPushWidth;
        result = 31 * result + videoPushHeight;
        result = 31 * result + (capturePosYScale != 0.0f ? Float.floatToIntBits(capturePosYScale) : 0);
        result = 31 * result + (captureHeightScale != 0.0f ? Float.floatToIntBits(captureHeightScale) : 0);
        result = 31 * result + fromType;
        return result;
    }
}