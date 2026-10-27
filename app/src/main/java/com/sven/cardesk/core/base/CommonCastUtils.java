package com.sven.cardesk.core.base;


import com.sven.cardesk.BuildConfig;

public class CommonCastUtils {
    public static String curMainWindowAppPackageName = "";

    public static int getBitRate(int maxVideoSize) {
        if (maxVideoSize >= 720) {
            return 7 * 1024 * 1024;
        } else if (maxVideoSize >= 640) {
            return 6 * 1024 * 1024;
        } else if (maxVideoSize >= 560) {
            return 5 * 1024 * 1024;
        } else if (maxVideoSize >= 480) {
            return 4 * 1024 * 1024;
        } else if (maxVideoSize >= 400) {
            return 3 * 1024 * 1024;
        } else if (maxVideoSize >= 352) {
            return 2 * 1024 * 1024;
        }
        return 2 * 1024 * 1024;
    }


    /**
     * 判断包名是否为主流地图应用（手机版 + 车机版）
     */
    public static boolean isMapApp(String packageName) {
        if (packageName == null) {
            return false;
        }
        switch (packageName) {
            case "com.autonavi.minimap":       // 高德地图
            case "com.baidu.BaiduMap":         // 百度地图
            case "com.tencent.map":            // 腾讯地图
            case "com.google.android.apps.maps": // 谷歌地图
            case "com.sogou.map.android":      // 搜狗地图
            case "com.autonavi.amapauto":      // 高德车机版
            case "com.baidu.BaiduMap.auto":    // 百度车机版
            case "com.tencent.map.auto":       // 腾讯车机版
                return true;
            default:
                return false;
        }
    }

    public static boolean isShortVideoApp(String packageName) {
        if (packageName == null) {
            return false;
        }
        switch (packageName) {
            // 抖音系列
            case "com.ss.android.ugc.aweme":          // 抖音
            case "com.ss.android.ugc.aweme.lite":     // 抖音极速版
            case "com.ss.android.ugc.live":           // 抖音火山版
            case "com.ss.android.ugc.live.lite":      // 火山极速版
            case "com.ss.android.article.video":      // 西瓜视频
            case "com.ss.android.article.video.lite": // 西瓜极速版

                // 快手系列
            case "com.smile.gifmaker":                // 快手
            case "com.kuaishou.nebula":               // 快手极速版
            case "com.kuaishou.athena":               // 快手概念版

                // 腾讯系列
            case "com.tencent.weishi":                // 微视
            case "com.tencent.weishi.lite":           // 微视极速版

//                // 百度系列
//            case "com.baidu.haokan":                  // 好看视频
//            case "com.baidu.haokan.lite":             // 好看极速版
//            case "com.baidu.minivideo":              // 全民小视频
//
//                // 其他短视频/含短视频内容
//            case "com.xingin.xhs":                   // 小红书
//            case "tv.danmaku.bili":                 // B站
//            case "com.yixia.videoeditor":           // 秒拍
//            case "com.meitu.meipaimv":              // 美拍
//            case "com.bobo.video":                  // 波波视频

                return true;
            default:
                return false;
        }
    }


