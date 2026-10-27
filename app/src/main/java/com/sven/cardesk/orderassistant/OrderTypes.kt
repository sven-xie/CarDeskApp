package com.sven.cardesk.orderassistant

import android.graphics.Bitmap
import android.graphics.Rect
import com.sven.cardesk.BuildConfig
import java.nio.ByteBuffer

/**
 * Shared model for the ride-hailing order assistant.
 *
 * The state values intentionally match MyCar/CarPhoneExtention so the behaviour of the
 * original assistant can be reproduced one-to-one.
 */
object OrderTypes {

    const val TYPE_NONE = -1
    const val TYPE_PHONE_NUMBER = 1
    const val TYPE_ARRIVE_END = 2
    const val TYPE_START_NEW_ORDER = 3
    const val TYPE_LISTENING = 4
    const val TYPE_NEED_START_LISTEN = 5
    const val TYPE_CHECK_AGAIN = 6

    const val FROM_BOTTOM = 0
    const val FROM_WHOLE_PAGE = 1
    const val FROM_PHONE_NUMBER = 3
    const val FROM_CHECK_AGAIN = 4
    const val FROM_BOTTOM_FOR_RIO_HASH = 5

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

    /** Mirrors the package detection used by CarPhoneExtention. */
    fun isDriverApp(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        if (BuildConfig.DEBUG) {
            return true
        }
        if (packageName == "com.xiaolachuxing.driver") return false
        if (driverPackages.contains(packageName)) return true
        return packageName.contains("driver", ignoreCase = true)
    }

    fun isCaptureBottom(fromType: Int): Boolean = fromType % 10 == FROM_BOTTOM

    fun isCaptureBottomRioHash(fromType: Int): Boolean =
        fromType % 10 == FROM_BOTTOM_FOR_RIO_HASH

    fun typeTitle(type: Int): String = when (type) {
        TYPE_PHONE_NUMBER -> "请输入手机尾号"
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
)

data class OrderTextGroup(
    val text: String,
    val lines: List<OrderTextLine>
)

data class OrderClassification(
    val type: Int,
    val text: String,
    val rect: Rect,
    val fromType: Int,
    val tip: String = ""
)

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
    fun orderCaptureOcrFrame(fullPage: Boolean): OcrFrame?
}

/**
 * A captured OCR frame backed by the renderer's reusable RGBA [ByteBuffer].
 *
 * [bitmap] is materialised lazily on first access so frames that are discarded early
 * (black page, no OCR needed) never allocate a Bitmap. The buffer is owned and reused by the
 * GL renderer and stays valid only while the next capture is blocked; callers must consume it
 * before requesting another frame.
 */
class OcrFrame(
    val pixels: ByteBuffer,
    val width: Int,
    val height: Int,
    val hash: OrderOcrHelper.RoiHashResult,
    val roiLeft: Float,
    val roiTop: Float,
    val roiRight: Float,
    val roiBottom: Float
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
)

data class OrderWindowState(
    val packageName: String,
    var type: Int = OrderTypes.TYPE_NONE,
    var fromType: Int = OrderTypes.FROM_BOTTOM,
    var mainText: String = "",
    var mainRect: Rect = Rect(),
    var captureAt: Long = 0L,
    var lastScanAt: Long = 0L,
    var lastOcrAt: Long = 0L,
    var lastExpectationOcrAt: Long = 0L,
    var lastRoiHash: Float = -1f,
    var firstBottomStatusChangeTime: Long = 0L,
    var detectRunnable: Runnable? = null,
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
    var ocrPending: Boolean = false,
    var roiRefreshCount: Int = 0,
    var roiRefreshRunnable: Runnable? = null,
    var lastTypeChangeAt: Long = 0L,
    var rioHashCache: MutableMap<Int, MutableList<RioHashEntry>> = HashMap(),
    var lastAutoClickAt: Long = 0L,
    var lastAutoClickKey: String = "",
    var expectType: Int = OrderTypes.TYPE_NONE,
    var expectAt: Long = 0L,
    var expectClicked: Boolean = false,
    var fullPageRequested: Boolean = false,
    var scanRequestedAt: Long = 0L,
    var phonePromptAt: Long = 0L,
    var welcomePending: Boolean = false,
    var pendingEndType: Int = OrderTypes.TYPE_NONE,
    var pendingEndAt: Long = 0L,
    var lastTipAt: Long = 0L
)
