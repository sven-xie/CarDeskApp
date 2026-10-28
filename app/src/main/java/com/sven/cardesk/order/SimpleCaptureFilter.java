package com.sven.cardesk.order;

import android.opengl.GLES11Ext;
import android.opengl.GLES20;

import com.sven.cardesk.core.base.CommonLogUtils;

import java.nio.FloatBuffer;

public class SimpleCaptureFilter {
    private int program;
    private FloatBuffer vertexBuffer;
    private FloatBuffer texBuffer;

    private int aPos;
    private int aTex;
    private int uTexMatrix;
    private int uSampler;
    private int uTexelWidth;
    private int uTexelHeight;
    private int uContrast;

    private float contrast = 2.0f;

    public void init() {

        CommonLogUtils.i("SimpleCaptureFilter 开始初始化滤镜");

        String vs =
                "attribute vec4 aPosition;\n" +
                        "attribute vec4 aTexCoord;\n" +
                        "varying vec2 vTexCoord;\n" +
                        "uniform mat4 uTexMatrix;\n" +
                        "void main() {\n" +
                        "    gl_Position = aPosition;\n" +
                        "    vTexCoord = (uTexMatrix * aTexCoord).xy;\n" +
                        "}";

        String fs =
                "#extension GL_OES_EGL_image_external : require\n" +
                        "precision mediump float;\n" +
                        "varying vec2 vTexCoord;\n" +
                        "uniform samplerExternalOES sTexture;\n" +
                        "uniform float texelWidth;\n" +
                        "uniform float texelHeight;\n" +
                        "uniform float contrast;\n" +

                        "float gray(vec3 c) {\n" +
                        "    return dot(c, vec3(0.299, 0.587, 0.114));\n" +
                        "}\n" +

                        "void main() {\n" +

                        // 当前像素
                        "    float center = gray(texture2D(sTexture, vTexCoord).rgb);\n" +

                        // 周围四个方向
                        "    float left   = gray(texture2D(sTexture, vTexCoord + vec2(-texelWidth, 0.0)).rgb);\n" +
                        "    float right  = gray(texture2D(sTexture, vTexCoord + vec2(texelWidth, 0.0)).rgb);\n" +
                        "    float up     = gray(texture2D(sTexture, vTexCoord + vec2(0.0, -texelHeight)).rgb);\n" +
                        "    float down   = gray(texture2D(sTexture, vTexCoord + vec2(0.0, texelHeight)).rgb);\n" +

                        // 锐化
                        "    float sharpen = center * 5.0 - left - right - up - down;\n" +

                        // 对比度增强
                        "    sharpen = (sharpen - 0.5) * contrast + 0.5;\n" +
                        "    sharpen = clamp(sharpen, 0.0, 1.0);\n" +

                        // 输出灰度图
                        "    gl_FragColor = vec4(sharpen, sharpen, sharpen, 1.0);\n" +
                        "}";

        program = GLUtils.createProgram(vs, fs);

        float[] vertices = {
                -1f, -1f,
                1f, -1f,
                -1f, 1f,
                1f, 1f
        };

        float[] texCoords = {
                0f, 0f,
                1f, 0f,
                0f, 1f,
                1f, 1f
        };

        vertexBuffer = GLUtils.createFloatBuffer(vertices);
        texBuffer = GLUtils.createFloatBuffer(texCoords);

        aPos = GLES20.glGetAttribLocation(program, "aPosition");
        aTex = GLES20.glGetAttribLocation(program, "aTexCoord");
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix");
        uSampler = GLES20.glGetUniformLocation(program, "sTexture");
        uTexelWidth = GLES20.glGetUniformLocation(program, "texelWidth");
        uTexelHeight = GLES20.glGetUniformLocation(program, "texelHeight");
        uContrast = GLES20.glGetUniformLocation(program, "contrast");
    }

    public void draw(int textureId, float[] texMatrix, int width, int height) {

        GLES20.glUseProgram(program);

        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glEnableVertexAttribArray(aTex);

        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, texBuffer);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);

        GLES20.glUniform1i(uSampler, 0);
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0);

        GLES20.glUniform1f(uTexelWidth, 1.0f / width);
        GLES20.glUniform1f(uTexelHeight, 1.0f / height);
        GLES20.glUniform1f(uContrast, contrast);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

        GLES20.glDisableVertexAttribArray(aPos);
        GLES20.glDisableVertexAttribArray(aTex);
    }

    public void setContrast(float contrast) {
        this.contrast = contrast;
    }

    public void release() {
        CommonLogUtils.i("SimpleCaptureFilter 释放滤镜资源");
        GLES20.glDeleteProgram(program);
        GLUtils.checkGlError();
    }
}