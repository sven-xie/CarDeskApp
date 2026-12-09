package com.sven.cardesk.orderassistant

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import com.sven.cardesk.BuildConfig
import com.sven.cardesk.data.BaseBean
import java.nio.ByteBuffer

/**
 * 网约车订单助手共用的数据模型。
 *
 * 状态取值刻意与 MyCar/CarPhoneExtention 保持一致，以便一比一还原原助手的行为。
 */
object OrderTypes {

    const val TYPE_NONE = -1
    const val TYPE_ARRIVE_END = 2
    const val TYPE_START_NEW_ORDER = 3
    const val TYPE_LISTENING = 4
    const val TYPE_NEED_START_LISTEN = 5
    const val TYPE_CHECK_AGAIN = 6

    const val FROM_BOTTOM = 0
    const val FROM_WHOLE_PAGE = 1
    const val FROM_CHECK_AGAIN = 4
    const val FROM_BOTTOM_FOR_RIO_HASH = 5

    /** 语音“完成 / 结束行程”后，整页查找“继续接单 / 继续听单 / 继续出车”按钮。 */
    const val FROM_RESUME_LISTEN = 6

    /** 语音报出连续四位数字后，整页识别手机尾号输入页与数字键盘。 */
    const val FROM_VOICE_PHONE_TAIL = 7

    /** 行程中底部 type=-1 后的整页状态巡检：手机尾号页、继续接单页等。 */
    const val FROM_TRIP_PAGE_STATE = 8

    const val PACKAGE_UCAR = "com.szzc.ucar.ptdriver"
    const val PACKAGE_DIDI = "com.sdu.didi.gsui"
    const val PACKAGE_WANSHUN = "com.wsecar.wsjcsj"
    const val PACKAGE_WANSHUN_2 = "com.wsecar.wsjc"

    private val driverPackages = hashSetOf(
        // 滴滴
        "com.sdu.didi.gsui",
        "com.didi.driver",
        "com.sdu.didi.psnger",
        // 阳光出行
        "com.jryg.driver",
        "www.feidechuxingdriver.com",
        "com.xixingjisuban.driver",
        // 东潮出行
        "com.dongchaochuxingsiji.com",
        // 优 e 出行
        "com.driver.youechuxing",
        "com.youejisuban.driver",
        // 鞍马出行
        "com.anma.chuxing.driver",
        "com.amcx.driver",
        "com.anmajisuban.driver",
        // 妥妥 E 行
        "com.tuotuo.driver",
        // 首汽约车
        "com.ichinait.gbdriver",
        // 花小猪
        "com.huaxiaozhu.driver",
        // 享道出行
        "com.saicmobility.driver",
        // 365 约车
        "cn.bus365.wyc.drivergd",
        "com.slwjisuban.driver",
        "cn.wyc.phone",
        // 风韵出行
        "com.fengyuncx.yydriver",
        "com.fengyunjisuban.driver",
        // 斑马快跑
        "cn.app.bm.driver.geo",
        "com.honghusaas.yiqi.driver",
        // 及时用车
        "com.jsyc.driver",
        "com.jishijisuban.driver",
        // K9 用车
        "com.k9.yueyue.driver",
        // 好的出租 / 优 e 出租 / 聚的出租 / 嘀嗒出租
        "com.gdhaode.taxi.driver",
        "com.youecz.driver",
        "com.xinchuzu.driver",
        "com.didapinche.taxidriver",
        // 添猫 / 小巷 / 方舟 / 呼我
        "com.tmsj.driver.android.driver",
        "com.xiaoxiangyuechesijiduanck.driver",
        "com.honghusaas.fangzhouxing.driver",
        "cn.heycars.travel.driver.huwo",
        // T3 / 迪尔 / 犇犇
        "com.t3go.driver",
        "com.zhixiangdier.driver",
        "com.yaxon.passenger.gansu",
        // 如祺 / 曹操 / 神州 / 哈喽 / 万顺
        "com.ruqi.driver",
        "com.ruqi.travel",
        "cn.caocaokeji.dcdriver",
        "com.szzc.ucar.ptdriver",
        "com.easymin.daijia.gddriver.halouV6",
        "com.wsecar.wsjcsj",
        // 其他
        "com.yuexing.driver.android",
        "com.juyou.chuzu.driver",
        "com.kuaike.chuxing.driver",
        "com.xinghui.driver",
        "com.feibao.driver",
        "com.tengfei.driver"
    )

    /** 与 CarPhoneExtention 使用的包名判定保持一致。 */
    fun isDriverApp(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
//        if (BuildConfig.DEBUG) {
//            return true
//        }
        if (packageName == "com.xiaolachuxing.driver") return false
        if (driverPackages.contains(packageName)) return true
        if (OrderTextRules.robotPackageList.contains(packageName)) return true
        return packageName.contains("driver", ignoreCase = true)
    }

    fun isCaptureBottom(fromType: Int): Boolean = fromType % 10 == FROM_BOTTOM

