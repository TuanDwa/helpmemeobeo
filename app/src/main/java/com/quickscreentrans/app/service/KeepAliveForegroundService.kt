package com.quickscreentrans.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.quickscreentrans.app.R
import com.quickscreentrans.app.ui.MainActivity

/**
 * Foreground Service gọn nhẹ (specialUse chuẩn Android 14+ / HyperOS)
 * giúp giảm thiểu việc HyperOS tự thu hồi tiến trình QuickScreenTrans khi chạy nền.
 */
class KeepAliveForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        promoteToForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        promoteToForeground()
        return START_STICKY
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.deleteNotificationChannel(LEGACY_CHANNEL_ID) }
        val existing = nm.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "SestoTrans - Dịch vụ nền",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Giữ SestoTrans sẵn sàng trên thanh điều khiển HyperOS"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(channel)
    }

    private fun promoteToForeground() {
        runCatching {
            val openAppIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val pendingIntent = PendingIntent.getActivity(
                this,
                0,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_translate_tile)
                .setContentTitle("SestoTrans đang sẵn sàng")
                .setContentText("Bấm Dịch màn hình, Dịch bàn phím hoặc Khoanh AI trên Control Center.")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pendingIntent)
                .build()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }
        }.onFailure { err ->
            Log.e(TAG, "Không thể bật foreground notification", err)
        }
    }

    companion object {
        private const val TAG = "KeepAliveFGS"
        private const val LEGACY_CHANNEL_ID = "qst_keep_alive"
        private const val CHANNEL_ID = "sestotrans_keep_alive"
        private const val NOTIF_ID = 1001

        fun start(context: Context) {
            runCatching {
                val intent = Intent(context, KeepAliveForegroundService::class.java)
                context.startForegroundService(intent)
            }.onFailure { err ->
                Log.e(TAG, "Không thể khởi chạy KeepAliveForegroundService", err)
            }
        }

        fun stop(context: Context) {
            runCatching {
                val intent = Intent(context, KeepAliveForegroundService::class.java)
                context.stopService(intent)
            }.onFailure { err ->
                Log.e(TAG, "Không thể dừng KeepAliveForegroundService", err)
            }
        }
    }
}
