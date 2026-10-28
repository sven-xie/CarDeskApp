package com.sven.cardesk.order;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SharedMemory;
import android.util.Pair;
import android.view.Surface;

import com.google.gson.Gson;
import com.google.mlkit.common.sdkinternal.CommonUtils;
import com.sven.cardesk.core.base.CommonLogUtils;

import java.util.HashMap;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.Semaphore;

public class OpenGLRunner {
    private HandlerThread handlerThread;
    private Handler handler;
    private boolean quit;
    private EGLDisplay eglDisplay;
    private EGLContext eglContext;
    private EGLSurface eglSurface;

    private final OpenGLFilter filter;
    private final float[] overrideTransformMatrix;

    private SurfaceTexture surfaceTexture;
    private Surface inputSurface;
    private int textureId;
    private boolean stopped;
    private PhonePushVideoInfo phonePushVideoInfo;
    private final BlackFrameDetector blackFrameDetector = new BlackFrameDetector();
    private final OpenGLCaptureHelper openGLCaptureHelper = new OpenGLCaptureHelper();
    private final RoiHashDetector bottomRegionDiffDetector = new RoiHashDetector();
    private final float[] lastMatrix = new float[16];
    public boolean isDriverApp = false;
    public boolean isRobotOrderOpen = false;
    private boolean isWindowLand = false;
    private volatile boolean isCapturing = false;
    private float captureHeightScale = 0.2f;
    private float capturePosYScale = 0.8f;
    private float captureHeightScaleForCal = 0.2f;
    private float capturePosYScaleForCal = 0.8f;

    private final HashMap<Integer, MyRobotPixRioHashBean> robotTypePixRioHashMap = new HashMap<>();
    private float captureHeightScaleTop = 0.4f;
    private float capturePosYScaleTop = 0.0f;
    private float lastRioHash = 0F;

    private int curCalType = -1;
    private int curCalCount = 0;

    private float rioHashChangeValue = 0.01F;

    private float bottomCaptureCenterY = 0.0f;

    private final Set<Float> listeningRioHashSet = new CopyOnWriteArraySet<>();

    public interface CaptureCallback {
        void onCaptured(SharedMemory sharedMemory, int width, int height, float capturePosY, float captureHeight, float pixRioHash);
    }

    public OpenGLRunner(OpenGLFilter filter, float[] overrideTransformMatrix) {
        this.filter = filter;
        this.overrideTransformMatrix = overrideTransformMatrix;
    }

    public void setPhonePushVideoInfo(PhonePushVideoInfo phonePushVideoInfo) {
        blackFrameDetector.setPhonePushVideoInfo(phonePushVideoInfo);
        this.phonePushVideoInfo = phonePushVideoInfo;
        robotTypePixRioHashMap.clear();
        isRobotOrderOpen = RemoteRobotOrderHelper.getInstance().isRobotOrderOpen;
        checkAndResetDriverAppStatus();
        bottomRegionDiffDetector.setPhonePushVideoInfo(phonePushVideoInfo);
        CommonLogUtils.logI("OpenGLRunner bottomRegion onChanged isDriverApp=" + isDriverApp);
    }

    public OpenGLRunner(OpenGLFilter filter) {
        this(filter, null);
    }

    public synchronized void initOnce() {
        if (handlerThread == null) {
            if (quit) {
                throw new IllegalStateException("Could not init OpenGLRunner after it is quit");
            }
            CommonLogUtils.logI("OpenGLRunner initOnce 创建渲染线程");
            handlerThread = new HandlerThread("OpenGLRunner");
            handlerThread.start();
            handler = new Handler(handlerThread.getLooper());
        }
    }

    public void quit() {
        CommonLogUtils.logI("OpenGLRunner quit 请求退出渲染线程");
        HandlerThread thread;
        synchronized (OpenGLRunner.class) {
            thread = handlerThread;
            quit = true;
        }
        if (thread != null) {
            thread.quitSafely();
        }
    }

    public void join() throws InterruptedException {
        HandlerThread thread;
        synchronized (OpenGLRunner.class) {
            thread = handlerThread;
        }
        if (thread != null) {
            thread.join();
        }
    }

    // 桌面端适配：窗口尺寸可能发生变化，需要保持 SurfaceTexture 的缓冲区同步。
    public void resize(int width, int height) {
        Handler h = handler;
        if (h == null) {
            return;
        }
        h.post(() -> {
            if (surfaceTexture != null && width > 0 && height > 0) {
                surfaceTexture.setDefaultBufferSize(width, height);
            }
        });
    }

    public Surface start(Size inputSize, Size outputSize, Surface outputSurface) throws OpenGLException {
        CommonLogUtils.logI("OpenGLRunner start packageName=" + phonePushVideoInfo.getPkgActName());
        initOnce();
        isWindowLand = inputSize.getWidth() > inputSize.getHeight();
        // 模拟 CompletableFuture，但兼容所有 Android 版本
        final Semaphore sem = new Semaphore(0);
        Throwable[] throwableRef = new Throwable[1];

        // 整个 OpenGL 执行过程必须在 Handler 上完成，这样 SurfaceTexture.setOnFrameAvailableListener() 才能正常工作。
        // 参考 <https://github.com/Genymobile/scrcpy/issues/5444>
        handler.post(() -> {
            try {
                run(inputSize, outputSize, outputSurface);
            } catch (Throwable throwable) {
                throwableRef[0] = throwable;
            } finally {
                sem.release();
            }
        });

        try {
            sem.acquire();
        } catch (InterruptedException e) {
            // 保证行为与该方法是同步调用时一致
            Thread.currentThread().interrupt();
        }

        Throwable throwable = throwableRef[0];
        if (throwable != null) {
            if (throwable instanceof OpenGLException) {
                throw (OpenGLException) throwable;
            }
            throw new OpenGLException("Asynchronous OpenGL runner init failed", throwable);
        }

        // 同步是安全的：inputSurface 在 sem.release() 之前写入，在 sem.acquire() 之后读取
        return inputSurface;
    }

