package com.sven.cardesk.order;

import android.opengl.GLES20;

import com.sven.cardesk.core.base.CommonLogUtils;
import com.sven.cardesk.core.base.Dispatcher;
import com.sven.cardesk.core.base.NamedRunnable;

import java.nio.ByteBuffer;

public class BlackFrameDetector {
    private PhonePushVideoInfo phonePushVideoInfo;
    private volatile boolean isBlackPageShowing = false;
    private BlackDetectFilter detectFilter;
    private int detectFbo;
    private int detectTex;
    private ByteBuffer pixelBuf = ByteBuffer.allocateDirect(4);
    private static final int HIT_COUNT_THRESHOLD = 2;
    // 状态机
    public int blackCount = 0;
    private int normalCount = 0;
    private volatile boolean isBlack = false;


    public void setPhonePushVideoInfo(PhonePushVideoInfo phonePushVideoInfo) {
        this.phonePushVideoInfo = phonePushVideoInfo;
    }

    public boolean isBlackPageShowing() {
        return isBlackPageShowing;
    }

    // 检测画面是否全黑
    public void initBlackDetectFbo() {
        detectFilter = new BlackDetectFilter();
        detectFilter.init();
        int[] f = new int[1];
        int[] t = new int[1];

        GLES20.glGenFramebuffers(1, f, 0);
        GLES20.glGenTextures(1, t, 0);

        detectFbo = f[0];
        detectTex = t[0];

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, detectTex);
        GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D,
                0,
                GLES20.GL_RGBA,
                1,
                1,
                0,
                GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE,
                null
        );

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, detectFbo);
        GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER,
                GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D,
                detectTex,
                0
        );

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
    }

    public void detectBlack(int textureId, float[] matrix) {
        // 1. 切换到 1x1 FBO
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, detectFbo);
        GLES20.glViewport(0, 0, 1, 1);

        // 2. 绘制（Shader 会自动采样 5 个点并计算结果）
        detectFilter.draw(textureId, matrix);

        // 3. 读取 1x1 像素结果
        pixelBuf.rewind();
        GLES20.glReadPixels(0, 0, 1, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixelBuf);

        // 4. 获取 Alpha 通道 (Index 3)
        // 根据 Shader 逻辑：1.0 - isBlack
        // 如果 isBlack=1 (全黑)，则 alpha=0
        // 如果 isBlack=0 (有亮点)，则 alpha=255
        int alpha = pixelBuf.get(3) & 0xFF;

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        CommonLogUtils.i("BlackFrameDetector alpha=" + alpha);
        // 返回 true 表示全黑
        boolean isBlack = alpha == 0;  // alpha=0 表示全黑
        updateBlackState(isBlack);
    }


    public void updateBlackState(boolean blackFrame) {
        if (blackFrame) {
            blackCount++;
            normalCount = 0;
            if (blackCount >= HIT_COUNT_THRESHOLD && !isBlack) {
                isBlack = true;
                onBlackStart();
            }
        } else {
            if (!isBlack) {
                return;
            }
            normalCount++;
            blackCount = 0;
            if (normalCount >= 1 && isBlack) {
                isBlack = false;
                onBlackEnd();
            }
        }
    }


    public void release() {
        detectFilter.release();
    }

    public void onBlackStart() {
        isBlackPageShowing = true;
        CommonLogUtils.logI("BlackFrameDetector onBlackStart");
        startSendSecurePageBitmap();
    }


    public void onBlackEnd() {
        isBlackPageShowing = false;
        CommonLogUtils.logI("BlackFrameDetector onBlackEnd");
        String pkgActName = phonePushVideoInfo.getPkgActName();
        sendToCarShowSecurePage(pkgActName, "");
    }


    private boolean isBitmapThreadStarted = false;

    private void startSendSecurePageBitmap() {
        if (isBitmapThreadStarted) {
            return;
        }
        isBitmapThreadStarted = true;
        Dispatcher.with().enqueue(new NamedRunnable("startSendSecurePageBitmap") {
            @Override
            protected void execute() throws Exception {
                try {
                    String pkgActName = phonePushVideoInfo.getPkgActName();
                    int displayId = phonePushVideoInfo.getDisplayId();
                } catch (Throwable ignore) {
                } finally {
                    isBitmapThreadStarted = false;
                }
            }
        });
    }


    private void sendToCarShowSecurePage(String packageName, String iconBase64) {

    }

}