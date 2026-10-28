package com.sven.cardesk.order;

import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLES30;
import android.os.SystemClock;

import com.sven.cardesk.core.base.CommonLogUtils;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;

/**
 * 像素级Hash检测器
 * 极其敏感，任何微小像素变化都能检测到
 * 用于第一级快速检测
 */
public class NewPixelHashDetector {

    private static final String TAG = "PixelHashDetector";

    // =========================================
    // 配置
    // =========================================
    // 极低的阈值，确保任何像素变化都能检测到
    private static final float HASH_THRESHOLD = 0.0000f;
    // 采样密度（高密度采样确保覆盖所有区域）
    private static final int SAMPLE_X = 19;
    private static final int SAMPLE_Y = 11;
    // 帧间隔
    private final ByteBuffer pixelBuffer = ByteBuffer.allocateDirect(4);

    // =========================================
    // GL资源
    // =========================================
    private int program;
    private int aPosLoc, aTexLoc;
    private int texLoc, matrixLoc;
    private int roiLeftLoc, roiRightLoc, roiTopLoc, roiBottomLoc;
    private int sampleXLoc, sampleYLoc;
    private FloatBuffer vertexBuffer, texBuffer;
    private int fbo, tex;
    // =========================================
    // 状态
    // =========================================
    private float roiLeft = 0.0f, roiRight = 1.0f;
    private float roiTop = 0.80f, roiBottom = 1.0f;
    private boolean firstFrame = true;
    private float lastHash;
    private float currentHash;
    private float leftHash;
    private float rightHash;
    private float centerHash;
    private float currentDiff;

    private Listener listener;

    public interface Listener {
        /**
         * 检测到任何像素变化
         *
         * @param hash 当前hash值
         * @param diff 变化幅度
         */
        void onPixelChanged(float hash, float diff);

        /**
         * 检测到黑屏
         */
        void onBlackPage(boolean isBlack);
    }

    // =========================================
    // 初始化
    // =========================================

    public void init(float bottomHeightScale) {
        CommonLogUtils.i("NewPixelHashDetector 开始初始化，bottomHeightScale=" + bottomHeightScale);
        roiTop = 1.0f - bottomHeightScale;
        roiBottom = 1.0f;

        createProgram();
        createFbo();
    }

