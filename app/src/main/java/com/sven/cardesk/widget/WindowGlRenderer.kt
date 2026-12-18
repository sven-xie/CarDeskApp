package com.sven.cardesk.widget

import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.orderassistant.OcrFrame
import com.sven.cardesk.orderassistant.OrderOcrHelper
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * 每个窗口独立的 OpenGL 渲染/哈希线程，移植自 CarPhoneExtention 的 OpenGLRunner。
 *
 * <p>严格按 `NewDisplayCapture.prepare()/start()` 的显示链路工作：输入纹理按
 * 虚拟屏物理 buffer 尺寸（`physicalSize`）接收，先经 `displayTransform`
 * （`VideoFilter` + `AffineMatrix` 生成的显示旋转矩阵）旋正为逻辑画面
 * （`videoSize`），再按 **等比 contain** 映射到窗口 TextureView。shader 结构与
 * `AffineOpenGLFilter` 一致（`tex_matrix * user_matrix * tex_coords_in`），比例
 * 不一致处绘制黑边，不拉伸、不裁切。</p>
 *
 * <p>ROI 哈希 / OCR 都工作在逻辑画面（`videoSize`）坐标系：哈希 shader 额外套
 * `displayTransform` 从物理 buffer 采样；OCR 把逻辑画面整幅渲染到 FBO 后再读回，
 * 因此下游坐标与显示旋转、窗口尺寸、黑边无关。约每 120ms 计算一次底部 ROI 哈希
 * （1x1 FBO，读回 4 字节）。</p>
 */
class WindowGlRenderer : OrderWindowRenderer {

    fun interface Listener {
        fun onRoiHash(
            hash: Float,
            left: Float,
            right: Float,
            center: Float,
            isBlack: Boolean
        )
    }

    @Volatile
    private var running = false

    @Volatile
    private var roiLeft = 0f

    @Volatile
    private var roiTop = 0.8f

    @Volatile
    private var roiRight = 1f

    @Volatile
    private var roiBottom = 1f

    @Volatile
    private var listener: Listener? = null

    @Volatile
    private var firstFrameListener: (() -> Unit)? = null

    @Volatile
    private var firstFrameReported = false

    private val mainHandler = Handler(Looper.getMainLooper())

    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var eglConfig: EGLConfig? = null
    private var outputSurface: Surface? = null
    private var inputSurfaceTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null
    private var inputTextureId = 0

    /** 输入纹理 = 虚拟屏物理 buffer 尺寸（NewDisplayCapture 的 physicalSize）。 */
    private var inputWidth = 0
    private var inputHeight = 0

    /** 逻辑画面尺寸（videoSize），ROI / OCR / 触摸都以它为基准。 */
    private var contentWidth = 0
    private var contentHeight = 0

    /** 输出 = 窗口 TextureView buffer 像素尺寸。 */
    private var width = 0
    private var height = 0

    private var displayProgram = 0
    private var hashProgram = 0
    private var displayPosLoc = -1
    private var displayTexLoc = -1
    private var displayMatrixLoc = -1
    private var displayUserMatrixLoc = -1
    private var displaySamplerLoc = -1
    private var hashPosLoc = -1
    private var hashSamplerLoc = -1
    private var hashMatrixLoc = -1
    private var hashDisplayMatrixLoc = -1
    private var hashRoiLeftLoc = -1
    private var hashRoiRightLoc = -1
    private var hashRoiTopLoc = -1
    private var hashRoiBottomLoc = -1
    private var hashSampleXLoc = -1
    private var hashSampleYLoc = -1

    private var hashFbo = 0
    private var hashTexture = 0
    private var blackProgram = 0
    private var blackPosLoc = -1
    private var blackSamplerLoc = -1
    private var blackThresholdLoc = -1
    private var blackFbo = 0
    private var blackTexture = 0
    private val blackPixel: ByteBuffer =
        ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
    private var blackCount = 0
    private var normalCount = 0

    @Volatile
    private var blackPage = false
    private var ocrFbo = 0
    private var ocrTexture = 0
    private var ocrWidth = 0
    private var ocrHeight = 0
    private var ocrBuffer: ByteBuffer? = null
    private var ocrFlipBuffer: ByteBuffer? = null

    private var ocrBufferFull: ByteBuffer? = null
    private var ocrFlipBufferFull: ByteBuffer? = null
    private var quadVertices: FloatBuffer? = null
    private var quadTexCoords: FloatBuffer? = null

    /**
     * NewDisplayCapture 的 `displayTransform`：逻辑画面 UV → 虚拟屏物理 buffer UV。
     * 用于把显示旋转应用到纹理坐标，并让 ROI 哈希 / OCR 在逻辑画面坐标系里工作。
     */
    private val displayMatrix = FloatArray(16)

    /**
     * `displayTransform × 窗口 contain 映射` 的纹理坐标变换矩阵（对应
     * CarPhoneExtention AffineOpenGLFilter 的 user_matrix）：把窗口输出 UV
     * 映射到输入纹理 UV。窗口 letterbox 区域外 UV 超出 [0,1]，由 shader 输出黑色。
     */
    private val userMatrix = FloatArray(16)

