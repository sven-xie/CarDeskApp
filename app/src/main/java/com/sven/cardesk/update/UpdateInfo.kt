package com.sven.cardesk.update

import com.sven.cardesk.data.BaseBean

/**
 * APP 更新信息。
 *
 * 数据来源：`cardesk/car/getConfigByKey` → `my_car_config.update`。
 *
 * - [versionCode]：服务端最新版本号，大于当前版本时提示更新；
 * - [forceVersionCode]：最低支持版本号，当前版本低于该值时强制更新；
 * - [beta]：是否为内测版本（数据来自 update.bateVersionCode 等 bate 字段）。
 */
data class UpdateInfo(
    val versionCode: Long = 0,
    val downloadUrl: String? = null,
    val changelog: String? = null,
    val fileSize: String? = null,
    val forceVersionCode: Long = 0,
    val beta: Boolean = false,
) : BaseBean()
