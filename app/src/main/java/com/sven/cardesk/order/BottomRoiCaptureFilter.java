package com.sven.cardesk.order;

import android.opengl.GLES11Ext;
import android.opengl.GLES20;

import java.nio.FloatBuffer;

public class BottomRoiCaptureFilter {

    private int program;

    private int aPos;
    private int aTex;

    private int texLoc;

    private int topLoc;
    private int bottomLoc;

    private FloatBuffer vb;
    private FloatBuffer tb;

    public void init() {

        String vs =
                "attribute vec4 aPosition;\n" +
                "attribute vec2 aTexCoord;\n" +
                "varying vec2 vTex;\n" +
                "void main(){\n" +
                "gl_Position = aPosition;\n" +
                "vTex = aTexCoord;\n" +
                "}";

        String fs =
                "#extension GL_OES_EGL_image_external : require\n" +
                "precision mediump float;\n" +

                "varying vec2 vTex;\n" +

                "uniform samplerExternalOES tex;\n" +

                "uniform float top;\n" +
                "uniform float bottom;\n" +

                "void main(){\n" +

                // ⭐ 关键：映射到底部ROI
                "float y = top + vTex.y * (bottom - top);\n" +

                "vec2 uv = vec2(vTex.x, y);\n" +

                "gl_FragColor = texture2D(tex, uv);\n" +
                "}";

        program = GLUtils.createProgram(vs, fs);

        float[] v = {
                -1,-1,
                1,-1,
                -1,1,
                1,1
        };

        float[] t = {
                0,0,
                1,0,
                0,1,
                1,1
        };

        vb = GLUtils.createFloatBuffer(v);
        tb = GLUtils.createFloatBuffer(t);

        aPos = GLES20.glGetAttribLocation(program, "aPosition");
        aTex = GLES20.glGetAttribLocation(program, "aTexCoord");

        texLoc = GLES20.glGetUniformLocation(program, "tex");

        topLoc = GLES20.glGetUniformLocation(program, "top");
        bottomLoc = GLES20.glGetUniformLocation(program, "bottom");
    }

    public void draw(
            int textureId,
            float top,
            float bottom
    ) {

        GLES20.glUseProgram(program);

        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(
                aPos,
                2,
                GLES20.GL_FLOAT,
                false,
                0,
                vb
        );

        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glVertexAttribPointer(
                aTex,
                2,
                GLES20.GL_FLOAT,
                false,
                0,
                tb
        );

        GLES20.glUniform1f(topLoc, top);
        GLES20.glUniform1f(bottomLoc, bottom);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);

        GLES20.glBindTexture(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                textureId
        );

        GLES20.glUniform1i(texLoc, 0);

        GLES20.glDrawArrays(
                GLES20.GL_TRIANGLE_STRIP,
                0,
                4
        );
    }

    public void release() {
        GLES20.glDeleteProgram(program);
    }
}