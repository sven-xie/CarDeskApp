package com.sven.cardesk.order;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Build;
import android.os.SharedMemory;
import android.text.TextUtils;

import androidx.annotation.Nullable;

import com.sven.cardesk.core.base.CommonCastUtils;
import com.sven.cardesk.core.base.CommonLogUtils;
import com.sven.cardesk.orderassistant.OrderOcrHelper;
import com.sven.cardesk.orderassistant.OrderTextGroup;
import com.sven.cardesk.orderassistant.OrderTextLine;

import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

public class RemoteAdbManager {
    public int curTopWindowUUID;

    public static RemoteAdbManager getInstance() {
        return Holder.instance;
    }

    public MyCarConfigBean myCarConfigBean;

    private final ConcurrentHashMap<Integer, PhonePushVideoInfo> phonePushVideoInfoMap = new ConcurrentHashMap<>();

    private static class Holder {
        private static final RemoteAdbManager instance = new RemoteAdbManager();
    }

    public boolean isDriverApp(String packageName) {
        if (TextUtils.isEmpty(packageName)) {
            return false;
        }
        if (CommonCastUtils.isDiverApp(packageName)) {
            return true;
        }
        //包名带有driver
        if (packageName.contains("driver")) {
            return true;
        }
        return false;
    }

    public ArrayList<MyRobotOrderRuleBean> getMyRobotOrderRuleBeans() {
        return MyRobotOrderRuleBean.getRuleDataList(myCarConfigBean);
    }


    public ArrayList<String> getRobotPackageNameList() {
        if (myCarConfigBean == null || myCarConfigBean.getRobotOrderRules() == null) {
            return new ArrayList<>();
        }
        return myCarConfigBean.getRobotPackageNameList();
    }

    public ConcurrentHashMap<Integer, PhonePushVideoInfo> getPhonePushVideoInfoMap() {
        return phonePushVideoInfoMap;
    }

    @Nullable
    public PhonePushVideoInfo getPhonePushVideoInfo(int windowUUID) {
        return phonePushVideoInfoMap.get(windowUUID);
    }

    @Nullable
    public PhonePushVideoInfo getPhonePushVideoInfoByDisplayId(int displayId) {
        for (PhonePushVideoInfo phonePushVideoInfo : phonePushVideoInfoMap.values()) {
            if (phonePushVideoInfo.getDisplayId() == displayId) {
                return phonePushVideoInfo;
            }
        }
        return null;
    }

    @Nullable
    public PhonePushVideoInfo getCurPhonePushVideoInfo() {
        return phonePushVideoInfoMap.get(RemoteAdbManager.getInstance().curTopWindowUUID);
    }

    @Nullable
    public PhonePushVideoInfo getPhonePushVideoInfo(String packageName) {
        try {
            for (PhonePushVideoInfo item : phonePushVideoInfoMap.values()) {
                if (item.getPkgActName().equals(packageName)) {
                    return item;
                }
            }
        } catch (Throwable ignore) {
        }
        return null;
    }