    private val hashPixel: ByteBuffer =
        ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
    private val transformMatrix = FloatArray(16)
    private var lastHashAt = 0L
    private var loggedTransform = false

    @Volatile
    private var hasFrame = false

    override fun isRunning(): Boolean = running

    override fun setListener(value: Listener?) {
        listener = value
    }

    override fun setFirstFrameListener(listener: (() -> Unit)?) {
        firstFrameListener = listener
        if (listener != null) {
            firstFrameReported = false
        }
    }

    override fun setRoi(left: Float, top: Float, right: Float, bottom: Float) {
        roiLeft = left.coerceIn(0f, 0.99f)
        roiTop = top.coerceIn(0f, 0.99f)
        roiRight = right.coerceIn(roiLeft + 0.01f, 1f)
        roiBottom = bottom.coerceIn(roiTop + 0.01f, 1f)
    }

    override fun start(
        output: Surface,
        mapping: WindowRenderMapping,
        initialListener: Listener?
    ): Surface? {
        if (running) return inputSurface
        listener = initialListener
        outputSurface = output
        applyMapping(mapping)
        val latch = CountDownLatch(1)
        var result: Surface? = null
        handlerThread = HandlerThread("WindowGlRenderer").apply { start() }
        handler = Handler(handlerThread!!.looper).also { glHandler ->
            glHandler.post {
                result = runCatching { startGl(output, width, height) }
                    .onFailure { AppLog.logE("$TAG GL start failed = ", it) }
                    .getOrNull()
                latch.countDown()
            }
        }
        runCatching { latch.await(800L, TimeUnit.MILLISECONDS) }
        if (result == null) {
            stop()
        }
        return result
    }

    override fun resize(mapping: WindowRenderMapping) {
        val glHandler = handler ?: run {
            applyMapping(mapping)
            return
        }
        glHandler.post {
            if (!running) return@post
            val inputChanged = mapping.inputWidth != inputWidth ||
                    mapping.inputHeight != inputHeight
            val outputChanged = mapping.outputWidth != width ||
                    mapping.outputHeight != height
            applyMapping(mapping)
            if (inputChanged) {
                // 输入纹理尺寸跟虚拟屏物理 buffer 一致（NewDisplayCapture physicalSize）。
                inputSurfaceTexture?.setDefaultBufferSize(inputWidth, inputHeight)
            }
            if (inputChanged || outputChanged) {
                recreateWindowSurface()
                // 窗口尺寸 / 宽高比变化后，静态页面不一定马上有新帧到达；
                // 用最近一帧纹理按新映射主动重绘一次，保证窗口画面立即刷新
                // 并铺满新的窗口尺寸，而不是停留在旧尺寸画面或等待下一帧。
                if (hasFrame) {
                    renderFrame()
                }
            }
        }
    }

    /** 应用一帧映射；必须在 GL 线程或 start 之前调用。 */
    private fun applyMapping(mapping: WindowRenderMapping) {
        inputWidth = mapping.inputWidth
        inputHeight = mapping.inputHeight
        contentWidth = mapping.contentWidth
        contentHeight = mapping.contentHeight
        width = mapping.outputWidth
        height = mapping.outputHeight
        System.arraycopy(
            mapping.displayTransform.to4x4(), 0, displayMatrix, 0, 16
        )
        System.arraycopy(mapping.userMatrix, 0, userMatrix, 0, 16)
    }

    override fun stop() {
        running = false
        AppLog.logW("$TAG GL renderer stopping")
        val glHandler = handler
        val latch = CountDownLatch(1)
        glHandler?.post {
            runCatching { releaseGl() }
            latch.countDown()
            handlerThread?.quitSafely()
        }
        if (glHandler != null) {
            runCatching { latch.await(500L, TimeUnit.MILLISECONDS) }
        }
        handler = null
        handlerThread = null
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
        outputSurface = null
        inputSurface = null
        inputSurfaceTexture = null
    }

    private fun startGl(output: Surface, outputWidth: Int, outputHeight: Int): Surface? {
        if (!initEgl(output)) {
            releaseGl()
            return null
        }
        if (!createPrograms()) {
            releaseGl()
            return null
        }
        createInputTexture(inputWidth, inputHeight)
        if (!createHashFbo()) {
            releaseGl()
            return null
        }
        firstFrameReported = false
        running = true
        Log.i(
            TAG,
            "GL renderer started input=${inputWidth}x$inputHeight " +
                    "content=${contentWidth}x$contentHeight " +
                    "output=${outputWidth}x${outputHeight}"
        )
        return inputSurface
    }

