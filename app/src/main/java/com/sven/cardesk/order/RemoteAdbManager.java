package com.sven.cardesk.order;

import android.text.TextUtils;

import androidx.annotation.Nullable;

import com.sven.cardesk.core.base.CommonCastUtils;
import com.sven.cardesk.core.base.CommonLogUtils;

import org.json.JSONObject;

import java.util.ArrayList;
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
        } catch (Throwable ignore) {
        }
    }
}
