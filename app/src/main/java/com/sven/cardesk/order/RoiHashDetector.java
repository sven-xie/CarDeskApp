package com.sven.cardesk.order;

import com.sven.cardesk.core.base.CommonLogUtils;

/**
 * ROI Hash检测器（组合PixelHashDetector和StructureHashDetector）
 * 两级检测策略：
 * 1. 第一级：PixelHashDetector - 快速检测任何像素变化
 * 2. 第二级：StructureHashDetector - 确认是否为真正的结构变化
 */
public class RoiHashDetector {

    private static final String TAG = "RoiHashDetector";

    private final NewPixelHashDetector pixelDetector;

    private PhonePushVideoInfo phonePushVideoInfo;
    private Listener listener;
    private boolean structureCheckEnabled = false;

    public interface Listener {
        /**
         * 第一级：检测到像素变化（任何微小变化）
         */
        void onPixelChanged(float hash, float diff);

        /**
         * 第二级：确认结构变化（过滤动画后的真正页面变化）
         */
        void onStructureChanged(float hash, float diff);

        /**
         * 检测到动画
         */
        void onAnimationDetected(float hash, float variance);

        /**
         * 检测到黑屏
         */
        void onBlackPage(boolean isBlack);
    }

    public RoiHashDetector() {
        pixelDetector = new NewPixelHashDetector();
    }

    // =========================================
    // 初始化
    // =========================================
    private float lastPixelHash;
    private float lastTempPixelHash;

    public void init(float bottomHeightScale) {
        CommonLogUtils.i("RoiHashDetector 开始初始化，bottomHeightScale=" + bottomHeightScale);
        pixelDetector.init(bottomHeightScale);
        // 设置像素检测回调
        pixelDetector.setListener(new NewPixelHashDetector.Listener() {
            @Override
            public void onPixelChanged(float hash, float diff) {
                if (listener != null) {
//                        CommonLogUtils.logI("roiHash changed pixel hash=" + hash + " diff=" + hashDiff);
                    listener.onPixelChanged(hash, diff);
                }
//                float hashDiff = Math.abs(hash - lastPixelHash);
////                CommonLogUtils.logI("roiHash changed hashDiff=" + hashDiff);
//                if (hashDiff > 0.06f) {
//                    lastPixelHash = hash;
//                    // 像素发生了较大变化，直接判断为页面结构变化了，直接去截图；
//                    if (listener != null) {
////                        CommonLogUtils.logI("roiHash changed pixel hash=" + hash + " diff=" + hashDiff);
//                        listener.onPixelChanged(hash, diff);
//                    }
//                    return;
//                }
//                lastTempPixelHash = hash;
//                // 触发结构检测
//                structureCheckEnabled = true;
            }

            @Override
            public void onBlackPage(boolean isBlack) {
                if (listener != null) {
                    listener.onBlackPage(isBlack);
                }
            }
        });

//        // 设置结构检测回调
//        structureDetector.setListener(new StructureHashDetector.Listener() {
//            @Override
//            public void onStructureChanged(float hash, float diff) {
//                lastPixelHash = lastTempPixelHash;
//                if (listener != null) {
////                    CommonLogUtils.logI("roiHash changed structure hash=" + hash + " diff=" + diff);
//                    listener.onStructureChanged(hash, diff);
//                }
//            }
//
//            @Override
//            public void onAnimationDetected(float hash, float variance) {
//                if (listener != null) {
//                    listener.onAnimationDetected(hash, variance);
//                }
//            }
//
//            @Override
//            public void onBlackPage() {
//                if (listener != null) {
//                    listener.onBlackPage();
//                }
//            }
//        });
    }

    public void setDetectFrameOneByOne(boolean detectFrameOneByOne) {
        pixelDetector.setDetectFrameOneByOne(detectFrameOneByOne);
    }

    public boolean isDetectFrameOneByOne() {
        return pixelDetector.isDetectFrameOneByOne();
    }

    // =========================================
    // 检测
    // =========================================

    public void detect(int oesTex, float[] matrix) {
        // 第一级：像素检测（始终执行）
        pixelDetector.detect(oesTex, matrix);
    }

    // =========================================
    // 配置
    // =========================================

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setPhonePushVideoInfo(PhonePushVideoInfo info) {
        this.phonePushVideoInfo = info;
    }

    public void setRoi(float left, float top, float right, float bottom) {
        pixelDetector.setRoi(left, top, right, bottom);
    }

    public void setBottomHeightScale(float bottomHeightScale) {
        pixelDetector.setBottomHeightScale(bottomHeightScale);
    }

    public float getCurDiff() {
        return pixelDetector.getCurrentDiff();
    }

    public float getCurrentPixRioHash() {
        return pixelDetector.getCurrentPixRioHash();
    }

    public float getLeftPixRioHash() {
        return pixelDetector.getLeftHash();
    }

    public float getRightPixRioHash() {
        return pixelDetector.getRightHash();
    }

    public float getCenterPixRioHash() {
        return pixelDetector.getCenterHash();
    }

    public float detectDirect(int textureId, float[] lastMatrix) {
        return pixelDetector.detectDirect(textureId, lastMatrix);
    }

    // =========================================
    // 释放
    // =========================================

    public void release() {
        CommonLogUtils.i("RoiHashDetector 释放检测器资源");
        pixelDetector.release();
        listener = null;
    }
}