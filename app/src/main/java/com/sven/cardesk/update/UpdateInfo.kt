package com.sven.cardesk.update

import com.sven.cardesk.data.BaseBean

/**
 * APP 更新信息。
 *
 * 数据来源：`cardesk/car/getConfigByKey` → `my_car_config.update`。
 *
 * - [versionCode]：服务端最新版本号，大于当前版本时提示更新；
 * - [forceVersionCode]：最低支持版本号，当前版本低于该值时强制更新；
 * - [force]：直接强制更新（可选，通常使用 [forceVersionCode] 控制）。
 */
data class UpdateInfo(
    val versionCode: Long = 0,
    val versionName: String? = null,
    val downloadUrl: String? = null,
    val sha256: String? = null,
    val changelog: String? = null,
    val fileSize: String? = null,
    val forceVersionCode: Long = 0,
    val force: Boolean = false
) : BaseBean()