    fun isCaptureWhole(fromType: Int): Boolean = fromType % 10 == FROM_WHOLE_PAGE

    fun isAgainCheck(fromType: Int): Boolean = fromType % 10 == FROM_CHECK_AGAIN

    fun isCaptureBottomRioHash(fromType: Int): Boolean =
        fromType % 10 == FROM_BOTTOM_FOR_RIO_HASH

    fun isResumeListen(fromType: Int): Boolean =
        fromType % 10 == FROM_RESUME_LISTEN

    fun isVoicePhoneTail(fromType: Int): Boolean =
        fromType % 10 == FROM_VOICE_PHONE_TAIL

    fun isTripPageState(fromType: Int): Boolean =
        fromType % 10 == FROM_TRIP_PAGE_STATE

    fun typeTitle(type: Int): String = when (type) {
        TYPE_ARRIVE_END -> "到达终点"
        TYPE_START_NEW_ORDER -> "行程中"
        TYPE_LISTENING -> "听单中"
        TYPE_NEED_START_LISTEN -> "已收车"
        else -> ""
    }
}

data class OrderTextLine(
    val text: String,
    val rect: Rect,
    val confidence: Float
) : BaseBean()

data class OrderTextGroup(
    val text: String,
    val lines: List<OrderTextLine>
) : BaseBean()

data class OrderClassification(
    val type: Int,
    val text: String,
    val rect: Rect,
    val fromType: Int,
    var tip: String = ""
) : BaseBean()

interface OrderAssistantWindow {
    val orderPackageName: String?
    val orderDisplayId: Int
    val orderWidth: Int
    val orderHeight: Int

    fun orderCaptureBitmap(targetWidth: Int = 0, targetHeight: Int = 0): Bitmap?
    fun orderTap(x: Float, y: Float): Boolean
    fun orderSwipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long
    ): Boolean

    fun orderKeyTap(keyCode: Int): Boolean
    fun showOrderAssistantTip(text: String?, highlight: Boolean = false)
    fun showOrderAssistantStatus(type: Int, disabled: Boolean, enabled: Boolean)
    fun orderSetRoiHashListener(listener: ((OrderOcrHelper.RoiHashResult) -> Unit)?)
    fun orderSetRoiHashRegion(left: Float, top: Float, right: Float, bottom: Float)
    fun orderHasGlHash(): Boolean

    /**
     * 截取一帧用于 OCR。
     *
     * @param fullPage true 截取整个显示区域；false 只截取底部 hash ROI。
     * @param expandRatio 未识别到 type 时放大截图区域的比例：截图高度上下各扩展
     *        `原截图高度 * expandRatio`，总高度变为原来的 `1 + 2 * expandRatio` 倍
     *        （向下最多扩展到窗口最底部）。0 表示不放大。
     */
    fun orderCaptureOcrFrame(fullPage: Boolean, expandRatio: Float = 0f): OcrFrame?
    fun orderGlRioHash(): OrderOcrHelper.RoiHashResult?
}

/**
 * 由渲染器可复用的 RGBA [ByteBuffer] 支撑的一帧 OCR 截图。
 *
 * [bitmap] 在首次访问时才惰性创建，因此很早就被丢弃的帧（黑屏、无需 OCR）不会分配
 * Bitmap。该缓冲区由 GL 渲染器持有并复用，仅在下次截帧被阻塞期间有效；调用方必须在
 * 请求下一帧之前消费完它。
 */
class OcrFrame(
    val pixels: ByteBuffer,
    val width: Int,
    val height: Int,
    val hash: OrderOcrHelper.RoiHashResult,
    val ocrRect: RectF,
) {
    val bitmap: Bitmap by lazy {
        val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        pixels.position(0)
        result.copyPixelsFromBuffer(pixels)
        result
    }
}

data class RioHashEntry(
    val type: Int,
    var hash: Float,
    var text: String,
    var rect: Rect,
    var fromType: Int,
    val width: Int,
    val height: Int,
    val hashLeft: Float,
    val hashTop: Float,
    val hashRight: Float,
    val hashBottom: Float
) : BaseBean()

/**
 * 所有窗口共享的 OCR 队列中的一次识别请求（对应 CarPhoneExtention 的 RobotOrderOcrBean）。
 *
 * 截图动作发生在 OCR 线程出队之后，所以这里只记录“对哪个窗口、按哪种类型处理”：
 * - [type] 与参考实现的 fromType 一致；
 * - 同窗口同类型的事件在入队时会被覆盖，避免页面高频变化时堆积识别任务。
 */
