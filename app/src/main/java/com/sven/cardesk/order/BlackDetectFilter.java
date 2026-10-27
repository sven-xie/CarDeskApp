package com.sven.cardesk.order;

import android.opengl.GLES11Ext;
import android.opengl.GLES20;

import java.nio.FloatBuffer;

public class BlackDetectFilter implements OpenGLFilter {
    private int program;
    private FloatBuffer vertexBuffer;

    private int aPosLoc;
    private int texLoc;
    private int thresholdLoc;

    // 默认阈值：建议在 0.05 (极黑) 到 0.12 (允许微弱噪声) 之间
    private float blackThreshold = 0.06f;

    @Override
    public void init() {
        // 顶点着色器：直接将顶点坐标传递给 gl_Position
        String vertex =
                "attribute vec4 aPosition;\n" +
                        "void main() {\n" +
                        "    gl_Position = aPosition;\n" +
                        "}";

        // 片段着色器：执行 64 点采样逻辑
        String fragment =
                "#extension GL_OES_EGL_image_external : require\n" +
                        "precision mediump float;\n" +
                        "uniform samplerExternalOES tex;\n" +
                        "uniform float threshold;\n" +

                        "float lum(vec3 c) {\n" +
                        "    return dot(c, vec3(0.299, 0.587, 0.114));\n" +
                        "}\n" +

                        "void main() {\n" +
                        "    float totalLight = 0.0;\n" +
                        "    \n" +
                        "    // 16行 x 4列 均匀分布采样\n" +
                        "    for (int i = 0; i < 16; i++) {\n" +
                        "        // Y 坐标从 0.05 到 0.95 均匀分布\n" +
                        "        float y = 0.05 + (float(i) * 0.06);\n" +
                        "        for (int j = 0; j < 4; j++) {\n" +
                        "            // X 坐标从 0.125 到 0.875 均匀分布\n" +
                        "            float x = 0.125 + (float(j) * 0.25);\n" +
                        "            \n" +
                        "            vec3 color = texture2D(tex, vec2(x, y)).rgb;\n" +
                        "            \n" +
                        "            // 如果亮度 > 阈值，则该点计为 1.0 (非黑)\n" +
                        "            // 使用 step(a, b) 函数：如果 a <= b 返回 1.0，否则返回 0.0\n" +
                        "            // 这里我们判断 lum > threshold\n" +
                        "            if (lum(color) > threshold) {\n" +
                        "                totalLight += 1.0;\n" +
                        "            }\n" +
                        "        }\n" +
                        "    }\n" +

                        "    // isBlack = 1.0 代表全黑，0.0 代表非全黑\n" +
                        "    // 只要有任何一个点亮了，totalLight 就会大于 0\n" +
                        "    float isBlack = step(totalLight, 0.0);\n" +

                        "    // 渲染结果：全黑时 Alpha 为 0，非全黑时 Alpha 为 1\n" +
                        "    gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0 - isBlack);\n" +
                        "}";

        program = GLUtils.createProgram(vertex, fragment);

        // 使用 Triangle Strip 定义一个全屏矩形
        float[] vertexData = {
                -1.0f, -1.0f,
                1.0f, -1.0f,
                -1.0f, 1.0f,
                1.0f, 1.0f
        };
        vertexBuffer = GLUtils.createFloatBuffer(vertexData);

        aPosLoc = GLES20.glGetAttribLocation(program, "aPosition");
        texLoc = GLES20.glGetUniformLocation(program, "tex");
        thresholdLoc = GLES20.glGetUniformLocation(program, "threshold");
    }

    @Override
    public void draw(int textureId, float[] texMatrix) {
        GLES20.glUseProgram(program);

        // 绑定顶点坐标
        GLES20.glEnableVertexAttribArray(aPosLoc);
        GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer);

        // 绑定外部纹理 (Camera/Video)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
        GLES20.glUniform1i(texLoc, 0);

        // 设置阈值
        GLES20.glUniform1f(thresholdLoc, blackThreshold);

        // 绘制一个像素点或小矩形即可（具体取决于输出 Surface 的尺寸）
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

        GLES20.glDisableVertexAttribArray(aPosLoc);
    }

    /**
     * 允许动态调整检测灵敏度
     *
     * @param threshold 0.0 到 1.0，值越大越容易判定为黑屏
     */
    public void setThreshold(float threshold) {
        this.blackThreshold = threshold;
    }

    @Override
    public void release() {
        if (program != 0) {
            GLES20.glDeleteProgram(program);
            program = 0;
        }
    }
}