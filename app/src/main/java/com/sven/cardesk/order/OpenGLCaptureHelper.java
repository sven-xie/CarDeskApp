package com.sven.cardesk.order;

import android.opengl.GLES20;
import android.os.Build;
import android.os.SharedMemory;

import com.sven.cardesk.core.base.CommonLogUtils;

import java.nio.ByteBuffer;

public class OpenGLCaptureHelper {
    private PhonePushVideoInfo phonePushVideoInfo;
    private Size inputSize;
    private SimpleCaptureFilter wholeFilter;
    // 屏幕截图
    private int ocrWholeFbo;
    private int ocrWholeTex;
    private SharedMemory roiWholeShareMemory;
    private int ocrWholeW = 320;
    private int ocrWholeH = 180;


    private BottomRoiCaptureFilter roiBottomFilter;
    private int roiBottomFbo;
    private int roiBottomTex;
    private SharedMemory roiBottomShareMemory;
    private int roiBottomW;
    private int roiBottomH;
    private float captureHeightScale = 0.2f;
    private float capturePosYScale = 0.8f;
    private int adjustBottomCaptureTopStatus = 0;


//    private float captureHeightScaleTop = 0.8f;
//    private float capturePosYScaleTop = 0.0f;


//    private TopRoiCaptureFilter roiTopFilter;
//    private int roiTopFbo;
//    private int roiTopTex;

    private SharedMemory roiTopShareMemory;
    private int roiTopW;
    private int roiTopH;


    public void init(PhonePushVideoInfo phonePushVideoInfo, Size inputSize, float bottomHeightScale) {
        CommonLogUtils.logI("OpenGLCaptureHelper init 开始 inputSize=" + inputSize.getWidth() + "x" + inputSize.getHeight()
                + ";bottomHeightScale=" + bottomHeightScale);
        this.phonePushVideoInfo = phonePushVideoInfo;
        this.inputSize = inputSize;
        this.captureHeightScale = bottomHeightScale;
        wholeFilter = new SimpleCaptureFilter();
        wholeFilter.init();

        roiBottomFilter = new BottomRoiCaptureFilter();
        roiBottomFilter.init();

//        roiTopFilter = new TopRoiCaptureFilter();
//        roiTopFilter.init();

        initFboData(inputSize);
        CommonLogUtils.logI("OpenGLCaptureHelper init 完成");
    }

    public void initFboData(Size inputSize) {

        initWholeRoi(inputSize);

        initBottomRoi(inputSize);

//        initTopRoi(inputSize);
    }

    public void resetBottomHeightScale(float captureHeightScale, float capturePosYScale) {
        this.captureHeightScale = captureHeightScale;
        this.capturePosYScale = capturePosYScale;
        CommonLogUtils.logI("OpenGLCaptureHelper resetBottomHeightScale capturePosYScale=" + capturePosYScale + ";captureHeightScale=" + captureHeightScale);
        initBottomRoi(inputSize);
    }

//    public void resetTopHeightScale(float captureHeightScaleTop, float capturePosYScaleTop) {
//        this.captureHeightScaleTop = captureHeightScaleTop;
//        this.capturePosYScaleTop = capturePosYScaleTop;
//        CommonLogUtils.logI("OpenGLCaptureHelper resetTopHeightScale capturePosYScaleTop=" + capturePosYScaleTop + ";captureHeightScaleTop=" + captureHeightScaleTop);

    /// /        initTopRoi(inputSize);
//    }
    public void resetParam() {
        this.captureHeightScale = 0.2f;
        this.capturePosYScale = 0.8f;
//        initTopRoi(inputSize);
        initBottomRoi(inputSize);
        CommonLogUtils.logI("OpenGLCaptureHelper resetParam");
    }