    // 执行 CarPhoneExtention 在手机端所做的 OCR + 分类逻辑，然后把识别出的 bean
    // 交给车机端的编排器（RemoteRobotOrderHelper）。
    public void checkAndSyncOCRResultToCar(RobotOrderOcrBean robotOrderOcrBean) {
        try {
            if (robotOrderOcrBean == null) {
                return;
            }
            SharedMemory sharedMemory = robotOrderOcrBean.getSharedMemory();
            if (sharedMemory == null) {
                return;
            }
            CommonLogUtils.i("RemoteAdbManager 开始处理 OCR 同步结果");

            MyRobotOrderBean myRobotOrderBean = new MyRobotOrderBean();
            myRobotOrderBean.packageName = robotOrderOcrBean.getPackageName();
            myRobotOrderBean.fromType = robotOrderOcrBean.getFromType();
            myRobotOrderBean.taxiPackageName = robotOrderOcrBean.getTaxiPackageName();
            myRobotOrderBean.expectRobotOrderType = robotOrderOcrBean.getExpectRobotOrderType();
            myRobotOrderBean.pixRioHash = robotOrderOcrBean.getPixRioHash();
            long captureTime = robotOrderOcrBean.getCaptureTime();
            myRobotOrderBean.captureTime = captureTime;

            if (System.currentTimeMillis() - captureTime > 3000) {
                // 时间间隔太久，没有实时性，忽略不处理；
                CommonLogUtils.i("RemoteAdbManager OCR 结果已超时，忽略处理");
                myRobotOrderBean.type = -3;
                RemoteRobotOrderHelper.getInstance().dealWithMyRobotOrderBean(myRobotOrderBean);
                return;
            }

            Bitmap bitmap = decodeSharedMemory(
                    sharedMemory,
                    robotOrderOcrBean.getBitmapWidth(),
                    robotOrderOcrBean.getBitmapHeight()
            );
            if (bitmap == null) {
                CommonLogUtils.i("RemoteAdbManager 解码 OCR 位图失败，忽略处理");
                return;
            }
            List<OrderTextGroup> groups;
            try {
                groups = OrderOcrHelper.INSTANCE.recognize(bitmap, 5000L);
            } finally {
                if (!bitmap.isRecycled()) {
                    bitmap.recycle();
                }
            }
            if (groups == null || groups.isEmpty()) {
                CommonLogUtils.i("RemoteAdbManager OCR 识别结果为空");
                myRobotOrderBean.type = -4;
                RemoteRobotOrderHelper.getInstance().dealWithMyRobotOrderBean(myRobotOrderBean);
                return;
            }

            CommonLogUtils.i("RemoteAdbManager OCR 识别完成，文本组数量=" + groups.size());

            List<NodeTextLineInfo> lines = toNodeTextLines(groups);
            RobotOrderOcrDeal.dealWithOcrText(
                    robotOrderOcrBean,
                    myRobotOrderBean,
                    robotOrderOcrBean.getBitmapWidth(),
                    robotOrderOcrBean.getBitmapHeight(),
                    lines,
                    getMyRobotOrderRuleBeans()
            );
            RemoteRobotOrderHelper.getInstance().dealWithMyRobotOrderBean(myRobotOrderBean);
        } catch (Throwable t) {
            CommonLogUtils.logI("RemoteAdbManager checkAndSyncOCRResultToCar error=" + t);
        }
    }

    private static Bitmap decodeSharedMemory(SharedMemory sharedMemory, int width, int height) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1 || width <= 0 || height <= 0) {
            return null;
        }
        ByteBuffer buffer = null;
        try {
            buffer = sharedMemory.mapReadOnly();
            buffer.rewind();
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            bitmap.copyPixelsFromBuffer(buffer);
            return bitmap;
        } catch (Throwable t) {
            CommonLogUtils.logI("RemoteAdbManager decodeSharedMemory error=" + t);
            return null;
        } finally {
            if (buffer != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                try {
                    SharedMemory.unmap(buffer);
                } catch (Throwable ignore) {
                }
            }
        }
    }

    private static List<NodeTextLineInfo> toNodeTextLines(List<OrderTextGroup> groups) {
        ArrayList<NodeTextLineInfo> lines = new ArrayList<>(groups.size());
        for (OrderTextGroup group : groups) {
            ArrayList<NodeTextInfo> items = new ArrayList<>();
            for (OrderTextLine line : group.getLines()) {
                items.add(new NodeTextInfo(
                        line.getText(),
                        new Rect(line.getRect()),
                        line.getConfidence()
                ));
            }
            lines.add(new NodeTextLineInfo(group.getText(), items));
        }
        return lines;
    }

    public interface RobotOrderStatusListener {
        void onRobotOrderStatus(MyRobotOrderBean bean);
    }

    private volatile RobotOrderStatusListener sStatusListener;

    public void setRobotOrderStatusListener(RobotOrderStatusListener listener) {
        CommonLogUtils.i("RemoteAdbManager 注册机器人订单状态监听");
        sStatusListener = listener;
    }

    public void sendStatusDataToOthers(String action, String dataStr) {
        try {
            JSONObject json = new JSONObject();
            json.put("action", action);
            json.put("dataStr", dataStr);
            JSONObject jsonObject = new JSONObject();
            jsonObject.put("type", CommonConstants.NEW_PARAM_PHONE_CAR_ACTION_TYPE);
            jsonObject.put("data", json.toString());
            if (dataStr != null && dataStr.length() > 300) {
                CommonLogUtils.logI("RemoteAdbManager sendStatusDataToOthers action=" + action);
            } else {
                CommonLogUtils.logI("RemoteAdbManager sendStatusDataToOthers action=" + action + ";dataStr=" + dataStr);
            }
            if ("ACTION_ROBOT_ORDER_WINDOW_INFO".equals(action) && dataStr != null) {
                RobotOrderStatusListener listener = sStatusListener;
                if (listener != null) {
                    MyRobotOrderBean bean = new com.google.gson.Gson()
                            .fromJson(dataStr, MyRobotOrderBean.class);
                    if (bean != null) {
                        listener.onRobotOrderStatus(bean);
                    }
                }
            }
        } catch (Throwable ignore) {
        }
    }
}