    public static boolean isDiverApp(String packageName) {
        if (packageName == null || packageName.trim().isEmpty()) {
            return false;
        }

        if (BuildConfig.DEBUG) {
            return true;
        }

        if (packageName.equals("com.xiaolachuxing.driver")) {
            // 小拉出行
            return false;
        }
        switch (packageName) {
            // ------------------------准确确认---------------------------------------------------
            // 滴滴车主
            case "com.sdu.didi.gsui":
                // 滴滴出行司机端（新版）
            case "com.didi.driver":
                // 滴滴出行
            case "com.sdu.didi.psnger":
                // 阳光出行
            case "com.jryg.driver":
                // 喜行约车
            case "www.feidechuxingdriver.com":
            case "com.xixingjisuban.driver":
                // 东潮出行
            case "com.dongchaochuxingsiji.com":
                // 优e出行
            case "com.driver.youechuxing":
            case "com.youejisuban.driver":
                // 鞍马出行
            case "com.anma.chuxing.driver":
            case "com.amcx.driver":
            case "com.anmajisuban.driver":
                // 妥妥E行
            case "com.tuotuo.driver":
                // 首汽约车
            case "com.ichinait.gbdriver":
                // 花小猪
            case "com.huaxiaozhu.driver":

                // ------------------------包名已确认---------------------------------------------------

                // 享道出行司机
            case "com.saicmobility.driver":
                // 365约车
            case "cn.bus365.wyc.drivergd":
            case "com.slwjisuban.driver":
                // 风韵出行
            case "com.fengyuncx.yydriver":
            case "com.fengyunjisuban.driver":
                // 斑马快跑
            case "cn.app.bm.driver.geo":
            case "com.honghusaas.yiqi.driver":
                // 及时用车
            case "com.jsyc.driver":
            case "com.jishijisuban.driver":
                // K9用车
            case "com.k9.yueyue.driver":
                // 好的出租联盟
            case "com.gdhaode.taxi.driver":
                // 优e出租司机
            case "com.youecz.driver":
                // 聚的出租
            case "com.xinchuzu.driver":
                // 嘀嗒出租司机
            case "com.didapinche.taxidriver":
                // 添猫司机
            case "com.tmsj.driver.android.driver":
                // 小巷约车
            case "com.xiaoxiangyuechesijiduanck.driver":
                // 方舟行
            case "com.honghusaas.fangzhouxing.driver":
                // 呼我出行
            case "cn.heycars.travel.driver.huwo":
                // T3司机
            case "com.t3go.driver":
                // 迪尔出行
            case "com.zhixiangdier.driver":
                // 犇犇约车
            case "com.yaxon.passenger.gansu":
                // 365约车
            case "cn.wyc.phone":
                // 如祺车主
            case "com.ruqi.driver":
            case "com.ruqi.travel":
                // 曹操司机
            case "cn.caocaokeji.dcdriver":
                // 神州专车司机
            case "com.szzc.ucar.ptdriver":
                // 哈喽优行司机端
            case "com.easymin.daijia.gddriver.halouV6":
                // 万顺叫车司机端
            case "com.wsecar.wsjcsj":

                // ---------------------------------------------------------------------------
                // 悦行出行
            case "com.yuexing.driver.android":
                // 聚优出租
            case "com.juyou.chuzu.driver":
                // 快客出行
            case "com.kuaike.chuxing.driver":
                // 优e司机聚合版
            case "com.创威科技.ue.driver":
                // 星徽出行
            case "com.xinghui.driver":
                // 飞豹出行
            case "com.feibao.driver":
                // 腾飞出行
            case "com.tengfei.driver":
                return true;
            default:
                return false;
        }
    }


