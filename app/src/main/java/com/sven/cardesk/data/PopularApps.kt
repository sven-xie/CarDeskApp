package com.sven.cardesk.data

object PopularApps {

    private val packageRanks = mapOf(
        "com.tencent.mm" to 100,
        "com.tencent.mobileqq" to 98,
        "com.eg.android.AlipayGphone" to 96,
        "com.taobao.taobao" to 94,
        "com.jingdong.app.mall" to 92,
        "com.autonavi.minimap" to 90,
        "com.baidu.BaiduMap" to 89,
        "com.ss.android.ugc.aweme" to 88,
        "com.smile.gifmaker" to 87,
        "com.qiyi.video" to 86,
        "com.tencent.qqlive" to 85,
        "com.youku.phone" to 84,
        "tv.danmaku.bili" to 83,
        "com.netease.cloudmusic" to 82,
        "com.tencent.qqmusic" to 81,
        "com.kugou.android" to 80,
        "com.ximalaya.ting.android" to 79,
        "com.sina.weibo" to 78,
        "com.xingin.xhs" to 77,
        "com.sankuai.meituan" to 76,
        "com.dianping.v1" to 75,
        "com.ctrip.ctrip" to 74,
        "com.tencent.wework" to 73,
        "com.alibaba.android.rimet" to 72,
        "com.ss.android.lark" to 71,
        "com.zhihu.android" to 70,
        "com.baidu.searchbox" to 69,
        "com.UCMobile" to 68,
        "com.tencent.mtt" to 67,
        "com.tencent.karaoke" to 66,
        "com.baidu.carlife" to 65,
        "com.google.android.projection.gearhead" to 64
    )

    private val labelRanks = mapOf(
        "微信" to 100,
        "QQ" to 98,
        "支付宝" to 96,
        "淘宝" to 94,
        "京东" to 92,
        "高德" to 90,
        "百度地图" to 89,
        "抖音" to 88,
        "快手" to 87,
        "爱奇艺" to 86,
        "腾讯视频" to 85,
        "优酷" to 84,
        "哔哩哔哩" to 83,
        "B站" to 83,
        "网易云音乐" to 82,
        "QQ音乐" to 81,
        "酷狗" to 80,
        "喜马拉雅" to 79,
        "微博" to 78,
        "小红书" to 77,
        "美团" to 76,
        "大众点评" to 75,
        "携程" to 74,
        "企业微信" to 73,
        "钉钉" to 72,
        "飞书" to 71,
        "知乎" to 70,
        "百度" to 69,
        "UC浏览器" to 68,
        "QQ浏览器" to 67,
        "全民K歌" to 66,
        "CarLife" to 65,
        "Android Auto" to 64
    )

    fun rankFor(packageName: String, label: String): Int {
        val packageRank = packageRanks[packageName] ?: 0
        val labelRank = labelRanks.entries
            .filter { label.contains(it.key, ignoreCase = true) }
            .maxWithOrNull(
                compareBy<Map.Entry<String, Int>> { it.key.length }
                    .thenBy { it.value }
            )
            ?.value ?: 0
        return maxOf(packageRank, labelRank)
    }
}
