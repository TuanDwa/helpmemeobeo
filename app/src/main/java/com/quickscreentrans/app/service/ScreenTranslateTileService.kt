package com.quickscreentrans.app.service

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.quickscreentrans.app.ui.MainActivity
import com.quickscreentrans.app.util.HyperOsPermissionHelper

/**
 * Phím tắt "Dịch nhanh" trên thanh điều khiển (Control Center) của Xiaomi HyperOS.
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
            openMainActivityAndCollapse()
            return
        }

        val triggered = ScreenCaptureAccessibilityService.requestCaptureAndTranslate()
        if (!triggered) {
            Toast.makeText(
                this,
                "Dịch vụ Trợ năng chưa sẵn sàng (HyperOS có thể vừa tắt nền). Mở lại app để kiểm tra.",
                Toast.LENGTH_LONG
            ).show()
            openMainActivityAndCollapse()
            return
        }

        // Trên Android 11 (API 30) chưa có GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE,
        // nhắc nhẹ nếu cần mở lại Control Center bằng tay.
        refreshTileState()
    }

    private fun refreshTileState() {
        val tile = qsTile ?: return
        val ready = HyperOsPermissionHelper.isAccessibilityEnabled(this) &&
            HyperOsPermissionHelper.isOverlayGranted(this) &&
            ScreenCaptureAccessibilityService.isConnected()

        tile.state = if (ready) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Dịch nhanh"
        tile.subtitle = if (ready) "Sẵn sàng" else "Cần cấp quyền"
        tile.updateTile()
    }

    private fun openMainActivityAndCollapse() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                0,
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
