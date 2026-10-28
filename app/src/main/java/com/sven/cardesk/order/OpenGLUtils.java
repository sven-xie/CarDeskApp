package com.sven.cardesk.order;

import android.opengl.GLES11Ext;
import android.opengl.GLES20;

import com.sven.cardesk.core.base.CommonLogUtils;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

public class OpenGLUtils {

    // =========================================
    // 全屏顶点
    // =========================================

    private static final float[] FULL_VERTEX = {
            -1f, -1f,
             1f, -1f,
            -1f,  1f,
             1f,  1f
    };

    private static final float[] FULL_TEX = {
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f
    };

    private static FloatBuffer vertexBuffer;
    private static FloatBuffer texBuffer;

    static {

        vertexBuffer = ByteBuffer
                .allocateDirect(FULL_VERTEX.length * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer();

        vertexBuffer.put(FULL_VERTEX);
        vertexBuffer.position(0);

        texBuffer = ByteBuffer
                .allocateDirect(FULL_TEX.length * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer();

        texBuffer.put(FULL_TEX);
        texBuffer.position(0);
    }

    // =========================================
    // 创建 program
    // =========================================

    public static int createProgram(
            String vertexSource,
            String fragmentSource
    ) {

        int vertexShader = loadShader(
                GLES20.GL_VERTEX_SHADER,
                vertexSource
        );

        int fragmentShader = loadShader(
                GLES20.GL_FRAGMENT_SHADER,
                fragmentSource
        );

        int program = GLES20.glCreateProgram();

        GLES20.glAttachShader(
                program,
                vertexShader
        );

        GLES20.glAttachShader(
                program,
                fragmentShader
        );

        GLES20.glLinkProgram(program);

        int[] linkStatus = new int[1];

        GLES20.glGetProgramiv(
                program,
                GLES20.GL_LINK_STATUS,
                linkStatus,
                0
        );

        if (linkStatus[0] == 0) {

            String error = GLES20.glGetProgramInfoLog(
                    program
            );

            GLES20.glDeleteProgram(program);

            CommonLogUtils.logE("OpenGLUtils program 链接失败：" + error);

            throw new RuntimeException(
                    "link program failed : " + error
            );
        }

        GLES20.glDeleteShader(vertexShader);
        GLES20.glDeleteShader(fragmentShader);

        return program;
    }

    // =========================================
    // 加载 shader
    // =========================================

    public static int loadShader(
            int type,
            String source
    ) {

        int shader = GLES20.glCreateShader(type);

        GLES20.glShaderSource(
                shader,
                source
        );

        GLES20.glCompileShader(shader);

        int[] compiled = new int[1];

        GLES20.glGetShaderiv(
                shader,
                GLES20.GL_COMPILE_STATUS,
                compiled,
                0
        );

        if (compiled[0] == 0) {

            String error = GLES20.glGetShaderInfoLog(
                    shader
            );

            GLES20.glDeleteShader(shader);

            CommonLogUtils.logE("OpenGLUtils shader 编译失败：" + error);

            throw new RuntimeException(
                    "compile shader failed : " + error
            );
        }

        return shader;
    }

    // =========================================
    // 绘制全屏
    // =========================================

    public static void drawFullScreen() {

        int program = getCurrentProgram();

        int aPosition = GLES20.glGetAttribLocation(
                program,
                "aPosition"
        );

        int aTexCoord = GLES20.glGetAttribLocation(
                program,
                "aTexCoord"
        );

        GLES20.glEnableVertexAttribArray(
                aPosition
        );

        GLES20.glVertexAttribPointer(
                aPosition,
                2,
                GLES20.GL_FLOAT,
                false,
                0,
                vertexBuffer
        );

        GLES20.glEnableVertexAttribArray(
                aTexCoord
        );

        GLES20.glVertexAttribPointer(
                aTexCoord,
                2,
                GLES20.GL_FLOAT,
                false,
                0,
                texBuffer
        );

        GLES20.glDrawArrays(
                GLES20.GL_TRIANGLE_STRIP,
                0,
                4
        );

        GLES20.glDisableVertexAttribArray(
                aPosition
        );

        GLES20.glDisableVertexAttribArray(
                aTexCoord
        );
    }

    // =========================================
    // 当前 program
    // =========================================

    private static int getCurrentProgram() {

        int[] program = new int[1];

        GLES20.glGetIntegerv(
                GLES20.GL_CURRENT_PROGRAM,
                program,
                0
        );

        return program[0];
    }

    // =========================================
    // 创建 OES 纹理
    // =========================================

    public static int createOesTexture() {

        int[] tex = new int[1];

        GLES20.glGenTextures(
                1,
                tex,
                0
        );

        GLES20.glBindTexture(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                tex[0]
        );

        GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MIN_FILTER,
                GLES20.GL_LINEAR
        );

        GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MAG_FILTER,
                GLES20.GL_LINEAR
        );

        GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_S,
                GLES20.GL_CLAMP_TO_EDGE
        );

        GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_T,
                GLES20.GL_CLAMP_TO_EDGE
        );

        return tex[0];
    }

    // =========================================
    // 检查 GL 错误
    // =========================================

    public static void checkGlError(String tag) {

        int error;

        while ((error = GLES20.glGetError())
                != GLES20.GL_NO_ERROR) {

            throw new RuntimeException(
                    tag + " glError : " + error
            );
        }
    }

    // =========================================
    // 创建 2D 纹理
    // =========================================

    public static int createTexture2D(
            int width,
            int height
    ) {

        int[] tex = new int[1];

        GLES20.glGenTextures(
                1,
                tex,
                0
        );

        GLES20.glBindTexture(
                GLES20.GL_TEXTURE_2D,
                tex[0]
        );

        GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D,
                0,
                GLES20.GL_RGBA,
                width,
                height,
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

        GLES20.glTexParameteri(
                GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_WRAP_S,
                GLES20.GL_CLAMP_TO_EDGE
        );

        GLES20.glTexParameteri(
                GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_WRAP_T,
                GLES20.GL_CLAMP_TO_EDGE
        );

        return tex[0];
    }

    // =========================================
    // 创建帧缓冲
    // =========================================

    public static int createFrameBuffer(
            int textureId
    ) {

        int[] fbo = new int[1];

        GLES20.glGenFramebuffers(
                1,
                fbo,
                0
        );

        GLES20.glBindFramebuffer(
                GLES20.GL_FRAMEBUFFER,
                fbo[0]
        );

        GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER,
                GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D,
                textureId,
                0
        );

        int status = GLES20.glCheckFramebufferStatus(
                GLES20.GL_FRAMEBUFFER
        );

        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {

            CommonLogUtils.logE("OpenGLUtils 帧缓冲创建失败，status=" + status);

            throw new RuntimeException(
                    "Framebuffer incomplete : " + status
            );
        }

        GLES20.glBindFramebuffer(
                GLES20.GL_FRAMEBUFFER,
                0
        );

        return fbo[0];
    }

    // =========================================
    // 删除纹理
    // =========================================

    public static void deleteTexture(
            int textureId
    ) {

        GLES20.glDeleteTextures(
                1,
                new int[]{textureId},
                0
        );
    }

    // =========================================
    // 删除帧缓冲
    // =========================================

    public static void deleteFrameBuffer(
            int framebufferId
    ) {

        GLES20.glDeleteFramebuffers(
                1,
                new int[]{framebufferId},
                0
        );
    }
}