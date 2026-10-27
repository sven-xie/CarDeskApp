package com.sven.cardesk.order;

import com.sven.cardesk.data.BaseBean;

import java.util.ArrayList;
import java.util.List;

public class MyCarConfigBean extends BaseBean {
    private int version;
    private String apkUrl;
    private int betaVersion;
    private String betaApkUrl;

    private int carLinkVersion;
    private String carLinkApkUrl;
    private String updateContent;
    private boolean isForce;

    private String controlBtnText;
    private String controlPreText;

    // 当天最多的激励获取次数；
    private int maxRewardNum;

    private boolean isMyLoverLinLin = false;

    private ArrayList<MyRobotOrderRuleBean> robotOrderRules;

    private ArrayList<String> robotPackageNameList;

    private int transType = CommonConstants.VIDEO_TRANS_TYPE_UDP;

    private List<PriceItemBean> prices;

    private int isStoreCheckClose = 0;

    private String trafficLight = "";

    private int agentStatus = 1;


    public int getVersion() {
        return version;
    }

    public void setVersion(int version) {
        this.version = version;
    }

    public String getApkUrl() {
        return apkUrl;
    }

    public void setApkUrl(String apkUrl) {
        this.apkUrl = apkUrl;
    }

    public String getUpdateContent() {
        return updateContent;
    }

    public void setUpdateContent(String updateContent) {
        this.updateContent = updateContent;
    }

    public boolean isForce() {
        return isForce;
    }

    public void setForce(boolean force) {
        isForce = force;
    }

    public List<PriceItemBean> getPrices() {
        return prices;
    }

    public int getTransType() {
        return transType;
    }

    public void setTransType(int transType) {
        this.transType = transType;
    }

    public String getControlBtnText() {
        return controlBtnText;
    }

    public void setControlBtnText(String controlBtnText) {
        this.controlBtnText = controlBtnText;
    }

    public String getControlPreText() {
        return controlPreText;
    }

    public void setControlPreText(String controlPreText) {
        this.controlPreText = controlPreText;
    }


    public int getIsStoreCheckClose() {
        return isStoreCheckClose;
    }

    public void setIsStoreCheckClose(int isStoreCheckClose) {
        this.isStoreCheckClose = isStoreCheckClose;
    }

    public int getBetaVersion() {
        return betaVersion;
    }

    public void setBetaVersion(int betaVersion) {
        this.betaVersion = betaVersion;
    }

    public String getBetaApkUrl() {
        return betaApkUrl;
    }

    public void setBetaApkUrl(String betaApkUrl) {
        this.betaApkUrl = betaApkUrl;
    }

    public int getCarLinkVersion() {
        return carLinkVersion;
    }

    public void setCarLinkVersion(int carLinkVersion) {
        this.carLinkVersion = carLinkVersion;
    }

    public String getCarLinkApkUrl() {
        return carLinkApkUrl;
    }

    public void setCarLinkApkUrl(String carLinkApkUrl) {
        this.carLinkApkUrl = carLinkApkUrl;
    }

    public int getMaxRewardNum() {
        return maxRewardNum;
    }

    public boolean isMyLoverLinLin() {
        return isMyLoverLinLin;
    }

    public void setMyLoverLinLin(boolean myLoverLinLin) {
        isMyLoverLinLin = myLoverLinLin;
    }

    public ArrayList<MyRobotOrderRuleBean> getRobotOrderRules() {
        return robotOrderRules;
    }

    public ArrayList<String> getRobotPackageNameList() {
        return robotPackageNameList;
    }


    public String getTrafficLight() {
        return trafficLight;
    }

    public void setTrafficLight(String trafficLight) {
        this.trafficLight = trafficLight;
    }

    public int getAgentStatus() {
        return agentStatus;
    }

    public void setAgentStatus(int agentStatus) {
        this.agentStatus = agentStatus;
    }

    @Override
    public String toString() {
        return "MyCarConfigBean{" +
                ", version=" + version +
                ", apkUrl='" + apkUrl + '\'' +
                ", betaVersion=" + betaVersion +
                ", betaApkUrl='" + betaApkUrl + '\'' +
                ", carLinkVersion=" + carLinkVersion +
                ", carLinkApkUrl='" + carLinkApkUrl + '\'' +
                ", updateContent='" + updateContent + '\'' +
                ", isForce=" + isForce +
                ", controlBtnText='" + controlBtnText + '\'' +
                ", controlPreText='" + controlPreText + '\'' +
                ", maxRewardNum=" + maxRewardNum +
                ", isMyLoverLinLin=" + isMyLoverLinLin +
                ", robotOrderRules=" + robotOrderRules +
                ", robotPackageNameList=" + robotPackageNameList +
                ", transType=" + transType +
                ", prices=" + prices +
                ", isStoreCheckClose=" + isStoreCheckClose +
                ", trafficLight=" + trafficLight +
                ", agentStatus=" + agentStatus +
                '}';
    }
}