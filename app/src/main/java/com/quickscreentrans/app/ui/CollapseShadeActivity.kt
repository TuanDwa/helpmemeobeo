package com.quickscreentrans.app.ui

import android.app.Activity
import android.os.Build
import android.os.Bundle

/**
 * Activity trong suốt tự đóng ngay lập tức để ép Xiaomi HyperOS thu gọn Control Center
 * khi người dùng bấm Quick Settings Tile, trả focus thẳng về ứng dụng đang mở bên dưới.
 */
class CollapseShadeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
        finish()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