    private void createProgram() {
        String vertex =
                "attribute vec4 aPosition;\n" +
                        "attribute vec2 aTexCoord;\n" +
                        "uniform mat4 uMatrix;\n" +
                        "varying vec2 vTex;\n" +
                        "void main(){\n" +
                        "    gl_Position = aPosition;\n" +
                        "    vTex = (uMatrix * vec4(aTexCoord,0.0,1.0)).xy;\n" +
                        "}";

        // 高灵敏度像素hash shader
        // 使用多个特征维度确保任何变化都能检测到：
        // 1. 亮度变化
        // 2. 色度变化
        // 3. 高频细节变化
        String fragment =
                "#extension GL_OES_EGL_image_external : require\n" +
                        "precision mediump float;\n" +
                        "\n" +
                        "uniform samplerExternalOES tex;\n" +
                        "varying vec2 vTex;\n" +
                        "\n" +
                        "uniform float roiLeft;\n" +
                        "uniform float roiRight;\n" +
                        "uniform float roiTop;\n" +
                        "uniform float roiBottom;\n" +
                        "\n" +
                        "uniform int sampleX;\n" +
                        "uniform int sampleY;\n" +
                        "\n" +
                        "float lum(vec3 c){\n" +
                        "    return dot(c, vec3(0.299,0.587,0.114));\n" +
                        "}\n" +
                        "\n" +
                        "void main(){\n" +
                        "\n" +
                        "    float sumLum = 0.0;\n" +
                        "    float sumR = 0.0;\n" +
                        "    float sumG = 0.0;\n" +
                        "    float sumB = 0.0;\n" +
                        "    float sumHighFreq = 0.0;\n" +
                        "\n" +
                        "    float leftHash = 0.0;\n" +
                        "    float rightHash = 0.0;\n" +
                        "    float centerHash = 0.0;\n" +
                        "\n" +
                        "    int totalSamples = 0;\n" +
                        "\n" +
                        "    int centerX = sampleX / 2;\n" +
                        "    int centerY = sampleY / 2;\n" +
                        "\n" +
                        "    for(int y = 0; y < 32; y++){\n" +
                        "\n" +
                        "        if(y >= sampleY)\n" +
                        "            break;\n" +
                        "\n" +
                        "        for(int x = 0; x < 32; x++){\n" +
                        "\n" +
                        "            if(x >= sampleX)\n" +
                        "                break;\n" +
                        "\n" +
                        "            float fx =\n" +
                        "                    roiLeft +\n" +
                        "                    (float(x) / float(sampleX - 1))\n" +
                        "                    * (roiRight - roiLeft);\n" +
                        "\n" +
                        "            float fy =\n" +
                        "                    roiTop +\n" +
                        "                    (float(y) / float(sampleY - 1))\n" +
                        "                    * (roiBottom - roiTop);\n" +
                        "\n" +
                        "            vec3 color = texture2D(tex, vec2(fx, fy)).rgb;\n" +
                        "\n" +
                        "            float l = lum(color);\n" +
                        "\n" +
                        "            sumLum += l;\n" +
                        "            sumR += color.r;\n" +
                        "            sumG += color.g;\n" +
                        "            sumB += color.b;\n" +
                        "\n" +
                        "            vec3 colorRight =\n" +
                        "                    texture2D(tex, vec2(fx + 0.001, fy)).rgb;\n" +
                        "\n" +
                        "            vec3 colorDown =\n" +
                        "                    texture2D(tex, vec2(fx, fy + 0.001)).rgb;\n" +
                        "\n" +
                        "            sumHighFreq +=\n" +
                        "                    abs(l - lum(colorRight))\n" +
                        "                    + abs(l - lum(colorDown));\n" +
                        "\n" +
                        "            // 左边第一列\n" +
                        "            if(x == 0){\n" +
                        "                leftHash += l;\n" +
                        "            }\n" +
                        "\n" +
                        "            // 右边最后一列\n" +
                        "            if(x == sampleX - 1){\n" +
                        "                rightHash += l;\n" +
                        "            }\n" +
                        "\n" +
                        "            // 正中心采样点\n" +
                        "            if(x == centerX && y == centerY){\n" +
                        "                centerHash = l;\n" +
                        "            }\n" +
                        "\n" +
                        "            totalSamples++;\n" +
                        "        }\n" +
                        "    }\n" +
                        "\n" +
                        "    float avgLum = sumLum / float(totalSamples);\n" +
                        "    float avgR = sumR / float(totalSamples);\n" +
                        "    float avgG = sumG / float(totalSamples);\n" +
                        "    float avgB = sumB / float(totalSamples);\n" +
                        "    float avgHighFreq = sumHighFreq / float(totalSamples);\n" +
                        "\n" +
                        "    float hash =\n" +
                        "            avgLum * 0.40 +\n" +
                        "            avgR * 0.15 +\n" +
                        "            avgG * 0.15 +\n" +
                        "            avgB * 0.15 +\n" +
                        "            avgHighFreq * 0.15;\n" +
                        "\n" +
                        "    leftHash /= float(sampleY);\n" +
                        "    rightHash /= float(sampleY);\n" +
                        "\n" +
                        "    gl_FragColor = vec4(\n" +
                        "            hash,        // R：整体Hash\n" +
                        "            leftHash,    // G：左边Hash\n" +
                        "            rightHash,   // B：右边Hash\n" +
                        "            centerHash   // A：中心点Hash\n" +
                        "    );\n" +
                        "}";

        program = GLUtils.createProgram(vertex, fragment);

        float[] vertexData = {-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f};
        float[] texData = {0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f};
        vertexBuffer = GLUtils.createFloatBuffer(vertexData);
        texBuffer = GLUtils.createFloatBuffer(texData);

        aPosLoc = GLES20.glGetAttribLocation(program, "aPosition");
        aTexLoc = GLES20.glGetAttribLocation(program, "aTexCoord");
        texLoc = GLES20.glGetUniformLocation(program, "tex");
        matrixLoc = GLES20.glGetUniformLocation(program, "uMatrix");
        roiLeftLoc = GLES20.glGetUniformLocation(program, "roiLeft");
        roiRightLoc = GLES20.glGetUniformLocation(program, "roiRight");
        roiTopLoc = GLES20.glGetUniformLocation(program, "roiTop");
        roiBottomLoc = GLES20.glGetUniformLocation(program, "roiBottom");
        sampleXLoc = GLES20.glGetUniformLocation(program, "sampleX");
        sampleYLoc = GLES20.glGetUniformLocation(program, "sampleY");
    }

    private void createFbo() {
        int[] f = new int[1];
        int[] t = new int[1];
        GLES20.glGenFramebuffers(1, f, 0);
        GLES20.glGenTextures(1, t, 0);
        fbo = f[0];
        tex = t[0];

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, tex, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
    }

    // =========================================
    // 检测
    // =========================================

    private long lastDetectTime = 0;
    private boolean isDetectFrameOneByOne = false;

    public void setDetectFrameOneByOne(boolean detectFrameOneByOne) {
        isDetectFrameOneByOne = detectFrameOneByOne;
    }

    public boolean isDetectFrameOneByOne() {
        return isDetectFrameOneByOne;
    }