    private void run(Size inputSize, Size outputSize, Surface outputSurface) throws OpenGLException {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            throw new OpenGLException("Unable to get EGL14 display");
        }

        int[] version = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw new OpenGLException("Unable to initialize EGL14");
        }

        // @formatter:off
        int[] attribList = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE
        };

        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, configs.length, numConfigs, 0);
        if (numConfigs[0] <= 0) {
            EGL14.eglTerminate(eglDisplay);
            throw new OpenGLException("Unable to find ES2 EGL config");
        }
        EGLConfig eglConfig = configs[0];

        // @formatter:off
        int[] contextAttribList = {
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                EGL14.EGL_NONE
        };
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, contextAttribList, 0);
        if (eglContext == null) {
            EGL14.eglTerminate(eglDisplay);
            throw new OpenGLException("Failed to create EGL context");
        }

        int[] surfaceAttribList = {
                EGL14.EGL_NONE
        };
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, outputSurface, surfaceAttribList, 0);
        if (eglSurface == null) {
            EGL14.eglDestroyContext(eglDisplay, eglContext);
            EGL14.eglTerminate(eglDisplay);
            throw new OpenGLException("Failed to create EGL window surface");
        }

        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            EGL14.eglDestroySurface(eglDisplay, eglSurface);
            EGL14.eglDestroyContext(eglDisplay, eglContext);
            EGL14.eglTerminate(eglDisplay);
            throw new OpenGLException("Failed to make EGL context current");
        }

        int[] textures = new int[1];
        GLES20.glGenTextures(1, textures, 0);
        GLUtils.checkGlError();
        textureId = textures[0];

        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLUtils.checkGlError();
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLUtils.checkGlError();
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLUtils.checkGlError();
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLUtils.checkGlError();

        blackFrameDetector.initBlackDetectFbo();

        openGLCaptureHelper.init(phonePushVideoInfo, inputSize, captureHeightScale);

        bottomRegionDiffDetector.init(captureHeightScale);
        bottomRegionDiffDetector.setListener(new RoiHashDetector.Listener() {
            @Override
            public void onPixelChanged(float hash, float diff) {

                if (!isRobotOrderOpen) return;
                if (isWindowLand) return;
                if (!isDriverApp) return;


                float diffRealChange = Math.abs(hash - lastRioHash);
                boolean isPageChanged = diffRealChange > rioHashChangeValue;
                if (rioHashChangeValue < 0.01F){
                    CommonLogUtils.i("OpenGLRunner pixel changed: hash=" + hash + " diffRealChange=" + diffRealChange);
                }else {
                    // 第一级：任何像素变化都会触发
                    CommonLogUtils.i("OpenGLRunner pixel changed: hash=" + hash + " diffRealChange=" + diffRealChange);
                }

                if (isPageChanged) {
                    lastRioHash = hash;
                    if (checkIsAlreadyRobotOrderStatus(hash, true)){
                        return;
                    }
                    startCheckOrderBottomUtilStatusChanged(true,  MyRobotOrderBean.ORDER_ROBOT_FROM_TYPE_BOTTOM, 500);
                }
            }

            @Override
            public void onStructureChanged(float hash, float diff) {
                // 第二级：确认结构变化
                CommonLogUtils.logI("OpenGLRunner rioChangedToCapture structure changed: hash=" + hash + " diff=" + diff);
            }

            @Override
            public void onAnimationDetected(float hash, float variance) {
                CommonLogUtils.i("roiHash animation detected: hash=" + hash + " variance=" + variance);
            }

            @Override
            public void onBlackPage(boolean isBlack) {
                if (isDriverApp) {
                    if (isBlack) {
                        blackFrameDetector.detectBlack(textureId, lastMatrix);
                    }else {
                        blackFrameDetector.updateBlackState(false);
                    }
                }
            }
        });

        surfaceTexture = new SurfaceTexture(textureId);
        surfaceTexture.setDefaultBufferSize(inputSize.getWidth(), inputSize.getHeight());
        inputSurface = new Surface(surfaceTexture);

        filter.init();

        surfaceTexture.setOnFrameAvailableListener(surfaceTexture -> {
            if (stopped) {
                // 确保资源释放后绝不再渲染
                return;
            }

            render(outputSize);
        }, handler);
        CommonLogUtils.logI("OpenGLRunner run GL 初始化完成 inputSize=" + inputSize.getWidth() + "x" + inputSize.getHeight()
                + ";outputSize=" + outputSize.getWidth() + "x" + outputSize.getHeight()
                + ";packageName=" + phonePushVideoInfo.getPkgActName());
    }

    private void render(Size outputSize) {

        GLES20.glViewport(0, 0, outputSize.getWidth(), outputSize.getHeight());
        GLUtils.checkGlError();

        surfaceTexture.updateTexImage();

        if (overrideTransformMatrix != null) {
            System.arraycopy(overrideTransformMatrix, 0, lastMatrix, 0, 16);
        } else {
            surfaceTexture.getTransformMatrix(lastMatrix);
        }
        float[] matrix = lastMatrix;

        filter.draw(textureId, matrix);
        if (isDriverApp){
            // 这里不能加isRobotOrderOpen条件判断，因为后面需要检测预约单黑屏；
            // 用户常用的APP；不是网约车APP；不进行检测；提升GPU性能；
            bottomRegionDiffDetector.detect(textureId, lastMatrix);
        }
        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, surfaceTexture.getTimestamp());
        EGL14.eglSwapBuffers(eglDisplay, eglSurface);
    }

    public void stopAndRelease() {
        final Semaphore sem = new Semaphore(0);
        CommonLogUtils.logI("OpenGLRunner stopAndRelease packageName=" + phonePushVideoInfo.getPkgActName());
        handler.post(() -> {
            stopped = true;
            surfaceTexture.setOnFrameAvailableListener(null, handler);

            filter.release();

            blackFrameDetector.release();
            openGLCaptureHelper.release();
            bottomRegionDiffDetector.release();

            int[] textures = {textureId};
            GLES20.glDeleteTextures(1, textures, 0);
            GLUtils.checkGlError();

            EGL14.eglDestroySurface(eglDisplay, eglSurface);
            EGL14.eglDestroyContext(eglDisplay, eglContext);
            EGL14.eglTerminate(eglDisplay);
            eglDisplay = EGL14.EGL_NO_DISPLAY;
            eglContext = EGL14.EGL_NO_CONTEXT;
            eglSurface = EGL14.EGL_NO_SURFACE;
            surfaceTexture.release();
            inputSurface.release();

            sem.release();
        });

        try {
            sem.acquire();
        } catch (InterruptedException e) {
            // 保证行为与该方法是同步调用时一致
            Thread.currentThread().interrupt();
        }
        quit();
        CommonLogUtils.logI("OpenGLRunner stopAndRelease 释放完成");
    }


    public void requestCapture(int fromType, CaptureCallback callback) {
        if (handler == null || stopped) {
            return;
        }
//        if (isCapturing){
//            return 0;
//        }
        isCapturing = true;
        handler.post(() -> {
            if (stopped) {
                isCapturing = false;
                return;
            }
            if (MyRobotOrderBean.isCaptureBottomRioHash(fromType)
                    || MyRobotOrderBean.isCaptureBottom(fromType)) {

                float curRioHash = detectDirect(textureId, lastMatrix);
                if (checkIsAlreadyRobotOrderStatus(curRioHash, false)){
                    CommonLogUtils.logI("OpenGLRunner requestCapture error2 curRioHash=" + curRioHash);
                    return;
                }

                // 主要解决没有识别到订单状态，继续截图识别；如果rioHash相同，微变截图位置再次识别；
                // 如果还是识别失败；不再重试；因为截图一样，rioHash也一样；大概率是识别不到；
                if (lastOcrErrorResultRioHash == curRioHash) {
                    if (openGLCaptureHelper.isAdjustBottomCaptureTopStatus()) {
                        openGLCaptureHelper.refreshAdjustBottomCaptureTopStatus(true);
                    }else {
                        CommonLogUtils.logI("OpenGLRunner requestCapture error1 curRioHash=" + curRioHash);
                        return;
                    }
                }else {
                    openGLCaptureHelper.refreshAdjustBottomCaptureTopStatus(false);
                }
            }
//            surfaceTexture.updateTexImage();
            CaptureCallback captureCallback = new CaptureCallback() {
                @Override
                public void onCaptured(SharedMemory sharedMemory, int width, int height, float capturePosY, float captureHeight, float pixRioHash) {
                    if (callback!=null){
                        callback.onCaptured(sharedMemory, width, height, capturePosY, captureHeight, getCurrentPixRioHash());
                    }
                    isCapturing = false;
                }
            };
            if (MyRobotOrderBean.isCaptureWhole(fromType)
                    || MyRobotOrderBean.isAgainCheck(fromType)
                    || MyRobotOrderBean.isCapturePhoneNum(fromType)){
                openGLCaptureHelper.captureWholeROI(textureId, captureCallback);
            }else {
                openGLCaptureHelper.captureBottomROI(textureId, captureCallback);
            }
        });
    }

    private final Runnable detectRunnable = new Runnable() {
        @Override
        public void run() {
            firstBottomStatusChangeTime = 0L;
            CommonLogUtils.logI("OpenGLRunner startCheckOrderBottomUtilStatusChanged start detect");
            RemoteRobotOrderHelper.getInstance().checkAndCaptureOrderPageInfo(phonePushVideoInfo, false, MyRobotOrderBean.ORDER_ROBOT_FROM_TYPE_BOTTOM);
        }
    };;
    private volatile long firstBottomStatusChangeTime = 0L;
    private float lastOcrErrorResultRioHash = -1F;
    // 循环检测五次；每次检测到底部行程类型发生了变化；
    // 1、检测到底部变化；2、模拟点击了收车或者出车；3、模拟点击了确认行程；

    // 2、有些特殊情况，比如阳光出行，听单的时候，会一直呼吸动画显示，并且diff经常会大于0.02,导致频繁的会调用startCheckOrderBottomUtilStatusChanged，导致无法截图确认状态；
    // 这个时候，需要有个条件判断，超时仍要去执行截图确认状态；

    public void startCheckOrderBottomUtilStatusChanged(Boolean isBottomDetect, int fromType, long delayTime){
        try {
            if (!isDriverApp || !isRobotOrderOpen){
                return;
            }
            long nowTime = System.currentTimeMillis();
            if (firstBottomStatusChangeTime == 0L) {
                firstBottomStatusChangeTime = System.currentTimeMillis();
            }else {
                if (nowTime - firstBottomStatusChangeTime > 2000) {
                    return;
                }
            }
            Handler mainHandler = MyNewServer.mainHandler;
            mainHandler.removeCallbacks(detectRunnable);
            CommonLogUtils.logI("OpenGLRunner startCheckOrderBottomUtilStatusChanged "
                    +"isBottomDetect="+isBottomDetect
                    +";fromType="+fromType
                    +";delayTime="+delayTime
            );
            if (phonePushVideoInfo.getCurRobotOrderBean()!=null
                    && phonePushVideoInfo.getCurRobotOrderBean().type == CommonConstants.ORDER_ROBOT_TYPE_CAR_ARRIVE_END_POS
            ){
                // 已经在行程中，检测是否需要出车，要求速度不要太快，但是为了连环单时候，会短暂出现听单按钮，所以这个时候需要延迟稍微久一点，防止误判；
                mainHandler.postDelayed(detectRunnable,Math.max(1200, delayTime));
            }else {
                mainHandler.postDelayed(detectRunnable, delayTime);
            }
        } catch (Throwable t){
            CommonLogUtils.logI("OpenGLRunner startCheckOrderBottomUtilStatusChanged error="+t);
        }
    }