    private void initWholeRoi(Size inputSize) {

//        float scale = 1280F / Math.max(inputSize.getWidth(), inputSize.getHeight());
        float scale = 1.0F;
        ocrWholeW = Math.round(inputSize.getWidth() * scale);
        ocrWholeH = Math.round(inputSize.getHeight() * scale);

        CommonLogUtils.logI("OpenGLCaptureHelper initWholeRoi ocrWholeW=" + ocrWholeW + ";ocrWholeH=" + ocrWholeH);

        int[] f = new int[1];
        int[] t = new int[1];
        GLES20.glGenFramebuffers(1, f, 0);
        GLES20.glGenTextures(1, t, 0);
        ocrWholeFbo = f[0];
        ocrWholeTex = t[0];

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ocrWholeTex);
        // 关键：纹理大小必须等于缩放后的 ocrW/ocrH
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, ocrWholeW, ocrWholeH, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ocrWholeFbo);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, ocrWholeTex, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                if (roiWholeShareMemory != null) {
                    roiWholeShareMemory.close();
                }
                roiWholeShareMemory = SharedMemory.create(phonePushVideoInfo.getPkgActName() + "roiWholeShareMemory", ocrWholeW * ocrWholeH * 4);
            }
        } catch (Throwable error) {
            CommonLogUtils.logI("OpenGLCaptureHelper roiWholeShareMemory fail=" + error);
        }
    }


    float[] captureMatrix = new float[16];

    public void captureWholeROI(int textureId, OpenGLRunner.CaptureCallback callback) {

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) {
            return;
        }

        try {

            CommonLogUtils.logI("OpenGLCaptureHelper doWholeCapture start");
            // 绑定截图专用的 FBO
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ocrWholeFbo);
            GLES20.glViewport(0, 0, ocrWholeW, ocrWholeH);

            // 清屏颜色设为黑色（不透明）
            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

            android.opengl.Matrix.setIdentityM(captureMatrix, 0);
            wholeFilter.draw(textureId, captureMatrix, ocrWholeW, ocrWholeH);
            ByteBuffer ocrWholeBuf = roiWholeShareMemory.mapReadWrite();
            ocrWholeBuf.clear();
            // 读取像素
            GLES20.glReadPixels(0, 0, ocrWholeW, ocrWholeH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, ocrWholeBuf);
            SharedMemory.unmap(ocrWholeBuf);

            CommonLogUtils.logI("OpenGLCaptureHelper doWholeCapture end");

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            // 回调
            callback.onCaptured(roiWholeShareMemory, ocrWholeW, ocrWholeH, 0F, 1F, -1f);
        } catch (Throwable t) {
            CommonLogUtils.logI("OpenGLCaptureHelper doWholeCapture fail=" + t);
        }
    }


    private void initBottomRoi(Size inputSize) {

        roiBottomW = inputSize.getWidth();

        // ⭐ 只保留20%高度
        roiBottomH = (int) (inputSize.getHeight() * captureHeightScale);

        CommonLogUtils.logI("OpenGLCaptureHelper initBottomRoi roiBottomW=" + roiBottomW + ";roiBottomH=" + roiBottomH);

        int[] f = new int[1];
        int[] t = new int[1];

        GLES20.glGenFramebuffers(1, f, 0);
        GLES20.glGenTextures(1, t, 0);

        roiBottomFbo = f[0];
        roiBottomTex = t[0];

        GLES20.glBindTexture(
                GLES20.GL_TEXTURE_2D,
                roiBottomTex
        );

        GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D,
                0,
                GLES20.GL_RGBA,
                roiBottomW,
                roiBottomH,
                0,
                GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE,
                null
        );

        GLES20.glTexParameteri(
                GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_MIN_FILTER,
                GLES20.GL_LINEAR
        );

        GLES20.glTexParameteri(
                GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_MAG_FILTER,
                GLES20.GL_LINEAR
        );

        GLES20.glBindFramebuffer(
                GLES20.GL_FRAMEBUFFER,
                roiBottomFbo
        );

        GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER,
                GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D,
                roiBottomTex,
                0
        );

        GLES20.glBindFramebuffer(
                GLES20.GL_FRAMEBUFFER,
                0
        );

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                if (roiBottomShareMemory != null) {
                    roiBottomShareMemory.close();
                }
                roiBottomShareMemory = SharedMemory.create(phonePushVideoInfo.getPkgActName() + "roiBottomShareMemory", roiBottomW * roiBottomH * 4);
            }
        } catch (Throwable error) {
            CommonLogUtils.logI("OpenGLCaptureHelper roiBottomShareMemory fail=" + error);
        }
    }

    public void captureBottomROI(
            int textureId,
            OpenGLRunner.CaptureCallback callback
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) {
            return;
        }
        CommonLogUtils.logI("OpenGLCaptureHelper captureBottomROI start");
        try {
            GLES20.glBindFramebuffer(
                    GLES20.GL_FRAMEBUFFER,
                    roiBottomFbo
            );

            GLES20.glViewport(
                    0,
                    0,
                    roiBottomW,
                    roiBottomH
            );

            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

            float capturePosTop = capturePosYScale;
            float capturePosBottom = capturePosYScale + captureHeightScale;

            if (capturePosTop != 0.8F) {
                if (adjustBottomCaptureTopStatus % 3 == 1) {
                    capturePosTop = capturePosTop - captureHeightScale * 0.1F;
                    capturePosBottom = capturePosBottom - captureHeightScale * 0.1F;
                } else if (adjustBottomCaptureTopStatus % 3 == 2) {
                    capturePosTop = capturePosTop - captureHeightScale * 0.05F;
                    capturePosBottom = capturePosBottom - captureHeightScale * 0.05F;
                }
            }

            // ⭐ 只截图底部0.8~1.0
            roiBottomFilter.draw(
                    textureId,
                    capturePosTop,
                    capturePosBottom
            );

            ByteBuffer roiBottomBuf = roiBottomShareMemory.mapReadWrite();
            roiBottomBuf.clear();

            GLES20.glReadPixels(
                    0,
                    0,
                    roiBottomW,
                    roiBottomH,
                    GLES20.GL_RGBA,
                    GLES20.GL_UNSIGNED_BYTE,
                    roiBottomBuf
            );

            SharedMemory.unmap(roiBottomBuf);

            GLES20.glBindFramebuffer(
                    GLES20.GL_FRAMEBUFFER,
                    0
            );
            CommonLogUtils.logI("OpenGLCaptureHelper captureBottomROI end");

            callback.onCaptured(
                    roiBottomShareMemory,
                    roiBottomW,
                    roiBottomH,
                    capturePosTop,
                    captureHeightScale,
                    -1f
            );
        } catch (Throwable t) {
            CommonLogUtils.logI("OpenGLCaptureHelper captureBottomROI fail=" + t);
        }
    }