data class OcrEventEntry(
    val packageName: String,
    val fromType: Int,
    val window: OrderAssistantWindow? = null,
    val state: OrderWindowState? = null,
    val expectType: Int = OrderTypes.TYPE_NONE,
    /** 入队时的窗口布局版本；窗口尺寸变化后旧事件会失效。 */
    val layoutGeneration: Int = 0,
    /** 语音报出的四位数字；仅 [OrderTypes.FROM_VOICE_PHONE_TAIL] 使用。 */
    val phoneDigits: String? = null,
    val requestAt: Long = System.currentTimeMillis(),
) : BaseBean() {
    /** 与参考实现 OpenGLRunner.requestCapture 的整页/局部判断保持一致。 */
    val fullPage: Boolean
        get() = OrderTypes.isCaptureWhole(fromType) ||
                OrderTypes.isAgainCheck(fromType) ||
                OrderTypes.isResumeListen(fromType) ||
                OrderTypes.isVoicePhoneTail(fromType) ||
                OrderTypes.isTripPageState(fromType)
}

data class OrderWindowState(
    val packageName: String,
    var type: Int = OrderTypes.TYPE_NONE,
    var fromType: Int = OrderTypes.FROM_BOTTOM,
    var mainText: String = "",
    var mainRect: Rect = Rect(),
    var captureAt: Long = 0L,
    var lastScanAt: Long = 0L,
    var lastOcrAt: Long = 0L,
    var lastRoiHash: Float = -1f,
    var firstBottomStatusChangeTime: Long = 0L,
    var detectRunnable: Runnable? = null,
    var detectHandler: Handler = Handler(Looper.getMainLooper()),
    var hashLeft: Float = 0f,
    var hashTop: Float = 0.80f,
    var hashRight: Float = 1f,
    var hashBottom: Float = 1f,
    var curCalType: Int = OrderTypes.TYPE_NONE,
    var curCalCount: Int = 0,
    var tempCacheEntry: RioHashEntry? = null,
    var listeningRioHashSet: MutableSet<Float> = HashSet(),
    var bottomCaptureCenterY: Int = 0,
    var bottomCalibrationCount: Int = 0,
    var roiRefreshCount: Int = 0,
    var roiRefreshRunnable: Runnable? = null,
    var lastTypeChangeAt: Long = 0L,
    var rioHashCache: MutableMap<Int, MutableList<RioHashEntry>> = HashMap(),
    var lastAutoClickAt: Long = 0L,
    var lastAutoClickKey: String = "",
    var expectClickType: Int = OrderTypes.TYPE_NONE,
    var expectAt: Long = 0L,
    var expectClicked: Boolean = false,
    var welcomePending: Boolean = false,
    /** 语音尾号输入页识别到的数字键盘坐标缓存（按键字符 -> 窗口坐标）。 */
    var numericKeypadCache: Map<Char, Rect> = emptyMap(),
    /** 上次识别到需要输入前两位（true）还是后两位（false）。 */
    var numericKeypadFront: Boolean? = null,
    // 二次确认是不是行程真的结束了；开始新的听单，开启其他窗口开始听单；
    var pendingEndType: Int = OrderTypes.TYPE_NONE,
    var pendingEndAt: Long = 0L,
    var lastTipAt: Long = 0L,
    var isDriverApp: Boolean = false,
    var rioHashChangeValue: Float = 0.01F,
    /** 上一次没有识别到 type（type=-1）时的 roiHash；对应参考实现的 lastOcrErrorResultRioHash。 */
    var lastOcrErrorRioHash: Float = -1f,
    /** 是否已经针对 [lastOcrErrorRioHash] 用放大后的截图重试过；对应 adjustBottomCaptureTopStatus。 */
    var ocrErrorExpanded: Boolean = false,
    /** 窗口尺寸 / 布局版本；变化后需要丢弃旧尺寸下的识别结果并重新识别。 */
    var layoutGeneration: Int = 0,
    /** 最近一次用户点击的坐标和时间，用于延迟判断是否跳转到电话页面。 */
    var dialLearnTouchX: Float = -1f,
    var dialLearnTouchY: Float = -1f,
    var dialLearnTouchAt: Long = 0L,
    /** 语音“打乘客电话”请求序号，防止旧检查覆盖新请求。 */
    var dialCallRequestAt: Long = 0L,
    /** 已触发手机尾号语音识别的防重时间，避免同一页面连续触发 ASR。 */
    var phoneTailListeningAt: Long = 0L,
    /** 当前窗口宽高比键；变化时清除该宽高比下持久化的按钮坐标。 */
    var coordinateRatioKey: String = "",
    /** 底部 OCR 返回 type=-1 后触发整页巡检的去重 hash / 时间。 */
    var lastTripPageStateHash: Float = -1f,
    var lastTripPageStateAt: Long = 0L,
    /** 结束订单页面识别时间；期间“结束行程”指令可直接点击继续听单按钮。 */
    var endPageDetectedAt: Long = 0L,
    var endPageResumeRect: Rect = Rect(),
) : BaseBean() {
    init {
        isDriverApp = OrderTypes.isDriverApp(packageName)
        rioHashChangeValue = if (packageName == OrderTypes.PACKAGE_UCAR) {
            0.003f
        } else {
            0.01f
        }
    }


    fun reset() {

    }
}