//    // 没有识别到页面信息的时候；直接重置；加快下一次识别的速度；
//    public void resetCheckOrderBottomUtilStatusChanged() {
//        if (orderBottomCheckCount > 0) {
//            CommonLogUtils.logI("OpenGLRunner resetCheckOrderBottomUtilStatusChanged orderBottomCheckCount="+orderBottomCheckCount+";detectRunnable"+detectRunnable);
//            Handler mainHandler = MyNewServer.mainHandler;
//            mainHandler.removeCallbacks(detectRunnable);
//            openGLCaptureHelper.refreshAdjustBottomCaptureTopStatus(true);
//            if (orderBottomCheckCount > TRY_DETECT_TIMES / 2) {
//                mainHandler.postDelayed(detectRunnable,800);
//            } else {
//                mainHandler.postDelayed(detectRunnable,1000);
//            }
//        }
//    }

//    public void stopCheckOrderBottomUtilStatusChanged() {
//        openGLCaptureHelper.refreshAdjustBottomCaptureTopStatus(false);
//        if (orderBottomCheckCount > 0) {
//            orderBottomCheckCount = 0;
//            CommonLogUtils.logI("OpenGLRunner stopCheckOrderBottomUtilStatusChanged");
//            Handler mainHandler = MyNewServer.mainHandler;
//            mainHandler.removeCallbacks(detectRunnable);
//        }
//    }


