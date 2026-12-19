package com.sven.cardesk.voice

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.sven.cardesk.data.AppInfo

/**
 * 语音“打开导航 / 导航到某某地点”的导航应用选择与跳转 Intent 构建。
 *
 * <p>打开导航优先选择已安装的主流地图 / 导航应用（高德、百度、腾讯、谷歌、搜狗等），
 * 用户说“导航到 XX”时优先复用当前已经打开在窗口里的导航应用，否则选择已安装的
 * 导航应用并在窗口里启动对应的路线规划 / 地点搜索 Intent。</p>
 */
object NavigationCommandSupport {

    /** 常见导航 / 地图应用包名，按优先级从高到低排列。 */
    private val KNOWN_NAVIGATION_PACKAGES = listOf(
        "com.autonavi.minimap",          // 高德地图
        "com.autonavi.amapauto",         // 高德地图车机版
        "com.baidu.BaiduMap",            // 百度地图
        "com.baidu.BaiduMap.auto",       // 百度地图车机版
        "com.tencent.map",               // 腾讯地图
        "com.tencent.map.auto",          // 腾讯地图车机版
        "com.google.android.apps.maps",  // Google 地图
        "com.sogou.map.android"          // 搜狗地图
    )

    private val NAVIGATION_LABEL_KEYWORDS = listOf(
        "导航", "地图", "高德", "百度地图", "腾讯地图", "谷歌地图",
        "google地图", "google maps", "google map", "maps"
    )

    fun isNavigationPackage(packageName: String): Boolean {
        if (packageName.isBlank()) return false
        if (packageName in KNOWN_NAVIGATION_PACKAGES) return true
        return packageName.startsWith("com.autonavi") ||
                packageName.startsWith("com.baidu.BaiduMap") ||
                packageName.startsWith("com.tencent.map") ||
                packageName.startsWith("com.sogou.map")
    }

    fun isNavigationApp(app: AppInfo): Boolean {
        if (isNavigationPackage(app.packageName)) return true
        val label = app.label.trim().lowercase()
        if (label.isBlank()) return false
        return NAVIGATION_LABEL_KEYWORDS.any { label.contains(it) }
    }

    /**
     * 从已安装应用中选择导航应用。
     *
     * @param preferredPackage 当前已打开的导航窗口包名；有值时优先复用该应用。
     */
    fun selectNavigationApp(
        apps: List<AppInfo>,
        preferredPackage: String? = null
    ): AppInfo? {
        val navigationApps = apps.filter { isNavigationApp(it) }
        if (navigationApps.isEmpty()) return null
        if (!preferredPackage.isNullOrBlank()) {
            navigationApps.firstOrNull { it.packageName == preferredPackage }
                ?.let { return it }
        }
        return navigationApps.minWithOrNull(
            compareBy<AppInfo> { priorityOf(it.packageName) }
                .thenByDescending { it.popularity }
                .thenBy { it.label }
        )
    }

    private fun priorityOf(packageName: String): Int {
        val index = KNOWN_NAVIGATION_PACKAGES.indexOf(packageName)
        return if (index >= 0) index else KNOWN_NAVIGATION_PACKAGES.size + 1
    }

    /**
     * 构建在指定导航应用内打开目的地路线 / 搜索的 Intent。
     *
     * <p>优先使用各主流导航应用的官方 URI 协议；若当前应用未声明对应协议，
     * 回退到标准 `geo:0,0?q=目的地`，确保至少能打开导航窗口并定位到目的地。</p>
     */
    fun buildNavigationIntent(
        context: Context,
        packageName: String,
        destination: String
    ): Intent {
        val dest = destination.trim()
        val encoded = Uri.encode(dest)
        val source = Uri.encode(context.packageName)
        val candidates = ArrayList<Uri>()
        when {
            packageName.startsWith("com.autonavi") -> {
                // 高德地图 / 高德车机版路线规划：dname 传目的地名称，由高德解析地点。
                if (packageName == "com.autonavi.amapauto") {
                    candidates += Uri.parse(
                        "amapauto://route/plan/?sourceApplication=$source" +
                                "&dname=$encoded&dev=0&t=0"
                    )
                }
                candidates += Uri.parse(
                    "amapuri://route/plan/?sourceApplication=$source" +
                            "&dname=$encoded&dev=0&t=0"
                )
                candidates += Uri.parse(
                    "androidamap://route/plan/?sourceApplication=$source" +
                            "&dname=$encoded&dev=0&t=0"
                )
                candidates += Uri.parse(
                    "androidamap://poi?sourceApplication=$source&keywords=$encoded&dev=0"
                )
            }

            packageName.startsWith("com.baidu.BaiduMap") -> {
                candidates += Uri.parse(
                    "baidumap://map/direction?destination=$encoded" +
                            "&mode=driving&coord_type=gcj02&src=$source"
                )
                candidates += Uri.parse(
                    "baidumap://map/direction?destination=name:$encoded" +
                            "&mode=driving&coord_type=gcj02&src=$source"
                )
            }

            packageName.startsWith("com.tencent.map") -> {
                candidates += Uri.parse(
                    "qqmap://map/routeplan?type=drive&to=$encoded" +
                            "&referer=$source"
                )
                candidates += Uri.parse(
                    "qqmap://map/search?keyword=$encoded&referer=$source"
                )
            }

            packageName == "com.google.android.apps.maps" -> {
                candidates += Uri.parse("google.navigation:q=$encoded")
            }
        }
        // 通用兜底：Android 标准 geo 查询协议，主流地图应用均可打开目的地。
        candidates += Uri.parse("geo:0,0?q=$encoded")

        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        for (uri in candidates) {
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage(packageName)
                addFlags(flags)
            }
            val resolved = runCatching {
                context.packageManager.resolveActivity(intent, 0)
            }.getOrNull()
            if (resolved != null) return intent
        }
        return Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$encoded")).apply {
            setPackage(packageName)
            addFlags(flags)
        }
    }
}
