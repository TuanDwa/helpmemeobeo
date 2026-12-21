package com.quickscreentrans.app.service

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.quickscreentrans.app.QuickScreenTransApp
import com.quickscreentrans.app.ui.CollapseShadeActivity
import com.quickscreentrans.app.ui.MainActivity
import com.quickscreentrans.app.util.HyperOsPermissionHelper

/**
 * Phím tắt thứ 2 trên Control Center HyperOS: công tắc Bật/Tắt chế độ "Dịch bàn phím tại chỗ".
 * - Mặc định: TẮT (false) để không tự hiện gây che màn hình.
 * - Khi BẬT: tự động đóng Control Center (GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE + CollapseShadeActivity)
 *   để quay thẳng về khung chat đang mở.
 * - Khi TẮT: lập tức ẩn thanh dịch (View.GONE) và bỏ qua mọi sự kiện bàn phím/nhập liệu.
 */
class ChatTranslateTileService : TileService() {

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
                "Hãy cấp đủ quyền Trợ năng & Hiển thị trên ứng dụng khác trước khi bật Dịch bàn phím.",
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

        val app = application as? QuickScreenTransApp ?: return
        val nextState = !app.settingsRepository.isChatTranslateEnabledSync()

        // Đồng bộ SharedPreferences + DataStore + UI Tile ngay lập tức (chạy trên appScope để không bị hủy khi đóng Tile)
        app.setChatTranslatorEnabled(nextState)
        applyTileState(enabled = nextState, ready = true)

        if (nextState) {
            // 1. Ép thu gọn Control Center HyperOS bằng Activity trong suốt tự finish() ngay
            collapseWithActivity(CollapseShadeActivity::class.java)

            // 2. Đồng thời gọi GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE và kiểm tra lại ô gõ / bàn phím đang mở
            ScreenCaptureAccessibilityService.requestDismissShadeAndRefreshChat()
        } else {
            ScreenCaptureAccessibilityService.clearChatStateOnDisable()
            app.chatOverlayController.hide()
            Toast.makeText(this, "Đã tắt dịch bàn phím", Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshTileState() {
        val ready = HyperOsPermissionHelper.isAccessibilityEnabled(this) &&
            HyperOsPermissionHelper.isOverlayGranted(this) &&
            ScreenCaptureAccessibilityService.isConnected()
        val app = application as? QuickScreenTransApp
        val enabled = app?.settingsRepository?.isChatTranslateEnabledSync() == true
        applyTileState(enabled = enabled, ready = ready)
    }

    private fun applyTileState(enabled: Boolean, ready: Boolean) {
        val tile = qsTile ?: return
        tile.label = "Dịch bàn phím"
        if (!ready) {
            tile.state = Tile.STATE_INACTIVE
            tile.subtitle = "Cần cấp quyền"
        } else {
            tile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            tile.subtitle = if (enabled) "Đang bật" else "Đang tắt"
        }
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
                targetClass.hashCode() + 17,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        fun requestStateRefresh(context: Context) {
            runCatching {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, ChatTranslateTileService::class.java)
                )
            }
        }
    }
}
