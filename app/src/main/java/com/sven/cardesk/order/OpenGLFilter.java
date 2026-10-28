package com.sven.cardesk.order;

public interface OpenGLFilter {

    /**
     * 初始化 OpenGL 滤镜（通常用于编译 shader 并创建 program）。
     *
     * @throws OpenGLException 初始化发生错误时抛出
     */
    void init() throws OpenGLException;

    /**
     * 渲染一帧（每帧调用）。
     */
    void draw(int textureId, float[] texMatrix);

    /**
     * 释放资源。
     */
    void release();
}
