package com.sven.cardesk.widget

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.sven.cardesk.orderassistant.OcrFrame
import com.sven.cardesk.orderassistant.OrderOcrHelper
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Per-window OpenGL renderer/hash thread, ported from CarPhoneExtention's OpenGLRunner.
 *
 * The virtual display writes into this renderer's SurfaceTexture. The GL thread renders that
 * texture into the on-screen TextureView and computes the bottom ROI hash on the GPU (1x1 FBO,
 * 4-byte readback) about every 120ms. No full bitmap readback is needed for hash detection.
 */
class WindowGlRenderer {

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
    private var width = 0
    private var height = 0

    private var displayProgram = 0
    private var hashProgram = 0
    private var displayPosLoc = -1
    private var displayTexLoc = -1
    private var displayMatrixLoc = -1
    private var displaySamplerLoc = -1
    private var displayFlipLoc = -1
    private var hashPosLoc = -1
    private var hashSamplerLoc = -1
    private var hashMatrixLoc = -1
    private var hashRoiLeftLoc = -1
    private var hashRoiRightLoc = -1
    private var hashRoiTopLoc = -1
    private var hashRoiBottomLoc = -1
    private var hashSampleXLoc = -1
    private var hashSampleYLoc = -1
    private var hashFlipLoc = -1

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
    private var quadVertices: FloatBuffer? = null
    private var quadTexCoords: FloatBuffer? = null
    private val hashPixel: ByteBuffer =
        ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
    private val transformMatrix = FloatArray(16)
    private var lastHashAt = 0L
    private var renderScheduled = false
    private var flipY = 1f
    private var loggedTransform = false

    @Volatile
    private var hasFrame = false

    private val renderRunnable = Runnable {
        renderScheduled = false
        renderFrame()
    }

    fun isRunning(): Boolean = running

    fun setListener(value: Listener?) {
        listener = value
        if (value != null && hasFrame) {
            handler?.post {
                if (running) {
                    runCatching { computeHash() }
                }
            }
        }
    }

    fun setRoi(left: Float, top: Float, right: Float, bottom: Float) {
        roiLeft = left.coerceIn(0f, 0.99f)
        roiTop = top.coerceIn(0f, 0.99f)
        roiRight = right.coerceIn(roiLeft + 0.01f, 1f)
        roiBottom = bottom.coerceIn(roiTop + 0.01f, 1f)
    }

