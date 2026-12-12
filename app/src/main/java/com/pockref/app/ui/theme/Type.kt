package com.pockref.app.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.unit.sp

val Typography = Typography().run {
    copy(
        titleLarge = titleLarge.copy(fontSize = 20.sp, lineHeight = 28.sp),
        titleMedium = titleMedium.copy(fontSize = 18.sp, lineHeight = 24.sp),
        titleSmall = titleSmall.copy(fontSize = 15.sp, lineHeight = 22.sp),
        bodySmall = bodySmall.copy(fontSize = 13.sp, lineHeight = 19.sp),
    )
}