    private fun initEgl(output: Surface): Boolean {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) return false
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) return false
        val attribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, count, 0) ||
            count[0] <= 0
        ) {
            return false
        }
        eglConfig = configs[0]
        val contextAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
            EGL14.EGL_NONE
        )
        eglContext = EGL14.eglCreateContext(
            eglDisplay,
            eglConfig,
            EGL14.EGL_NO_CONTEXT,
            contextAttribs,
            0
        )
        if (eglContext == EGL14.EGL_NO_CONTEXT) return false
        eglSurface = EGL14.eglCreateWindowSurface(
            eglDisplay,
            eglConfig,
            output,
            intArrayOf(EGL14.EGL_NONE),
            0
        )
        if (eglSurface == EGL14.EGL_NO_SURFACE) return false
        return EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
    }

    private fun recreateWindowSurface() {
        val output = outputSurface ?: return
        val display = eglDisplay
        val config = eglConfig ?: return
        val context = eglContext
        if (display == EGL14.EGL_NO_DISPLAY || context == EGL14.EGL_NO_CONTEXT) return
        if (eglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(
                display,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT
            )
            EGL14.eglDestroySurface(display, eglSurface)
        }
        eglSurface = EGL14.eglCreateWindowSurface(
            display,
            config,
            output,
            intArrayOf(EGL14.EGL_NONE),
            0
        )
        if (eglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)
        } else {
            AppLog.logW("$TAG Unable to recreate EGL window surface")
        }
    }

    private fun createPrograms(): Boolean {
        // 严格参考 CarPhoneExtention AffineOpenGLFilter：顶点固定全屏 quad 铺满
        // 输出 surface，纹理坐标依次经过 user_matrix（显示旋转 + 窗口 contain）
        // 与 tex_matrix（SurfaceTexture 变换），越界区域输出黑色（黑边）。
        val displayVertex = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uMatrix;
            uniform mat4 uUserMatrix;
            varying vec2 vTex;
            varying vec2 vMappedTex;
            void main() {
                gl_Position = aPosition;
                vMappedTex = (uUserMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
                vTex = (uMatrix * vec4(vMappedTex, 0.0, 1.0)).xy;
            }
        """.trimIndent()
        val displayFragment = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES tex;
            varying vec2 vTex;
            varying vec2 vMappedTex;
            void main() {
                // 内容区域外的采样坐标（黑边）直接输出黑色，不拉伸、不裁切原始画面。
                // 0.002 容差 ≈ 半个边界像素的浮点误差，越界后由 CLAMP_TO_EDGE
                // 取边缘色，避免内容边缘出现 1px 黑缝。
                if (vMappedTex.x >= -0.002 && vMappedTex.x <= 1.002 &&
                        vMappedTex.y >= -0.002 && vMappedTex.y <= 1.002) {
                    gl_FragColor = texture2D(tex, vTex);
                } else {
                    gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);
                }
            }
        """.trimIndent()
        val hashVertex = """
            attribute vec4 aPosition;
            uniform mat4 uMatrix;
            varying vec2 vTex;
            void main() {
                gl_Position = aPosition;
                vTex = (uMatrix * vec4(0.0, 0.0, 0.0, 1.0)).xy;
            }
        """.trimIndent()
        val hashFragment = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES tex;
            uniform mat4 uMatrix;
            uniform mat4 uDisplayMatrix;
            uniform float roiLeft;
            uniform float roiRight;
            uniform float roiTop;
            uniform float roiBottom;
            uniform int sampleX;
            uniform int sampleY;
            float lum(vec3 c) {
                return dot(c, vec3(0.299, 0.587, 0.114));
            }
            vec3 samplePage(float fx, float fy) {
                // ROI 以左上角为原点；先转成逻辑画面 GL UV，再经 displayTransform
                // 映射到虚拟屏物理 buffer，最后套 SurfaceTexture 变换。
                vec2 contentUv = vec2(fx, 1.0 - fy);
                vec2 inputUv = (uDisplayMatrix * vec4(contentUv, 0.0, 1.0)).xy;
                return texture2D(tex, (uMatrix * vec4(inputUv, 0.0, 1.0)).xy).rgb;
            }
            void main() {
                float sumLum = 0.0;
                float sumR = 0.0;
                float sumG = 0.0;
                float sumB = 0.0;
                float sumHighFreq = 0.0;
                float leftHash = 0.0;
                float rightHash = 0.0;
                float centerHash = 0.0;
                int totalSamples = 0;
                int centerX = sampleX / 2;
                int centerY = sampleY / 2;
                for (int y = 0; y < 32; y++) {
                    if (y >= sampleY) break;
                    for (int x = 0; x < 32; x++) {
                        if (x >= sampleX) break;
                        float fx = roiLeft + (float(x) / float(sampleX - 1)) * (roiRight - roiLeft);
                        float fy = roiTop + (float(y) / float(sampleY - 1)) * (roiBottom - roiTop);
                        vec3 color = samplePage(fx, fy);
                        float l = lum(color);
                        sumLum += l;
                        sumR += color.r;
                        sumG += color.g;
                        sumB += color.b;
                        vec3 colorRight = samplePage(fx + 0.001, fy);
                        vec3 colorDown = samplePage(fx, fy + 0.001);
                        sumHighFreq += abs(l - lum(colorRight)) + abs(l - lum(colorDown));
                        if (x == 0) leftHash += l;
                        if (x == sampleX - 1) rightHash += l;
                        if (x == centerX && y == centerY) centerHash = l;
                        totalSamples++;
                    }
                }
                float avgLum = sumLum / float(totalSamples);
                float avgR = sumR / float(totalSamples);
                float avgG = sumG / float(totalSamples);
                float avgB = sumB / float(totalSamples);
                float avgHighFreq = sumHighFreq / float(totalSamples);
                float hash = avgLum * 0.40 + avgR * 0.15 + avgG * 0.15 + avgB * 0.15 + avgHighFreq * 0.15;
                leftHash /= float(sampleY);
                rightHash /= float(sampleY);
                gl_FragColor = vec4(hash, leftHash, rightHash, centerHash);
            }
        """.trimIndent()

        val blackVertex = """
            attribute vec4 aPosition;
            void main() {
                gl_Position = aPosition;
            }
        """.trimIndent()
        val blackFragment = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES tex;
            uniform float threshold;
            float lum(vec3 c) {
                return dot(c, vec3(0.299, 0.587, 0.114));
            }
            void main() {
                float totalLight = 0.0;
                for (int i = 0; i < 16; i++) {
                    float y = 0.05 + (float(i) * 0.06);
                    for (int j = 0; j < 4; j++) {
                        float x = 0.125 + (float(j) * 0.25);
                        vec3 color = texture2D(tex, vec2(x, y)).rgb;
                        if (lum(color) > threshold) {
                            totalLight += 1.0;
                        }
                    }
                }
                float isBlack = step(totalLight, 0.0);
                gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0 - isBlack);
            }
        """.trimIndent()
        displayProgram = createProgram(displayVertex, displayFragment)
        hashProgram = createProgram(hashVertex, hashFragment)
        blackProgram = createProgram(blackVertex, blackFragment)
        if (displayProgram == 0 || hashProgram == 0 || blackProgram == 0) return false

        displayPosLoc = GLES20.glGetAttribLocation(displayProgram, "aPosition")
        displayTexLoc = GLES20.glGetAttribLocation(displayProgram, "aTexCoord")
        displayMatrixLoc = GLES20.glGetUniformLocation(displayProgram, "uMatrix")
        displayUserMatrixLoc = GLES20.glGetUniformLocation(displayProgram, "uUserMatrix")
        displaySamplerLoc = GLES20.glGetUniformLocation(displayProgram, "tex")

        hashPosLoc = GLES20.glGetAttribLocation(hashProgram, "aPosition")
        hashSamplerLoc = GLES20.glGetUniformLocation(hashProgram, "tex")
        hashMatrixLoc = GLES20.glGetUniformLocation(hashProgram, "uMatrix")
        hashDisplayMatrixLoc = GLES20.glGetUniformLocation(hashProgram, "uDisplayMatrix")
        hashRoiLeftLoc = GLES20.glGetUniformLocation(hashProgram, "roiLeft")
        hashRoiRightLoc = GLES20.glGetUniformLocation(hashProgram, "roiRight")
        hashRoiTopLoc = GLES20.glGetUniformLocation(hashProgram, "roiTop")
        hashRoiBottomLoc = GLES20.glGetUniformLocation(hashProgram, "roiBottom")
        hashSampleXLoc = GLES20.glGetUniformLocation(hashProgram, "sampleX")
        hashSampleYLoc = GLES20.glGetUniformLocation(hashProgram, "sampleY")
        blackPosLoc = GLES20.glGetAttribLocation(blackProgram, "aPosition")
        blackSamplerLoc = GLES20.glGetUniformLocation(blackProgram, "tex")
        blackThresholdLoc = GLES20.glGetUniformLocation(blackProgram, "threshold")

        val vertices = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        // 与 AffineOpenGLFilter 完全一致：左下 (0,0)、右下 (1,0)、左上 (0,1)、右上 (1,1)。
        val texCoords = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
        quadVertices = createFloatBuffer(vertices)
        quadTexCoords = createFloatBuffer(texCoords)
        return true
    }

    private fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        if (vertexShader == 0 || fragmentShader == 0) return 0
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertexShader)
        GLES20.glAttachShader(program, fragmentShader)
        GLES20.glLinkProgram(program)
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            AppLog.logW("$TAG Program link failed: ${GLES20.glGetProgramInfoLog(program)}")
            GLES20.glDeleteProgram(program)
            return 0
        }
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            AppLog.logW("$TAG Shader compile failed: ${GLES20.glGetShaderInfoLog(shader)}")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun createInputTexture(width: Int, height: Int) {
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        inputTextureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, inputTextureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )
        val surfaceTexture = SurfaceTexture(inputTextureId)
        surfaceTexture.setDefaultBufferSize(width, height)
        surfaceTexture.setOnFrameAvailableListener(
            { renderFrame() },
            handler
        )
        inputSurfaceTexture = surfaceTexture
        inputSurface = Surface(surfaceTexture)
    }

    private fun createHashFbo(): Boolean {
        val fbo = IntArray(1)
        val texture = IntArray(1)
        GLES20.glGenFramebuffers(1, fbo, 0)
        GLES20.glGenTextures(1, texture, 0)
        hashFbo = fbo[0]
        hashTexture = texture[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, hashTexture)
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
        )
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, hashFbo)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER,
            GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D,
            hashTexture,
            0
        )
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            AppLog.logW("$TAG Hash framebuffer incomplete: 0x${status.toString(16)}")
            return false
        }
        return true
    }

    private fun renderFrame() {
        if (!running) return
        val surfaceTexture = inputSurfaceTexture ?: return
        val display = eglDisplay
        val surface = eglSurface
        val context = eglContext
        if (display == EGL14.EGL_NO_DISPLAY ||
            surface == EGL14.EGL_NO_SURFACE ||
            context == EGL14.EGL_NO_CONTEXT
        ) {
            return
        }
        runCatching {
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) return
            surfaceTexture.updateTexImage()
            surfaceTexture.getTransformMatrix(transformMatrix)
            if (!loggedTransform) {
                loggedTransform = true
                Log.i(
                    TAG,
                    "SurfaceTexture transform=${transformMatrix.joinToString()} " +
                            "display=${displayMatrix.joinToString()}"
                )
            }
            hasFrame = true
            drawDisplay()
            EGLExt.eglPresentationTimeANDROID(display, surface, surfaceTexture.timestamp)
            EGL14.eglSwapBuffers(display, surface)
            if (!firstFrameReported) {
                firstFrameReported = true
                firstFrameListener?.let { callback ->
                    mainHandler.post { callback.invoke() }
                }
            }
            val now = SystemClock.uptimeMillis()
            if (now - lastHashAt >= HASH_INTERVAL_MS) {
                lastHashAt = now
                computeHash()
            }
        }.onFailure {
            AppLog.logE("$TAG render frame failed", it)
        }
    }

    private fun drawDisplay() {
        val vertices = quadVertices ?: return
        val texCoords = quadTexCoords ?: return
        GLES20.glViewport(0, 0, width, height)
        GLES20.glUseProgram(displayProgram)
        GLES20.glEnableVertexAttribArray(displayPosLoc)
        GLES20.glVertexAttribPointer(
            displayPosLoc,
            2,
            GLES20.GL_FLOAT,
            false,
            0,
            vertices
        )
        GLES20.glEnableVertexAttribArray(displayTexLoc)
        GLES20.glVertexAttribPointer(
            displayTexLoc,
            2,
            GLES20.GL_FLOAT,
            false,
            0,
            texCoords
        )
        GLES20.glUniformMatrix4fv(displayMatrixLoc, 1, false, transformMatrix, 0)
        GLES20.glUniformMatrix4fv(displayUserMatrixLoc, 1, false, userMatrix, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, inputTextureId)
        GLES20.glUniform1i(displaySamplerLoc, 0)
        // 全屏 quad 铺满输出 surface；黑边由 shader 按越界 UV 直接输出黑色，
        // 每个像素都被写入，无需 glClear。
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(displayPosLoc)
        GLES20.glDisableVertexAttribArray(displayTexLoc)
    }

    private fun computeHash() {
        if (listener == null) return
        val result = measureRoiHash() ?: return
        listener?.onRoiHash(
            result.hash,
            result.left,
            result.right,
            result.center,
            result.isBlack
        )
    }

    /** 从最新的 GPU 纹理测量底部 ROI 哈希与黑屏状态。 */
    private fun measureRoiHash(
        left: Float = roiLeft,
        top: Float = roiTop,
        right: Float = roiRight,
        bottom: Float = roiBottom
    ): OrderOcrHelper.RoiHashResult? {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY ||
            eglSurface == EGL14.EGL_NO_SURFACE ||
            eglContext == EGL14.EGL_NO_CONTEXT ||
            hashFbo == 0
        ) {
            return null
        }
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            return null
        }
        val vertices = quadVertices ?: return null
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, hashFbo)
        GLES20.glViewport(0, 0, 1, 1)
        GLES20.glUseProgram(hashProgram)
        GLES20.glEnableVertexAttribArray(hashPosLoc)
        GLES20.glVertexAttribPointer(
            hashPosLoc,
            2,
            GLES20.GL_FLOAT,
            false,
            0,
            vertices
        )
        // 使用与显示着色器相同的 SurfaceTexture 变换 + 显示旋转矩阵，使 ROI
        // 采样映射到与显示/截图完全相同的逻辑页面区域。
        GLES20.glUniformMatrix4fv(hashMatrixLoc, 1, false, transformMatrix, 0)
        GLES20.glUniformMatrix4fv(hashDisplayMatrixLoc, 1, false, displayMatrix, 0)
        GLES20.glUniform1f(hashRoiLeftLoc, left)
        GLES20.glUniform1f(hashRoiRightLoc, right)
        GLES20.glUniform1f(hashRoiTopLoc, top)
        GLES20.glUniform1f(hashRoiBottomLoc, bottom)
        GLES20.glUniform1i(hashSampleXLoc, SAMPLE_X)
        GLES20.glUniform1i(hashSampleYLoc, SAMPLE_Y)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, inputTextureId)
        GLES20.glUniform1i(hashSamplerLoc, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(hashPosLoc)

        hashPixel.clear()
        GLES20.glReadPixels(
            0,
            0,
            1,
            1,
            GLES20.GL_RGBA,
            GLES20.GL_UNSIGNED_BYTE,
            hashPixel
        )
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        val hash = (hashPixel.get(0).toInt() and 0xFF) / 255f
        val left = (hashPixel.get(1).toInt() and 0xFF) / 255f
        val right = (hashPixel.get(2).toInt() and 0xFF) / 255f
        val center = (hashPixel.get(3).toInt() and 0xFF) / 255f
        updateBlackState(hash == 0F)
        return OrderOcrHelper.RoiHashResult(hash, left, right, center, blackPage)
    }

    private fun updateBlackState(blackFrame: Boolean) {
        if (blackFrame) {
            blackCount++
            normalCount = 0
            if (blackCount >= 2 && !blackPage) {
                blackPage = true
                AppLog.logW("$TAG GL black page detected")
            }
        } else {
            if (!blackPage) return
            normalCount++
            blackCount = 0
            if (normalCount >= 1) {
                blackPage = false
                AppLog.logW("$TAG GL black page ended")
            }
        }
    }

    /**
     * 在 GL 线程上捕获当前帧，并以正向 Bitmap 的形式返回。
     * 在支持 GL 的窗口上，它替代 TextureView.getBitmap 用于 OCR 路径。
     */
    override fun captureOcrFrame(fullPage: Boolean, expandRatio: Float): OcrFrame? {
        if (!running || !hasFrame) return null
        val glHandler = handler ?: return null
        // 从 GL/哈希回调调用时：直接在本线程同步截图，使
        // bitmap 与 roiHash 来自完全相同的帧。
        if (Looper.myLooper() == glHandler.looper) {
            return runCatching { captureOcrFrameGl(fullPage, expandRatio) }
                .onFailure { AppLog.logE("$TAG GL OCR capture failed", it) }
                .getOrNull()
        }
        val latch = CountDownLatch(1)
        var result: OcrFrame? = null
        glHandler.post {
            result = runCatching { captureOcrFrameGl(fullPage, expandRatio) }
                .onFailure { AppLog.logE("$TAG GL OCR capture failed", it) }
                .getOrNull()
            latch.countDown()
        }
        awaitGlLatch(latch, 1_500L)
        return result
    }

    override fun orderRoiHashResult(): OrderOcrHelper.RoiHashResult? {
        if (!running || !hasFrame) return null
        val glHandler = handler ?: return null
        // 从 GL/哈希回调调用时：直接在本线程同步截图，使
        // bitmap 与 roiHash 来自完全相同的帧。
        if (Looper.myLooper() == glHandler.looper) {
            val hash = measureRoiHash()
            return hash
        }
        val latch = CountDownLatch(1)
        var result: OrderOcrHelper.RoiHashResult? = null
        glHandler.post {
            result = runCatching { measureRoiHash() }
                .onFailure { AppLog.logE("$TAG GL OCR capture failed", it) }
                .getOrNull()
            latch.countDown()
        }
        awaitGlLatch(latch, 1_500L)
        return result
    }

    /**
     * 等待 GL 线程完成一次截图 / hash 采样。
     * 线程被中断时（助手停止 / 关闭）恢复中断标记，让 OCR 线程的循环能立即结束。
     */
    private fun awaitGlLatch(latch: CountDownLatch, timeoutMs: Long) {
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /**
     * OCR / 哈希都工作在逻辑画面（NewDisplayCapture 的 videoSize）归一化坐标空间。
     * 截图 FBO 不再按虚拟屏像素尺寸建，而是按“逻辑画面在窗口里的实际显示尺寸”
     * 建，并限制最大宽度 [OCR_MAX_WIDTH] / 最大高度 [OCR_MAX_HEIGHT]：既与用户
     * 真实看到的画面一致，又避免窗口很宽时生成过大的 bitmap 拖慢 OCR。
     *
     * <p>shader 先用 displayTransform 把物理 buffer 旋正，再整幅渲染无黑边，
     * 因此 OcrFrame 的归一化区域仍与虚拟屏逻辑像素一一对应，下游点击映射不受
     * 窗口尺寸 / 黑边影响。</p>
     */
    private fun ocrFrameSize(): Pair<Int, Int> {
        val contentW = contentWidth.coerceAtLeast(1)
        val contentH = contentHeight.coerceAtLeast(1)
        val outputW = width.coerceAtLeast(1)
        val outputH = height.coerceAtLeast(1)
        // 逻辑画面在窗口里实际占用的显示尺寸（contain）。
        val containScale = minOf(
            outputW.toDouble() / contentW,
            outputH.toDouble() / contentH
        )
        var w = (contentW * containScale).roundToInt().coerceAtLeast(2)
        var h = (contentH * containScale).roundToInt().coerceAtLeast(2)
        // OCR 输入限制：宽度优先，避免横屏 / 超宽窗口生成过宽 bitmap。
        var limitScale = 1.0
        if (w > OCR_MAX_WIDTH) {
            limitScale = minOf(limitScale, OCR_MAX_WIDTH.toDouble() / w)
        }
        if (h > OCR_MAX_HEIGHT) {
            limitScale = minOf(limitScale, OCR_MAX_HEIGHT.toDouble() / h)
        }
        if (limitScale < 1.0) {
            w = (w * limitScale).roundToInt().coerceAtLeast(2)
            h = (h * limitScale).roundToInt().coerceAtLeast(2)
        }
        w = (w / 2) * 2
        h = (h / 2) * 2
        return w.coerceAtLeast(2) to h.coerceAtLeast(2)
    }

    private fun captureOcrFrameGl(fullPage: Boolean, expandRatio: Float): OcrFrame? {
        if (!running || !hasFrame) return null
        val roiL = roiLeft
        val roiT = roiTop
        val roiR = roiRight
        val roiB = roiBottom
        // 未识别到 type 时放大截图区域（参考 CarPhoneExtention 的 adjustBottomCaptureTopStatus）：
        // 截图高度上下各扩展 原高度 * expandRatio，总高度变为 1.2 倍（expandRatio=0.1）；
        // 向上最高到窗口顶部，向下最多到窗口最底部。
        val captureTop: Float
        val captureBottom: Float
        if (fullPage) {
            captureTop = 0f
            captureBottom = 1f
        } else {
            val expand = (roiB - roiT).coerceAtLeast(0f) * expandRatio.coerceAtLeast(0f)
            captureTop = (roiT - expand).coerceIn(0f, roiT)
            captureBottom = (roiB + expand).coerceIn(roiB, 1f)
        }
        val display = eglDisplay
        val context = eglContext
        if (display == EGL14.EGL_NO_DISPLAY || context == EGL14.EGL_NO_CONTEXT) return null
        if (!EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) {
            return null
        }
        val (ocrW, ocrH) = ocrFrameSize()
        if (!ensureOcrFbo(ocrW, ocrH)) return null
        val vertices = quadVertices ?: return null
        val texCoords = quadTexCoords ?: return null
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ocrFbo)
        // 整幅渲染进与虚拟屏同宽高比的 FBO：截图坐标系 == 虚拟屏坐标系。
        GLES20.glViewport(0, 0, ocrW, ocrH)
        GLES20.glUseProgram(displayProgram)
        GLES20.glEnableVertexAttribArray(displayPosLoc)
        GLES20.glVertexAttribPointer(
            displayPosLoc,
            2,
            GLES20.GL_FLOAT,
            false,
            0,
            vertices
        )
        GLES20.glEnableVertexAttribArray(displayTexLoc)
        GLES20.glVertexAttribPointer(
            displayTexLoc,
            2,
            GLES20.GL_FLOAT,
            false,
            0,
            texCoords
        )
        GLES20.glUniformMatrix4fv(displayMatrixLoc, 1, false, transformMatrix, 0)
        // OCR FBO 与逻辑画面同宽高比：user matrix 只做 displayTransform（旋正），
        // 不带窗口 contain 缩放 / 黑边，截图坐标系 == 逻辑画面坐标系。
        GLES20.glUniformMatrix4fv(displayUserMatrixLoc, 1, false, displayMatrix, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, inputTextureId)
        GLES20.glUniform1i(displaySamplerLoc, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(displayPosLoc)
        GLES20.glDisableVertexAttribArray(displayTexLoc)

        // fullPage 捕获整块虚拟屏；否则只捕获 roiLeft..roiBottom 区域。
        // ROI 使用左上角为原点的屏幕坐标系，而 glReadPixels 以左下角为原点，
        // 因此在计算读取矩形时需要镜像垂直范围。
        val left: Int
        val right: Int
        val topRow: Int
        val bottomRow: Int
        if (fullPage) {
            left = 0
            right = ocrW
            topRow = 0
            bottomRow = ocrH
        } else {
            left = (roiL * ocrW).roundToInt().coerceIn(0, ocrW - 1)
            right = (roiR * ocrW).roundToInt().coerceIn(left + 1, ocrW)
            topRow = (captureTop * ocrH).roundToInt().coerceIn(0, ocrH - 1)
            bottomRow = (captureBottom * ocrH).roundToInt().coerceIn(topRow + 1, ocrH)
        }
        val regionWidth = right - left
        val regionHeight = bottomRow - topRow
        val rowSize = regionWidth * 4
        val size = rowSize * regionHeight

        val buffer = if (fullPage) {
            ocrBufferFull?.takeIf { it.capacity() >= size }
                ?: ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder()).also {
                    ocrBufferFull = it
                }
        } else {
            ocrBuffer?.takeIf { it.capacity() >= size }
                ?: ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder()).also {
                    ocrBuffer = it
                }
        }
        buffer.clear()
        buffer.limit(size)
        GLES20.glReadPixels(
            left,
            ocrH - bottomRow,
            regionWidth,
            regionHeight,
            GLES20.GL_RGBA,
            GLES20.GL_UNSIGNED_BYTE,
            buffer
        )
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

        // 直接在两个可复用的 direct buffer 之间垂直翻转行（得到自上而下的 Bitmap），
        // 避免每次捕获都分配 ByteArray。
        val flipBuffer = if (fullPage) {
            ocrFlipBufferFull?.takeIf { it.capacity() >= size }
                ?: ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder()).also {
                    ocrFlipBufferFull = it
                }
        } else {
            ocrFlipBuffer?.takeIf { it.capacity() >= size }
                ?: ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder()).also {
                    ocrFlipBuffer = it
                }
        }
        flipBuffer.clear()
        flipBuffer.limit(size)
        buffer.position(0)
        buffer.limit(size)
        val src = buffer.duplicate()
        val dst = flipBuffer.duplicate()
        for (row in 0 until regionHeight) {
            src.position((regionHeight - 1 - row) * rowSize)
            src.limit((regionHeight - row) * rowSize)
            dst.position(row * rowSize)
            dst.limit((row + 1) * rowSize)
            dst.put(src)
        }
        flipBuffer.position(0)
        flipBuffer.limit(size)

        val hash = measureRoiHash(roiL, roiT, roiR, roiB) ?: return null
        // 上报实际捕获的区域，便于下游的矩形映射把 OCR
        // 坐标还原到全屏空间（fullPage => 整个 0..1 帧）。
        val frameLeft = if (fullPage) 0f else roiL
        val frameTop = if (fullPage) 0f else captureTop
        val frameRight = if (fullPage) 1f else roiR
        val frameBottom = if (fullPage) 1f else captureBottom
        // 只有 OCR 真正需要时才由 flipBuffer 延迟创建 bitmap。
        return OcrFrame(
            flipBuffer,
            regionWidth,
            regionHeight,
            hash,
            RectF(frameLeft, frameTop, frameRight, frameBottom)
        )
    }

    private fun ensureOcrFbo(width: Int, height: Int): Boolean {
        if (ocrFbo != 0 && ocrWidth == width && ocrHeight == height) return true
        if (ocrFbo != 0) {
            GLES20.glDeleteFramebuffers(1, intArrayOf(ocrFbo), 0)
            ocrFbo = 0
        }
        if (ocrTexture != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(ocrTexture), 0)
            ocrTexture = 0
        }
        val fbo = IntArray(1)
        val texture = IntArray(1)
        GLES20.glGenFramebuffers(1, fbo, 0)
        GLES20.glGenTextures(1, texture, 0)
        ocrFbo = fbo[0]
        ocrTexture = texture[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ocrTexture)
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
        )
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ocrFbo)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER,
            GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D,
            ocrTexture,
            0
        )
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            AppLog.logW("$TAG OCR framebuffer incomplete: 0x${status.toString(16)}")
            return false
        }
        ocrWidth = width
        ocrHeight = height
        return true
    }

    private fun releaseGl() {
        running = false
        inputSurfaceTexture?.setOnFrameAvailableListener(null)
        hasFrame = false
        inputSurface?.release()
        inputSurface = null
        inputSurfaceTexture?.release()
        inputSurfaceTexture = null
        inputWidth = 0
        inputHeight = 0
        contentWidth = 0
        contentHeight = 0
        if (inputTextureId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(inputTextureId), 0)
            inputTextureId = 0
        }
        if (hashFbo != 0) {
            GLES20.glDeleteFramebuffers(1, intArrayOf(hashFbo), 0)
            hashFbo = 0
        }
        if (hashTexture != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(hashTexture), 0)
            hashTexture = 0
        }
        if (blackFbo != 0) {
            GLES20.glDeleteFramebuffers(1, intArrayOf(blackFbo), 0)
            blackFbo = 0
        }
        if (blackTexture != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(blackTexture), 0)
            blackTexture = 0
        }
        if (blackProgram != 0) {
            GLES20.glDeleteProgram(blackProgram)
            blackProgram = 0
        }
        if (ocrFbo != 0) {
            GLES20.glDeleteFramebuffers(1, intArrayOf(ocrFbo), 0)
            ocrFbo = 0
        }
        if (ocrTexture != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(ocrTexture), 0)
            ocrTexture = 0
        }
        ocrBuffer = null
        ocrFlipBuffer = null
        ocrFlipBufferFull = null
        ocrBufferFull = null
        ocrWidth = 0
        ocrHeight = 0
        blackPage = false
        blackCount = 0
        normalCount = 0
        if (displayProgram != 0) {
            GLES20.glDeleteProgram(displayProgram)
            displayProgram = 0
        }
        if (hashProgram != 0) {
            GLES20.glDeleteProgram(hashProgram)
            hashProgram = 0
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(
                eglDisplay,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT
            )
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglSurface)
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
            }
            EGL14.eglTerminate(eglDisplay)
        }
        eglSurface = EGL14.EGL_NO_SURFACE
        eglContext = EGL14.EGL_NO_CONTEXT
        eglDisplay = EGL14.EGL_NO_DISPLAY
    }

    private fun createFloatBuffer(values: FloatArray): FloatBuffer {
        return ByteBuffer.allocateDirect(values.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(values)
                position(0)
            }
    }

    private companion object {
        const val TAG = "WindowGlRenderer"
        const val HASH_INTERVAL_MS = 120L
        const val SAMPLE_X = 19
        const val SAMPLE_Y = 11
        const val BLACK_THRESHOLD = 0.06f

        /** OCR 截图宽度上限：避免超宽窗口生成过宽 bitmap，拖慢 OCR。 */
        const val OCR_MAX_WIDTH = 1280

        /** OCR 截图高度上限（覆盖竖屏 1280×1600 以内）。 */
        const val OCR_MAX_HEIGHT = 1600
    }
}