    fun start(
        output: Surface,
        width: Int,
        height: Int,
        initialListener: Listener?
    ): Surface? {
        if (running) return inputSurface
        listener = initialListener
        outputSurface = output
        this.width = width
        this.height = height
        val latch = CountDownLatch(1)
        var result: Surface? = null
        handlerThread = HandlerThread("WindowGlRenderer").apply { start() }
        handler = Handler(handlerThread!!.looper).also { glHandler ->
            glHandler.post {
                result = runCatching { startGl(output, width, height) }
                    .onFailure { Log.w(TAG, "GL start failed", it) }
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

    fun resize(width: Int, height: Int) {
        val glHandler = handler ?: return
        this.width = width
        this.height = height
        glHandler.post {
            if (!running) return@post
            inputSurfaceTexture?.setDefaultBufferSize(width, height)
            recreateWindowSurface()
        }
    }

    fun stop() {
        running = false
        Log.i(TAG, "GL renderer stopping")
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

    private fun startGl(output: Surface, width: Int, height: Int): Surface? {
        if (!initEgl(output)) {
            releaseGl()
            return null
        }
        if (!createPrograms()) {
            releaseGl()
            return null
        }
        createInputTexture(width, height)
        if (!createHashFbo()) {
            releaseGl()
            return null
        }
        if (!createBlackFbo()) {
            releaseGl()
            return null
        }
        running = true
        Log.i(TAG, "GL renderer started ${width}x${height}")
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
            Log.w(TAG, "Unable to recreate EGL window surface")
        }
    }

    private fun createPrograms(): Boolean {
        val displayVertex = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uMatrix;
            uniform float uFlipY;
            varying vec2 vTex;
            void main() {
                gl_Position = aPosition;
                vec2 uv = aTexCoord;
                if (uFlipY > 0.5) {
                    uv.y = 1.0 - uv.y;
                }
                vTex = (uMatrix * vec4(uv, 0.0, 1.0)).xy;
            }
        """.trimIndent()
        val displayFragment = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES tex;
            varying vec2 vTex;
            void main() {
                gl_FragColor = texture2D(tex, vTex);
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
            uniform float roiLeft;
            uniform float roiRight;
            uniform float roiTop;
            uniform float roiBottom;
            uniform int sampleX;
            uniform int sampleY;
            uniform float uFlipY;
            float lum(vec3 c) {
                return dot(c, vec3(0.299, 0.587, 0.114));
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
                        float fySample = uFlipY > 0.5 ? 1.0 - fy : fy;
                        vec3 color = texture2D(tex, vec2(fx, fySample)).rgb;
                        float l = lum(color);
                        sumLum += l;
                        sumR += color.r;
                        sumG += color.g;
                        sumB += color.b;
                        vec3 colorRight = texture2D(tex, vec2(fx + 0.001, fySample)).rgb;
                        vec3 colorDown = texture2D(tex, vec2(fx, fySample - 0.001)).rgb;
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
        displaySamplerLoc = GLES20.glGetUniformLocation(displayProgram, "tex")
        displayFlipLoc = GLES20.glGetUniformLocation(displayProgram, "uFlipY")

        hashPosLoc = GLES20.glGetAttribLocation(hashProgram, "aPosition")
        hashSamplerLoc = GLES20.glGetUniformLocation(hashProgram, "tex")
        hashMatrixLoc = GLES20.glGetUniformLocation(hashProgram, "uMatrix")
        hashRoiLeftLoc = GLES20.glGetUniformLocation(hashProgram, "roiLeft")
        hashRoiRightLoc = GLES20.glGetUniformLocation(hashProgram, "roiRight")
        hashRoiTopLoc = GLES20.glGetUniformLocation(hashProgram, "roiTop")
        hashRoiBottomLoc = GLES20.glGetUniformLocation(hashProgram, "roiBottom")
        hashSampleXLoc = GLES20.glGetUniformLocation(hashProgram, "sampleX")
        hashSampleYLoc = GLES20.glGetUniformLocation(hashProgram, "sampleY")
        hashFlipLoc = GLES20.glGetUniformLocation(hashProgram, "uFlipY")
        blackPosLoc = GLES20.glGetAttribLocation(blackProgram, "aPosition")
        blackSamplerLoc = GLES20.glGetUniformLocation(blackProgram, "tex")
        blackThresholdLoc = GLES20.glGetUniformLocation(blackProgram, "threshold")

        val vertices = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        val texCoords = floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)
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
            Log.w(TAG, "Program link failed: ${GLES20.glGetProgramInfoLog(program)}")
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
            Log.w(TAG, "Shader compile failed: ${GLES20.glGetShaderInfoLog(shader)}")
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
            { scheduleRender() },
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
            Log.w(TAG, "Hash framebuffer incomplete: 0x${status.toString(16)}")
            return false
        }
        return true
    }

    private fun createBlackFbo(): Boolean {
        val fbo = IntArray(1)
        val texture = IntArray(1)
        GLES20.glGenFramebuffers(1, fbo, 0)
        GLES20.glGenTextures(1, texture, 0)
        blackFbo = fbo[0]
        blackTexture = texture[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, blackTexture)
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
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, blackFbo)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER,
            GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D,
            blackTexture,
            0
        )
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            Log.w(TAG, "Black framebuffer incomplete: 0x${status.toString(16)}")
            return false
        }
        return true
    }

    private fun scheduleRender() {
        if (!running) return
        if (renderScheduled) return
        renderScheduled = true
        handler?.post(renderRunnable)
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
            // The VirtualDisplay SurfaceTexture on the car unit is sampled upside down with the
            // reference tex-coord layout; flip the sampling Y for both display and ROI hash.
            flipY = 1f
            if (!loggedTransform) {
                loggedTransform = true
                Log.i(
                    TAG,
                    "SurfaceTexture transform=${transformMatrix.joinToString()} flipY=$flipY"
                )
            }
            hasFrame = true
            drawDisplay()
            EGL14.eglSwapBuffers(display, surface)
            val now = SystemClock.uptimeMillis()
            if (now - lastHashAt >= HASH_INTERVAL_MS) {
                lastHashAt = now
                computeHash()
            }
        }.onFailure {
            Log.w(TAG, "render frame failed", it)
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
        GLES20.glUniform1f(displayFlipLoc, flipY)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, inputTextureId)
        GLES20.glUniform1i(displaySamplerLoc, 0)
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

    /** Measures the bottom ROI hash + black state from the latest GPU texture. */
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
        val identity = IDENTITY_MATRIX
        GLES20.glUniformMatrix4fv(hashMatrixLoc, 1, false, identity, 0)
        GLES20.glUniform1f(hashRoiLeftLoc, left)
        GLES20.glUniform1f(hashRoiRightLoc, right)
        GLES20.glUniform1f(hashRoiTopLoc, top)
        GLES20.glUniform1f(hashRoiBottomLoc, bottom)
        GLES20.glUniform1i(hashSampleXLoc, SAMPLE_X)
        GLES20.glUniform1i(hashSampleYLoc, SAMPLE_Y)
        GLES20.glUniform1f(hashFlipLoc, flipY)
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
        runBlackDetector()
        return OrderOcrHelper.RoiHashResult(hash, left, right, center, blackPage)
    }

    /** GPU black-frame detection, ported from CarPhoneExtention's BlackDetectFilter. */
    private fun runBlackDetector() {
        if (blackProgram == 0 || blackFbo == 0) return
        val vertices = quadVertices ?: return
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, blackFbo)
        GLES20.glViewport(0, 0, 1, 1)
        GLES20.glUseProgram(blackProgram)
        GLES20.glEnableVertexAttribArray(blackPosLoc)
        GLES20.glVertexAttribPointer(
            blackPosLoc,
            2,
            GLES20.GL_FLOAT,
            false,
            0,
            vertices
        )
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, inputTextureId)
        GLES20.glUniform1i(blackSamplerLoc, 0)
        GLES20.glUniform1f(blackThresholdLoc, BLACK_THRESHOLD)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(blackPosLoc)
        blackPixel.clear()
        GLES20.glReadPixels(
            0,
            0,
            1,
            1,
            GLES20.GL_RGBA,
            GLES20.GL_UNSIGNED_BYTE,
            blackPixel
        )
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        val alpha = blackPixel.get(3).toInt() and 0xFF
        updateBlackState(alpha == 0)
    }

    private fun updateBlackState(blackFrame: Boolean) {
        if (blackFrame) {
            blackCount++
            normalCount = 0
            if (blackCount >= 2 && !blackPage) {
                blackPage = true
                Log.i(TAG, "GL black page detected")
            }
        } else {
            if (!blackPage) return
            normalCount++
            blackCount = 0
            if (normalCount >= 1) {
                blackPage = false
                Log.i(TAG, "GL black page ended")
            }
        }
    }

    /**
     * Captures the current frame on the GL thread and returns it as an upright Bitmap.
     * This replaces TextureView.getBitmap for the OCR path on GL-capable windows.
     */
    fun captureOcrFrame(): OcrFrame? {
        if (!running || !hasFrame) return null
        val glHandler = handler ?: return null
        // Called from the GL/hash callback: capture synchronously on this thread so the
        // bitmap and roiHash come from exactly the same frame.
        if (Looper.myLooper() == glHandler.looper) {
            return runCatching { captureOcrFrameGl() }
                .onFailure { Log.w(TAG, "GL OCR capture failed", it) }
                .getOrNull()
        }
        val latch = CountDownLatch(1)
        var result: OcrFrame? = null
        glHandler.post {
            result = runCatching { captureOcrFrameGl() }
                .onFailure { Log.w(TAG, "GL OCR capture failed", it) }
                .getOrNull()
            latch.countDown()
        }
        runCatching { latch.await(1_500L, TimeUnit.MILLISECONDS) }
        return result
    }

    private fun captureOcrFrameGl(): OcrFrame? {
        if (!running || !hasFrame) return null
        val roiL = roiLeft
        val roiT = roiTop
        val roiR = roiRight
        val roiB = roiBottom
        val display = eglDisplay
        val context = eglContext
        if (display == EGL14.EGL_NO_DISPLAY || context == EGL14.EGL_NO_CONTEXT) return null
        if (!EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) {
            return null
        }
        if (!ensureOcrFbo()) return null
        val vertices = quadVertices ?: return null
        val texCoords = quadTexCoords ?: return null
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ocrFbo)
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
        GLES20.glUniform1f(displayFlipLoc, flipY)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, inputTextureId)
        GLES20.glUniform1i(displaySamplerLoc, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(displayPosLoc)
        GLES20.glDisableVertexAttribArray(displayTexLoc)

        val size = width * height * 4
        val buffer = ocrBuffer?.takeIf { it.capacity() >= size }
            ?: ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder()).also {
                ocrBuffer = it
            }
        buffer.clear()
        GLES20.glReadPixels(
            0,
            0,
            width,
            height,
            GLES20.GL_RGBA,
            GLES20.GL_UNSIGNED_BYTE,
            buffer
        )
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

        val raw = ByteArray(size)
        buffer.position(0)
        buffer.get(raw)
        val rowSize = width * 4
        val flipped = ByteArray(size)
        for (row in 0 until height) {
            System.arraycopy(
                raw,
                (height - 1 - row) * rowSize,
                flipped,
                row * rowSize,
                rowSize
            )
        }
        val flipBuffer = ocrFlipBuffer?.takeIf { it.capacity() >= size }
            ?: ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder()).also {
                ocrFlipBuffer = it
            }
        flipBuffer.clear()
        flipBuffer.put(flipped)
        flipBuffer.position(0)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(flipBuffer)
        val hash = measureRoiHash(roiL, roiT, roiR, roiB)
        if (hash == null) {
            bitmap.recycle()
            return null
        }
        return OcrFrame(bitmap, hash, roiL, roiT, roiR, roiB)
    }

    private fun ensureOcrFbo(): Boolean {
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
            Log.w(TAG, "OCR framebuffer incomplete: 0x${status.toString(16)}")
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
        val IDENTITY_MATRIX = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
    }
}
