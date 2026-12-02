package com.codetech.binaryoptionstradingsignalapp.abstraction.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.codetech.binaryoptionstradingsignalapp.presentation.MainActivity
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.TradingTimeframe

/**
 * Keeps the user-started market monitor process in foreground while the app
 * is backgrounded. The trading logic remains in the existing ViewModel and
 * repository; this service does not place orders or generate signals itself.
 */
class MonitoringForegroundService : Service() {

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Must be called immediately after a foreground-service start request.
        val timeframe = runCatching {
            TradingTimeframe.valueOf(intent?.getStringExtra(EXTRA_TIMEFRAME) ?: TradingTimeframe.M5.name)
        }.getOrDefault(TradingTimeframe.M5)
        startForeground(NOTIFICATION_ID, buildNotification(timeframe))
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(timeframe: TradingTimeframe): Notification {
        val openApp = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openApp,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("DEMEX — monitoramento ativo")
            .setContentText("Análise ${timeframe.label} em execução • sinais enviados ao Telegram")
            .setContentIntent(pendingIntent)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Monitoramento DEMEX",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Notificação contínua enquanto o monitoramento estiver ligado."
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val CHANNEL_ID = "demex_monitoring"
        private const val NOTIFICATION_ID = 2401
        private const val EXTRA_TIMEFRAME = "demex_timeframe"
        fun start(context: Context, timeframe: TradingTimeframe) {
            val intent = Intent(context, MonitoringForegroundService::class.java)
                .putExtra(EXTRA_TIMEFRAME, timeframe.name)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, MonitoringForegroundService::class.java))
        }
    }
}
