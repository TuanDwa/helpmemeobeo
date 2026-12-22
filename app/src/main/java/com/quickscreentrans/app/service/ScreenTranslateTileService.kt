package com.quickscreentrans.app.service

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.quickscreentrans.app.ui.CollapseShadeActivity
import com.quickscreentrans.app.ui.MainActivity
import com.quickscreentrans.app.util.HyperOsPermissionHelper

/**
 * Phím tắt "Dịch nhanh" trên thanh điều khiển (Control Center) của Xiaomi HyperOS.
 * Kết hợp startActivityAndCollapse(CollapseShadeActivity) và GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE
 * để ép HyperOS đóng hẳn Control Center trước khi chờ 1000ms rồi chụp màn hình.
 */
class ScreenTranslateTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTileState()
    }

    override fun onClick() {
        super.onClick()
        val hasAccessibility = HyperOsPermissionHelper.isAccessibilityEnabled(this)
        val hasOverlay = HyperOsPermissionHelper.isOverlayGranted(this)

        if (!hasAccessibility || !hasOverlay) {
            Toast.makeText(
                this,
                "Hãy cấp đủ quyền Trợ năng & Hiển thị trên ứng dụng khác trước khi dùng.",
                Toast.LENGTH_SHORT
            ).show()
            collapseWithActivity(MainActivity::class.java)
            return
        }

        if (!ScreenCaptureAccessibilityService.isConnected()) {
            Toast.makeText(
                this,
                "Dịch vụ Trợ năng chưa sẵn sàng (HyperOS có thể vừa tắt nền). Mở lại app để kiểm tra.",
                Toast.LENGTH_LONG
            ).show()
            collapseWithActivity(MainActivity::class.java)
            return
        }

        // 1. Ép thu gọn Control Center của HyperOS bằng Activity trong suốt tự finish() ngay
        collapseWithActivity(CollapseShadeActivity::class.java)

        // 2. Đồng thời gọi GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE + chờ đúng 1000ms rồi chụp
        ScreenCaptureAccessibilityService.requestCaptureAndTranslate()
        refreshTileState()
    }

    private fun refreshTileState() {
        val tile = qsTile ?: return
        val ready = HyperOsPermissionHelper.isAccessibilityEnabled(this) &&
            HyperOsPermissionHelper.isOverlayGranted(this) &&
            ScreenCaptureAccessibilityService.isConnected()

        tile.state = if (ready) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Dịch màn hình"
        tile.subtitle = if (ready) "Sẵn sàng" else "Cần cấp quyền"
        tile.updateTile()
    }

    private fun collapseWithActivity(targetClass: Class<*>) {
        val intent = Intent(this, targetClass).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                targetClass.hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