//    public void refreshPixRioHash(MyRobotOrderBean curRobotOrderBean) {
//        if (this.captureHeightScale == 0.2f){
//            return;
//        }
//        if (curRobotOrderBean == null || curRobotOrderBean.type <= 0) {
//            return;
//        }
//        int type = curRobotOrderBean.type;
//        int fromType = curRobotOrderBean.fromType;
//        if (MyRobotOrderBean.isOrderDistance(fromType)
//            || MyRobotOrderBean.isCaptureWhole(fromType)
//            || MyRobotOrderBean.isCapturePhoneNum(fromType)
//            || MyRobotOrderBean.isAgainCloseListen(fromType)
//            || MyRobotOrderBean.isNeedAutoClick(fromType)
//        ){
//            return;
//        }
//        float pixRioHash = curRobotOrderBean.pixRioHash;
//        if (pixRioHash < 0){
//            return;
//        }
//
//        MyRobotPixRioHashBean myRobotPixRioHashBean = getMyRobotPixRioHashBean(type);
//        if (myRobotPixRioHashBean == null){
//            myRobotPixRioHashBean = new MyRobotPixRioHashBean();
//            robotTypePixRioHashMap.put(type, myRobotPixRioHashBean);
//        }
//
//        ArrayList<Float> pixRioHashList = myRobotPixRioHashBean.getPixRioHashList();
//        if (type == CommonConstants.ORDER_ROBOT_TYPE_NEED_START_LISTEN_ORDER
//             || type == CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER){
//            for (int i = pixRioHashList.size()-1; i >= 0; i--) {
//                float item = pixRioHashList.get(i);
//                if (Math.abs(item-pixRioHash) < 0.005){
//                    return;
//                }else if (Math.abs(item-pixRioHash) > 0.02){
//                    // 可能是全屏的加载loading 黑色蒙层；需要排除；取更大的值；没有蒙层值更大；页面越白  hash值越大
//                    if (item < pixRioHash){
//                        pixRioHashList.remove(i);
//                    }else {
//                        return;
//                    }
//                }
//            }
//            pixRioHashList.add(pixRioHash);
//            CommonLogUtils.logI("OpenGLRunner refreshPixRioHash " +
//                    "packageName=" + phonePushVideoInfo.getPkgActName()
//                    + ";type=" + type
//                    + ";pixRioHash=" + pixRioHash
//                    + ";pixRioHashList="+pixRioHashList);
//        }
//    }


    private MyRobotPixRioHashBean getMyRobotPixRioHashBean(int type){
        MyRobotPixRioHashBean myRobotPixRioHashBean = robotTypePixRioHashMap.get((Integer) type);
        if (myRobotPixRioHashBean==null){
            myRobotPixRioHashBean = new MyRobotPixRioHashBean();
            myRobotPixRioHashBean.setType(type);
            robotTypePixRioHashMap.put(type, myRobotPixRioHashBean);
        }
        return myRobotPixRioHashBean;
    }


    public float getCurrentPixRioHash() {
        return bottomRegionDiffDetector.getCurrentPixRioHash();
    }

    public float getLeftPixRioHash() {
        return bottomRegionDiffDetector.getLeftPixRioHash();
    }

    public float getRightPixRioHash() {
        return bottomRegionDiffDetector.getRightPixRioHash();
    }

    public float getCenterPixRioHash() {
        return bottomRegionDiffDetector.getCenterPixRioHash();
    }

    public float detectDirect(int textureId, float[] lastMatrix) {
        return bottomRegionDiffDetector.detectDirect(textureId, lastMatrix);
    }




    private int maxRefreshPixRioHashRunnableCount = 0;
    private final Runnable refreshPixRioHashRunnable = new Runnable() {
            @Override public void run() {
                if (maxRefreshPixRioHashRunnableCount > 10) {
                    curCalType = -1;
                    curCalCount = 0;
                    bottomCaptureCenterY = 0F;
                    return;
                }
                maxRefreshPixRioHashRunnableCount++;
                RemoteRobotOrderHelper.getInstance().checkAndCaptureOrderPageInfo(
                        phonePushVideoInfo,
                        false,
                        MyRobotOrderBean.ORDER_ROBOT_FROM_TYPE_BOTTOM_FOR_RIO_HASH);
                MyNewServer.mainHandler.postDelayed(refreshPixRioHashRunnable,1500);
            }
    };


    public void checkAndCaptureOrderPageInfo(MyRobotOrderBean curRobotOrderBean) {
        if (curRobotOrderBean == null) {
            return;
        }
        CommonLogUtils.logI("OpenGLRunner checkAndCaptureOrderPageInfo 收到 OCR 结果 type=" + curRobotOrderBean.type
                + ";fromType=" + curRobotOrderBean.fromType);
        int lastRobotOrderType = phonePushVideoInfo.getCurRobotOrderBean().type;
        String taxiPackageName = curRobotOrderBean.taxiPackageName;
        if (curRobotOrderBean.type > 0) {
            // 识别到准确的订单状态
            lastOcrErrorResultRioHash = -1F;
            openGLCaptureHelper.refreshAdjustBottomCaptureTopStatus(false);
            setCurRobotOrderBean(curRobotOrderBean);
        }else {
            // 没有识别到订单状态；
            if (curRobotOrderBean.type == -3) {
                // 截图识别超时；需要再次截图去OCR识别；
                lastOcrErrorResultRioHash = -1F;
                openGLCaptureHelper.refreshAdjustBottomCaptureTopStatus(false);
                startCheckOrderBottomUtilStatusChanged(false, MyRobotOrderBean.ORDER_ROBOT_FROM_TYPE_BOTTOM, 100);
            }else if (curRobotOrderBean.type == -1) {
                // 检测是不是滴滴司机端 来单前的提示弹窗；这个时候直接认定是来单了；需要去关闭收车；加快收车速度；
                if (lastRobotOrderType == CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER
                        && taxiPackageName.startsWith("com.sdu.didi.gsui")
                        // 来单提示单窗的字 显示是七点和终点，字数较多；
                        // 如果是抢单的提示弹窗，这个识别到的字数较少，到底啦抢单，这个情况下不用去关闭收车；
                        && curRobotOrderBean.mainTextStr.length() > 5
                        && !curRobotOrderBean.mainTextStr.contains("抢")
                ) {
                    float leftPixRioHash = getLeftPixRioHash();
                    float rightPixRioHash = getRightPixRioHash();
                    CommonLogUtils.logI("OpenGLRunner leftPixRioHash=" + leftPixRioHash + ";rightPixRioHash=" + rightPixRioHash);
                    if (leftPixRioHash <= 0.2 && leftPixRioHash == rightPixRioHash){
                        // 0.15294118 是接到单的弹窗的的hash值；
                        RemoteRobotOrderHelper.getInstance().stopAllWindowToListeningOrder(phonePushVideoInfo);
                        return;
                    }
                }
                lastOcrErrorResultRioHash = curRobotOrderBean.pixRioHash;
                startCheckOrderBottomUtilStatusChanged(false, MyRobotOrderBean.ORDER_ROBOT_FROM_TYPE_BOTTOM, 500);
            }else if (curRobotOrderBean.type == -4) {
                openGLCaptureHelper.refreshAdjustBottomCaptureTopStatus(false);
                CommonLogUtils.i("OpenGLRunner 没有识别到文字，忽略处理");
            }else {
                openGLCaptureHelper.refreshAdjustBottomCaptureTopStatus(false);
            }
        }
    }

    public void setCurRobotOrderBean(MyRobotOrderBean curRobotOrderBean) {
        firstBottomStatusChangeTime = 0L;
        if (curRobotOrderBean == null || curRobotOrderBean.type <= 0) {
            return;
        }
        int curType = curRobotOrderBean.type;
        int fromType = curRobotOrderBean.fromType;

        if (MyRobotOrderBean.isCaptureBottom(fromType)
                || MyRobotOrderBean.isCaptureBottomRioHash(fromType)) {

            if (this.captureHeightScale == 0.2f) {
                if (bottomCaptureCenterY == 0.0F){
                    bottomCaptureCenterY = getBottomCaptureCenterY(curRobotOrderBean);
                    curCalCount = 0;
                    maxRefreshPixRioHashRunnableCount = 0;
                    MyNewServer.mainHandler.removeCallbacks(refreshPixRioHashRunnable);
                    MyNewServer.mainHandler.postDelayed(refreshPixRioHashRunnable,1500);
                }else {
                    int centerY = getBottomCaptureCenterY(curRobotOrderBean);
                    if (Math.abs(bottomCaptureCenterY - centerY) < 40){
                        bottomCaptureCenterY = centerY;
                        curCalCount ++;
                        if (curCalCount >= 2){
                            resetBottomHeightScale(curRobotOrderBean);
                            curCalCount = 0;
                        }
                    }else {
                        bottomCaptureCenterY = centerY;
                        curCalCount = 0;
                    }
                }
                return;
            }

            float pixRioHash = curRobotOrderBean.pixRioHash;
            if (pixRioHash < 0) {
                return;
            }

            MyRobotPixRioHashBean myRobotPixRioHashBean = getMyRobotPixRioHashBean(curType);
            CommonLogUtils.logI("OpenGLRunner setCurRobotOrderBean 1");
            if (curCalType == -1 || curCalType != curType) {
                if (curCalType != -1) {
                    MyRobotPixRioHashBean temp = getMyRobotPixRioHashBean(curCalType);
                    temp.setTempRobotOrderBean(null);
                    curCalType = -1;
                    curCalCount = 0;
                }
                CommonLogUtils.logI("OpenGLRunner setCurRobotOrderBean 2");
                if (curType == CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER) {
                    MyRobotOrderBean myRobotOrderBean = myRobotPixRioHashBean.getOneRobotOrderBean();
                    if (MyRobotOrderBean.isMainTextTipsSame(myRobotOrderBean, curRobotOrderBean)) {
                        curCalType = -1;
                        curCalCount = 0;
                        maxRefreshPixRioHashRunnableCount = 0;
                        MyNewServer.mainHandler.removeCallbacks(refreshPixRioHashRunnable);
                        myRobotPixRioHashBean.addPixRioHashList(curRobotOrderBean);
                        Pair<Float,Float> minMaxPixRioHash = myRobotPixRioHashBean.getMinMaxPixRioHash();
                        for (Float f : listeningRioHashSet) {
                            if (f > minMaxPixRioHash.first - 0.02F && f < minMaxPixRioHash.second + 0.02F){
                                MyRobotOrderBean copy = curRobotOrderBean.copy();
                                copy.pixRioHash = f;
                                myRobotPixRioHashBean.addPixRioHashList(copy);
                            }
                        }
                        listeningRioHashSet.clear();
                        myRobotPixRioHashBean.setTempRobotOrderBean(null);
                        CommonLogUtils.logI("OpenGLRunner setRioHashOk3 " +
                                ";packageName=" + phonePushVideoInfo.getPkgActName()
                                + ";type=" + curType
                                + ";pixRioHash=" + pixRioHash
                                + ";myRobotPixRioHashBean="+myRobotPixRioHashBean);
                        return;
                    }
                    curCalType = curType;
                    curCalCount = 0;
                    maxRefreshPixRioHashRunnableCount = 0;
                    MyNewServer.mainHandler.removeCallbacks(refreshPixRioHashRunnable);
                    MyNewServer.mainHandler.postDelayed(refreshPixRioHashRunnable,1500);
                    myRobotPixRioHashBean.setTempRobotOrderBean(curRobotOrderBean);
                    CommonLogUtils.logI("OpenGLRunner setCurRobotOrderBean 5");
                }else {
                    if (myRobotPixRioHashBean.checkPixRioHashIsSame(pixRioHash) == null) {
                        curCalType = curType;
                        curCalCount = 0;
                        myRobotPixRioHashBean.setTempRobotOrderBean(curRobotOrderBean);
                        maxRefreshPixRioHashRunnableCount = 0;
                        MyNewServer.mainHandler.removeCallbacks(refreshPixRioHashRunnable);
                        MyNewServer.mainHandler.postDelayed(refreshPixRioHashRunnable,1500);
                        CommonLogUtils.logI("OpenGLRunner setCurRobotOrderBean 3");
                    }else {
                        curCalType = -1;
                        curCalCount = 0;
                        MyNewServer.mainHandler.removeCallbacks(refreshPixRioHashRunnable);
                        CommonLogUtils.logI("OpenGLRunner setCurRobotOrderBean 4");
                    }
                }
            }else {
                if (curType == CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER) {
                    if (MyRobotOrderBean.isCaptureBottomRioHash(fromType)) {
                        MyRobotOrderBean tempRobotOrderBean = myRobotPixRioHashBean.getTempRobotOrderBean();
                        float lastTempRioHash = 0F;
                        if (tempRobotOrderBean != null) {
                            lastTempRioHash = myRobotPixRioHashBean.getTempRobotOrderBean().pixRioHash;
                        }
                        CommonLogUtils.logI("OpenGLRunner setCurRobotOrderBean 6");
                        if (MyRobotOrderBean.isMainTextTipsSame(tempRobotOrderBean, curRobotOrderBean)){
                            curCalType = -1;
                            curCalCount = 0;
                            MyNewServer.mainHandler.removeCallbacks(refreshPixRioHashRunnable);
                            if (lastTempRioHash != 0F) {
                                myRobotPixRioHashBean.addPixRioHashList(tempRobotOrderBean);
                            }
                            myRobotPixRioHashBean.addPixRioHashList(curRobotOrderBean);
                            myRobotPixRioHashBean.setTempRobotOrderBean(null);
                            CommonLogUtils.logI("OpenGLRunner setRioHashOk2 " +
                                    ";packageName=" + phonePushVideoInfo.getPkgActName()
                                    + ";type=" + curType
                                    + ";pixRioHash=" + pixRioHash
                                    + ";myRobotPixRioHashBean="+myRobotPixRioHashBean);
                        }else {
                            myRobotPixRioHashBean.setTempRobotOrderBean(curRobotOrderBean);
                        }
                    }
                }else {
                    if (myRobotPixRioHashBean.checkPixRioHashIsSame(pixRioHash) != null){
                        curCalType = -1;
                        curCalCount = 0;
                        MyNewServer.mainHandler.removeCallbacks(refreshPixRioHashRunnable);
                        CommonLogUtils.logI("OpenGLRunner setCurRobotOrderBean 7");
                    }else {
                        if (MyRobotOrderBean.isCaptureBottomRioHash(fromType)) {
                            // 检测并确认rioHash值
                            MyRobotOrderBean tempRobotOrderBean = myRobotPixRioHashBean.getTempRobotOrderBean();
                            if (tempRobotOrderBean == null) {
                                return;
                            }
                            float ocrRioHash = tempRobotOrderBean.pixRioHash;
                            CommonLogUtils.logI("OpenGLRunner setCurRobotOrderBean 8");
                            if (curType == CommonConstants.ORDER_ROBOT_TYPE_CAR_ARRIVE_END_POS
                                    || curType == CommonConstants.ORDER_ROBOT_TYPE_START_NEW_ORDER
                                    || curType == CommonConstants.ORDER_ROBOT_TYPE_NEED_START_LISTEN_ORDER
                            ){
                                // 新订单来了和前往目的地
                                if (pixRioHash == ocrRioHash) {
                                    curCalCount = curCalCount + 1;
                                    int calCount = 3;
                                    if (curCalCount >= calCount) {
                                        myRobotPixRioHashBean.addPixRioHashList(curRobotOrderBean);
                                        MyNewServer.mainHandler.removeCallbacks(refreshPixRioHashRunnable);
                                        curCalType = -1;
                                        curCalCount = 0;
                                        CommonLogUtils.logI("OpenGLRunner setRioHashOk1 " +
                                                ";packageName=" + phonePushVideoInfo.getPkgActName()
                                                + ";type=" + curType
                                                + ";pixRioHash=" + pixRioHash
                                                + ";myRobotPixRioHashBean="+myRobotPixRioHashBean);
                                    }
                                }else {
                                    curCalCount = 0;
                                    myRobotPixRioHashBean.setTempRobotOrderBean(curRobotOrderBean);
                                }
                            }
                        }
                    }
                }
            }
        }
    }



    private int getBottomCaptureCenterY(MyRobotOrderBean curRobotOrderBean){
        int height = curRobotOrderBean.mainTextRect.height();
        int top = curRobotOrderBean.mainTextRect.top;
        int videoPushHeight = phonePushVideoInfo.getVideoPushHeight();
        if (videoPushHeight<=0){
            return 0;
        }
        if (height <= 0 || curRobotOrderBean.type < 0) {
            return 0;
        }

        if (top <= videoPushHeight * 0.8f) {
            return 0;
        }

        return curRobotOrderBean.mainTextRect.centerY();
    }

    public boolean isBlackPageShowing() {
        return blackFrameDetector.isBlackPageShowing();
    }



    private boolean checkIsAlreadyRobotOrderStatus(float curRioHash, boolean isCheckListening){
        int curType = phonePushVideoInfo.getCurRobotOrderBean().type;
        if (curType > 0) {
            MyRobotPixRioHashBean myRobotPixRioHashBean = getMyRobotPixRioHashBean(curType);
            // 当前正在听单中；
            if (curType == CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER) {
                int[] typeArr = {
                        CommonConstants.ORDER_ROBOT_TYPE_START_NEW_ORDER,
                        CommonConstants.ORDER_ROBOT_TYPE_NEED_START_LISTEN_ORDER,
                };
                if (checkAndRefreshRobotOrderBeanByRioHash(typeArr, curRioHash, curType,false)){
                    return true;
                }
            }else if (curType == CommonConstants.ORDER_ROBOT_TYPE_CAR_ARRIVE_END_POS) {
                int[] typeArr = {
                        CommonConstants.ORDER_ROBOT_TYPE_NEED_START_LISTEN_ORDER,
                };
                if (checkAndRefreshRobotOrderBeanByRioHash(typeArr, curRioHash, curType, true)){
                    return true;
                }
            }else if (curType == CommonConstants.ORDER_ROBOT_TYPE_START_NEW_ORDER) {
                int[] typeArr = {
                        CommonConstants.ORDER_ROBOT_TYPE_CAR_ARRIVE_END_POS,
                        CommonConstants.ORDER_ROBOT_TYPE_NEED_START_LISTEN_ORDER,
                };
                if (checkAndRefreshRobotOrderBeanByRioHash(typeArr, curRioHash, curType,true)){
                    return true;
                }
            }else if (curType == CommonConstants.ORDER_ROBOT_TYPE_NEED_START_LISTEN_ORDER) {
                int[] typeArr = {};
                if (checkAndRefreshRobotOrderBeanByRioHash(typeArr, curRioHash, curType, true)){
                    return true;
                }
            }

            if (isCheckListening){
                // 判断是否已经是当前页面状态的hash值；主要是听单中和开始听单的动画；不做处理；
                if ((curType == CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER)) {
                    if (myRobotPixRioHashBean.checkPixRioHashIsSame(curRioHash) != null){
                        CommonLogUtils.i("OpenGLRunner listening animation Changed"
                                + ";packageName="+phonePushVideoInfo.getPkgActName()
                                + ";pixRioHash="+curRioHash
                                + ";myRobotPixRioHashBean="+myRobotPixRioHashBean
                        );
                        // 因为是听单动画；如果按照delayTime=500逻辑；每次测量的rioHash不是实时的可以全覆盖整个动画过程；所以这个时候需要马上去截图获取rioHash；
                        return true;
                    }else {
                        listeningRioHashSet.add(curRioHash);
                    }
                }else {
                    listeningRioHashSet.clear();
                }
            }
        }
        return false;
    }


    private boolean checkAndRefreshRobotOrderBeanByRioHash(int[] typeArr, float curRioHash, int curType, boolean isDetectListen){
        for (int typeItem : typeArr) {
            if (typeItem == CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER){
                continue;
            }
            MyRobotPixRioHashBean startListenPixRioHashBean = getMyRobotPixRioHashBean(typeItem);
            MyRobotOrderBean myRobotOrderBean = startListenPixRioHashBean.checkPixRioHashIsSame(curRioHash);
            if (myRobotOrderBean != null) {
                CommonLogUtils.logI("OpenGLRunner curHash change from " + curType + " to " + typeItem);
                myRobotOrderBean.captureTime = System.currentTimeMillis();
                myRobotOrderBean.fromType = MyRobotOrderBean.ORDER_ROBOT_FROM_TYPE_BOTTOM;
                RemoteRobotOrderHelper.getInstance().dealWithMyRobotOrderBean(myRobotOrderBean);
                return true;
            }
        }

//        if (isDetectListen && isAllRioHashOk) {
//            // 听单中
//            // 听单中不能根据他的范围，直接去确认就是听单中，不然会出现切换其他页面，但是计算的rioHash值在听单范围内，导致误判断是听单，从而会重新打开其他的平台；
//            MyRobotPixRioHashBean startListenPixRioHashBean = getMyRobotPixRioHashBean(CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER);
//            if (startListenPixRioHashBean.checkPixRioHashIsNotListen(hash)) {
//                CommonLogUtils.logI("OpenGLRunner curHash change is not target");
//                lastRioHash = hash;
//                return true;
//            }
//        }
        return false;
    }



    public void resetBottomHeightScale(MyRobotOrderBean curRobotOrderBean){
        int height = curRobotOrderBean.mainTextRect.height();
        int top = curRobotOrderBean.mainTextRect.top;
        int type = curRobotOrderBean.type;
        if (type < 0) {
            return;
        }
        int videoPushHeight = phonePushVideoInfo.getVideoPushHeight();
        if (videoPushHeight<=0){
            return;
        }
        if (height <= 0 || curRobotOrderBean.type < 0) {
            return;
        }

        if (top <= videoPushHeight * 0.8f) {
            return;
        }

        float captureHeightScale = Math.max(height * 3F / videoPushHeight, 0.07F);

        float capturePosYScale = curRobotOrderBean.mainTextRect.centerY() * 1.0f / videoPushHeight - captureHeightScale / 2;

        if (capturePosYScale <= 0.8f || captureHeightScale >= 0.2f) {
            return;
        }

        if (capturePosYScale + captureHeightScale >= 1.0F) {
            captureHeightScale = 1.0F - capturePosYScale;
        }

        CommonLogUtils.logI("OpenGLRunner resetBottomHeightScale " +
                "height=" +height +
                ";top=" +top +
                ";videoPushHeight=" +videoPushHeight +
                "captureHeightScale=" +captureHeightScale +
                ";capturePosYScale=" +capturePosYScale +
                ";packageName=" + phonePushVideoInfo.getPkgActName());
        float finalCaptureHeightScale = captureHeightScale;
        handler.post(new Runnable() {
            @Override public void run() {
                openGLCaptureHelper.resetBottomHeightScale(finalCaptureHeightScale, capturePosYScale);
            }
        });

        if (this.captureHeightScale == 0.2f) {
            this.capturePosYScale = capturePosYScale;
            this.captureHeightScale = captureHeightScale;
            setRoi(
                    0.02f,
                    curRobotOrderBean.mainTextRect.top * 1.0f / videoPushHeight,
                    0.98f,
                    curRobotOrderBean.mainTextRect.bottom * 1.0f / videoPushHeight
            );
        }
    }


