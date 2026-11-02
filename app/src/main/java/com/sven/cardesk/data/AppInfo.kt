package com.sven.cardesk.data

import android.graphics.drawable.Drawable

data class AppInfo(
    val packageName: String,
    val label: String,
    val icon: Drawable,
    val isSystem: Boolean = false,
    val popularity: Int = 0
) : BaseBean()