//    private void initTopRoi(Size inputSize) {
//
//        roiTopW = inputSize.getWidth();
//
//        // ⭐ 只保留40%高度
//        roiTopH = (int) (inputSize.getHeight() * captureHeightScaleTop) + 1;
//
//        int[] f = new int[1];
//        int[] t = new int[1];
//
//        GLES20.glGenFramebuffers(1, f, 0);
//        GLES20.glGenTextures(1, t, 0);
//
//        roiTopFbo = f[0];
//        roiTopTex = t[0];
//
//        GLES20.glBindTexture(
//                GLES20.GL_TEXTURE_2D,
//                roiTopTex
//        );
//
//        GLES20.glTexImage2D(
//                GLES20.GL_TEXTURE_2D,
//                0,
//                GLES20.GL_RGBA,
//                roiTopW,
//                roiTopH,
//                0,
//                GLES20.GL_RGBA,
//                GLES20.GL_UNSIGNED_BYTE,
//                null
//        );
//
//        GLES20.glTexParameteri(
//                GLES20.GL_TEXTURE_2D,
//                GLES20.GL_TEXTURE_MIN_FILTER,
//                GLES20.GL_LINEAR
//        );
//
//        GLES20.glTexParameteri(
//                GLES20.GL_TEXTURE_2D,
//                GLES20.GL_TEXTURE_MAG_FILTER,
//                GLES20.GL_LINEAR
//        );
//
//        GLES20.glBindFramebuffer(
//                GLES20.GL_FRAMEBUFFER,
//                roiTopFbo
//        );
//
//        GLES20.glFramebufferTexture2D(
//                GLES20.GL_FRAMEBUFFER,
//                GLES20.GL_COLOR_ATTACHMENT0,
//                GLES20.GL_TEXTURE_2D,
//                roiTopTex,
//                0
//        );
//
//        GLES20.glBindFramebuffer(
//                GLES20.GL_FRAMEBUFFER,
//                0
//        );
//
//        try {
//            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
//                if (roiTopShareMemory != null) {
//                    roiTopShareMemory.close();
//                }
//                roiTopShareMemory = SharedMemory.create(phonePushVideoInfo.getPkgActName() + "roiTopShareMemory", roiTopW * roiTopH * 4);
//            }
//        } catch (Throwable error) {
//            CommonLogUtils.logI("OpenGLCaptureHelper roiTopShareMemory fail=" + error);
//        }
//    }

//    public void captureTopROI(
//            int textureId,
//            OpenGLRunner.CaptureCallback callback
//    ) {
//        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) {
//            return;
//        }
//
//        try {
//            GLES20.glBindFramebuffer(
//                    GLES20.GL_FRAMEBUFFER,
//                    roiTopFbo
//            );
//
//            GLES20.glViewport(
//                    0,
//                    0,
//                    roiTopW,
//                    roiTopH
//            );
//
//            GLES20.glClearColor(0f, 0f, 0f, 1f);
//            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
//
//            // ⭐ 只截图顶部0.4
//            roiTopFilter.draw(
//                    textureId,
//                    capturePosYScaleTop,
//                    capturePosYScaleTop + captureHeightScaleTop
//            );
//
//            ByteBuffer roiTopBuf = roiTopShareMemory.mapReadWrite();
//            roiTopBuf.clear();
//
//            GLES20.glReadPixels(
//                    0,
//                    0,
//                    roiTopW,
//                    roiTopH,
//                    GLES20.GL_RGBA,
//                    GLES20.GL_UNSIGNED_BYTE,
//                    roiTopBuf
//            );
//
//            SharedMemory.unmap(roiTopBuf);
//
//            GLES20.glBindFramebuffer(
//                    GLES20.GL_FRAMEBUFFER,
//                    0
//            );
//
//            callback.onCaptured(
//                    roiTopShareMemory,
//                    roiTopW,
//                    roiTopH,
//                    capturePosYScaleTop,
//                    captureHeightScaleTop,
//                    -1f
//            );
//        } catch (Throwable t) {
//            CommonLogUtils.logI("OpenGLCaptureHelper captureTopROI fail=" + t);
//        }
//    }


    public void refreshAdjustBottomCaptureTopStatus(boolean isNeedChanged) {
        if (isNeedChanged) {
            adjustBottomCaptureTopStatus = adjustBottomCaptureTopStatus + 1;
        } else {
            adjustBottomCaptureTopStatus = 0;
        }
    }

    public boolean isAdjustBottomCaptureTopStatus() {
        return adjustBottomCaptureTopStatus == 0;
    }


    public void release() {
        CommonLogUtils.logI("OpenGLCaptureHelper release 释放滤镜资源");
        wholeFilter.release();
        roiBottomFilter.release();
//        roiTopFilter.release();
    }
}