    public static boolean isNotDiverApp(String packageName) {

        if (packageName == null) {
            return false;
        }

        if (isShortVideoApp(packageName)) {
            return true;
        }

        if (isMapApp(packageName)) {
            return true;
        }

        switch (packageName) {
            // ==================== 社交与通讯 ====================
            case "com.tencent.mm":                       // 微信
            case "com.tencent.mobileqq":                 // QQ
            case "com.tencent.tim":                      // TIM
            case "com.tencent.qqmail":                   // QQ邮箱
            case "com.immomo.momo":                      // 陌陌
            case "com.tanTan":                           // 探探
            case "com.sina.weibo":                       // 微博
            case "com.zhihu.android":                    // 知乎

                // ==================== 购物与电商 ====================
            case "com.taobao.taobao":                    // 淘宝
            case "com.tmall.wireless":                   // 天猫
            case "com.jingdong.app.mall":                // 京东
            case "com.taobao.idlefish":                  // 闲鱼
            case "com.suning.mobile.ebuy":               // 苏宁易购
            case "com.vipshop.iphone":                   // 唯品会
            case "com.meituan.meituan":                  // 美团
            case "com.dianping.v1":                      // 大众点评
            case "com.eg.android.AlipayGphone":          // 支付宝（含支付+生活服务）
            case "com.xunmeng.pinduoduo":                // 拼多多

                // ==================== 支付与金融 ====================
            case "com.alipay.android.phone.wealth":      // 蚂蚁财富
            case "cmb.pb":                               // 招商银行
            case "com.chinamworld.main":                 // 中国银行
            case "com.icbc":                             // 工商银行
            case "com.agricultural.bank":                // 农业银行
            case "com.unionpay":                         // 云闪付

                // ==================== 出行与地图 ====================
            case "com.autonavi.minimap":                 // 高德地图
            case "com.baidu.BaiduMap":                   // 百度地图
            case "com.tencent.map":                      // 腾讯地图

                // ==================== 音乐与音频 ====================
            case "com.tencent.qqmusic":                  // QQ音乐
            case "com.kugou.android":                    // 酷狗音乐
            case "com.netease.cloudmusic":               // 网易云音乐
            case "com.ximalaya.ting.android":            // 喜马拉雅
            case "com.lizhi.fm":                         // 荔枝FM
            case "com.qingting.fm":                      // 蜻蜓FM

                // ==================== 视频与影视 ====================
            case "com.youku.phone":                      // 优酷视频
            case "com.qiyi.video":                       // 爱奇艺
            case "com.letv.android.letv":                // 乐视视频
            case "com.sohu.sohuvideo":                   // 搜狐视频
            case "com.hunantv.imgo.activity":            // 芒果TV
            case "com.cctv.yangshipin.app.androidp":     // 央视频
            case "com.pplive.android":                   // PPTV
            case "cn.cntv":                              // 央视影音
            case "com.baidu.haokan":                  // 好看视频
            case "com.baidu.haokan.lite":             // 好看极速版
            case "com.baidu.minivideo":              // 全民小视频

            case "com.xingin.xhs":                   // 小红书
            case "tv.danmaku.bili":                 // B站
            case "com.yixia.videoeditor":           // 秒拍
            case "com.meitu.meipaimv":              // 美拍
            case "com.bobo.video":                  // 波波视频

                // ==================== 新闻与阅读 ====================
            case "com.tencent.news":                     // 腾讯新闻
            case "com.netease.newsreader.activity":      // 网易新闻
            case "com.sohu.newsclient":                  // 搜狐新闻
            case "com.xinhuaxinwen":                     // 新华社
            case "com.qiushibaike.activity":             // 糗事百科
            case "com.yingwang.douban":                  // 豆瓣
            case "com.duokan.reader":                    // 多看阅读
            case "com.chaozh.iReaderFree":               // 掌阅

                // ==================== 生活与工具 ====================
            case "com.cleanmaster.mguard":               // 清理大师（猎豹清理）
            case "com.qihoo.cleandroid":                 // 360清理大师
            case "com.ucmobile":                         // UC浏览器
            case "com.tencent.mtt":                      // QQ浏览器
            case "com.baidu.searchbox":                  // 百度APP
            case "com.oneplus.gallery":                  // 一加相册
            case "com.oneplus.camera":                   // 一加相机
            case "com.android.chrome":                   // Chrome浏览器
            case "org.mozilla.firefox":                  // Firefox浏览器
            case "com.iflytek.inputmethod":              // 讯飞输入法
            case "com.sohu.inputmethod.sogou":           // 搜狗输入法

                // ==================== 办公与效率 ====================
            case "com.tencent.wework":                   // 企业微信
            case "com.alibaba.android.rimet":            // 钉钉
            case "com.tencent.wemeet.app":               // 腾讯会议
            case "com.ss.android.lark":                  // 飞书
            case "com.microsoft.office.outlook":         // Outlook
            case "com.microsoft.office.word":            // Word
            case "com.microsoft.office.excel":           // Excel
            case "com.microsoft.office.powerpoint":      // PowerPoint
            case "com.kingsoft.wps":                     // WPS Office

                // ==================== 学习与教育 ====================
            case "com.duolingo":                         // 多邻国
            case "com.netease.edu.oc":                   // 网易公开课
            case "com.xueqiu.android":                   // 雪球（投资学习）
            case "com.zhan.zhuan":                       // 扇贝单词
            case "com.zhihuishu":                        // 智慧树
            case "com.iflytek.teacher":                  // 讯飞教师

                // ==================== 医疗与健康 ====================
            case "com.tencent.health":                   // 腾讯健康
            case "cn.guahao":                            // 挂号网
            case "com.alibaba.alihealth":                // 阿里健康
            case "cn.wenyi.health":                      // 微医

                // ==================== 直播与娱乐 ====================
            case "com.duowan.kiwi":                      // 虎牙直播
            case "com.tencent.tv.qie":                   // 企鹅电竞
            case "cn.douyu":                             // 斗鱼直播

                // ==================== 健身与运动 ====================
            case "com.codoon.gps":                       // 咕咚
            case "com.miui.weather2":                    // 小米天气（示例）
            case "com.huawei.health":                    // 华为运动健康

                // ==================== 输入法/系统增强等（仅作常用补充） ====================
            case "com.touchtype.swiftkey":               // SwiftKey
            case "com.google.android.inputmethod.latin": // Gboard

                // 返回 true 表示命中常用APP
                return true;
            default:
                return false;
        }
    }
}