    public float detect(int oesTex, float[] matrix) {
        long now = SystemClock.uptimeMillis();
        if (now - lastDetectTime < 120 && !isDetectFrameOneByOne) {
            return lastHash;
        }
        lastDetectTime = now;
        // 渲染到1x1纹理
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
        GLES20.glViewport(0, 0, 1, 1);

        GLES20.glUseProgram(program);
        GLES20.glEnableVertexAttribArray(aPosLoc);
        GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer);
        GLES20.glEnableVertexAttribArray(aTexLoc);
        GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 0, texBuffer);
        GLES20.glUniformMatrix4fv(matrixLoc, 1, false, matrix, 0);
        GLES20.glUniform1f(roiLeftLoc, roiLeft);
        GLES20.glUniform1f(roiRightLoc, roiRight);
        GLES20.glUniform1f(roiTopLoc, roiTop);
        GLES20.glUniform1f(roiBottomLoc, roiBottom);
        GLES20.glUniform1i(sampleXLoc, SAMPLE_X);
        GLES20.glUniform1i(sampleYLoc, SAMPLE_Y);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
        GLES20.glUniform1i(texLoc, 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPosLoc);
        GLES20.glDisableVertexAttribArray(aTexLoc);

        pixelBuffer.clear();
        GLES20.glReadPixels(0, 0, 1, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixelBuffer);
        float hash = (pixelBuffer.get(0) & 0xFF) / 255f;
        leftHash = (pixelBuffer.get(1) & 0xff) / 255f;
        rightHash = (pixelBuffer.get(2) & 0xff) / 255f;
        centerHash = (pixelBuffer.get(3) & 0xff) / 255f;

        CommonLogUtils.i("PixelHashDetector leftHash=" + leftHash + ";rightHash=" + rightHash + ";centerHash=" + centerHash);

        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);

        currentHash = hash;
        // 检测逻辑
        if (!firstFrame) {
            currentDiff = Math.abs(hash - lastHash);
//            CommonLogUtils.i("PixelHashDetector currentHash=" + currentHash + ";currentDiff=" + currentDiff);
            // 极低阈值，确保任何像素变化都能检测到
            if (currentDiff >= HASH_THRESHOLD && listener != null) {
                listener.onPixelChanged(hash, currentDiff);
            }
        } else {
            firstFrame = false;
        }
        lastHash = hash;
        // 黑屏检测
        if (listener != null) {
            listener.onBlackPage(hash == 0.0f);
        }
        return hash;
    }


    public float detectDirect(int oesTex, float[] matrix) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
        GLES20.glViewport(0, 0, 1, 1);
        GLES20.glUseProgram(program);
        GLES20.glEnableVertexAttribArray(aPosLoc);
        GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer);
        GLES20.glEnableVertexAttribArray(aTexLoc);
        GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 0, texBuffer);
        GLES20.glUniformMatrix4fv(matrixLoc, 1, false, matrix, 0);
        GLES20.glUniform1f(roiLeftLoc, roiLeft);
        GLES20.glUniform1f(roiRightLoc, roiRight);
        GLES20.glUniform1f(roiTopLoc, roiTop);
        GLES20.glUniform1f(roiBottomLoc, roiBottom);
        GLES20.glUniform1i(sampleXLoc, SAMPLE_X);
        GLES20.glUniform1i(sampleYLoc, SAMPLE_Y);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
        GLES20.glUniform1i(texLoc, 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPosLoc);
        GLES20.glDisableVertexAttribArray(aTexLoc);

        pixelBuffer.clear();
        GLES20.glReadPixels(0, 0, 1, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixelBuffer);
        float hash = (pixelBuffer.get(0) & 0xFF) / 255f;
        leftHash = (pixelBuffer.get(1) & 0xff) / 255f;
        rightHash = (pixelBuffer.get(2) & 0xff) / 255f;

        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        currentHash = hash;
        return hash;
    }

    // =========================================
    // 配置
    // =========================================

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setRoi(float left, float top, float right, float bottom) {
        roiLeft = Math.max(0.0f, left);
        roiRight = Math.min(1.0f, right);
        roiTop = Math.max(0.0f, top);
        roiBottom = Math.min(1.0f, bottom);
    }

    public void setBottomHeightScale(float bottomHeightScale) {
        roiTop = 1.0f - bottomHeightScale;
        roiBottom = 1.0f;
    }

    public float getCurrentPixRioHash() {
        return currentHash;
    }

    public float getLeftHash() {
        return leftHash;
    }

    public float getRightHash() {
        return rightHash;
    }

    public float getCenterHash() {
        return centerHash;
    }

    public float getCurrentDiff() {
        return currentDiff;
    }

    // =========================================
    // 释放
    // =========================================

    public void release() {
        CommonLogUtils.i("NewPixelHashDetector 开始释放 GL 资源");
        if (program != 0) {
            GLES20.glDeleteProgram(program);
            program = 0;
        }
        if (fbo != 0) {
            GLES20.glDeleteFramebuffers(1, new int[]{fbo}, 0);
            fbo = 0;
        }
        if (tex != 0) {
            GLES20.glDeleteTextures(1, new int[]{tex}, 0);
            tex = 0;
        }
        listener = null;
    }
}