//    public void resetTopHeightScale(MyRobotOrderBean curRobotOrderBean){
//        if (!MyRobotOrderBean.isOrderDistance(curRobotOrderBean.fromType)){
//            return;
//        }
//        if (curRobotOrderBean.type != CommonConstants.ORDER_ROBOT_TYPE_CAR_ARRIVE_END_POS){
//            return;
//        }
//
//        if (capturePosYScaleTop > 0.0F){
//            return;
//        }
//
//        int height = curRobotOrderBean.mainTextRect.height();
//        int top = curRobotOrderBean.mainTextRect.top;
//        int videoPushHeight = phonePushVideoInfo.getVideoPushHeight();
//        CommonLogUtils.logI("OpenGLRunner resetTopHeightScale " +
//                "height=" +height +
//                ";top=" +top +
//                ";videoPushHeight=" +videoPushHeight +
//                ";packageName=" + phonePushVideoInfo.getPkgActName());
//        if (height <= 0 || curRobotOrderBean.type < 0) {
//            return;
//        }
//
//        if (top > videoPushHeight * 0.4f || top <= videoPushHeight * 0.1f) {
//            return;
//        }
//
//        float captureHeightScaleTop = height * 2F / videoPushHeight;
//        float capturePosYScaleTop = (top - height*0.5F) / videoPushHeight;
//
//        this.captureHeightScaleTop = captureHeightScaleTop;
//        this.capturePosYScaleTop = capturePosYScaleTop;
//        handler.post(new Runnable() {@Override public void run() {
//            openGLCaptureHelper.resetTopHeightScale(captureHeightScaleTop, capturePosYScaleTop);
//        }});
//    }


    public void setRoi(float left, float top, float right, float bottom) {
        bottomRegionDiffDetector.setRoi(left, top, right, bottom);
    }

    public MyRobotOrderBean getClickCurRobotOrderBean(int type, float pixRioHash) {
        MyRobotPixRioHashBean myRobotPixRioHashBean = getMyRobotPixRioHashBean(type);
        MyRobotOrderBean myRobotOrderBean = myRobotPixRioHashBean.getMyRobotOrderBean(pixRioHash);
        return myRobotOrderBean;
    }


    public void resetRobotOrderStatus(boolean isRobotOrderOpen){
        CommonLogUtils.logI("OpenGLRunner resetRobotOrderStatus isRobotOrderOpen=" + isRobotOrderOpen
                + ";packageName=" + phonePushVideoInfo.getPkgActName());
        this.isRobotOrderOpen = isRobotOrderOpen;
        checkAndResetDriverAppStatus();
        if (!isRobotOrderOpen){
            MyRobotOrderBean myRobotOrderBean = new MyRobotOrderBean();
            myRobotOrderBean.packageName = CommonConstants.CAST_MAIN_WINDOW_UUID;
            myRobotOrderBean.type = -2;
            String jsonStr = new Gson().toJson(myRobotOrderBean);
//            RemoteAdbManager.getInstance().sendStatusDataToOthers("ACTION_ROBOT_ORDER_WINDOW_INFO", jsonStr);
        }else {
            if (phonePushVideoInfo.getCurRobotOrderBean() != null){
                String jsonStr = new Gson().toJson(phonePushVideoInfo.getCurRobotOrderBean());
//                RemoteAdbManager.getInstance().sendStatusDataToOthers("ACTION_ROBOT_ORDER_WINDOW_INFO", jsonStr);
            }
        }
    }


    public void checkAndResetDriverAppStatus(){
        String robotOrderDisablePackageNames = RemoteRobotOrderHelper.getInstance().robotOrderDisablePackageNames;
        String pkgActName = phonePushVideoInfo.getPkgActName();
        isDriverApp = RemoteAdbManager.getInstance().isDriverApp(pkgActName);
        checkIsSpecialApp(pkgActName);
        if (robotOrderDisablePackageNames.contains(pkgActName)){
            isDriverApp = false;
        }
    }


    private void checkIsSpecialApp(String packageNameStr){
        if (packageNameStr.equals("com.szzc.ucar.ptdriver")){
            rioHashChangeValue = 0.003F;
        }else {
            rioHashChangeValue = 0.01F;
        }
    }
}
