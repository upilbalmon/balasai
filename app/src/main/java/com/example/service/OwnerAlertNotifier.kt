package com.example.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.model.AiProvider

/**
 * Mengirim notifikasi peringatan ke pemilik HP pada channel khusus saat key utama
 * gagal lalu beralih ke key cadangan, atau saat seluruh percobaan balasan AI gagal.
 */
object OwnerAlertNotifier {

    const val CHANNEL_ID = "balasai_owner_alerts"
    private const val CHANNEL_NAME = "Peringatan BalasAI"
    private const val CHANNEL_DESC = "Pemberitahuan saat API key AI bermasalah, beralih ke key cadangan, atau gagal membalas."
    private const val NOTIF_ID_FAILOVER = 4201
    private const val NOTIF_ID_ALL_FAILED = 4202

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = CHANNEL_DESC
            }
            manager.createNotificationChannel(channel)
        }
    }

    fun notifyBackupUsed(
        context: Context,
        senderName: String,
        primaryProvider: AiProvider,
        backupProvider: AiProvider,
        isKeyOrQuotaIssue: Boolean
    ) {
        val title = if (isKeyOrQuotaIssue) {
            "Cek API key / kuota AI"
        } else {
            "BalasAI beralih ke key cadangan"
        }
        val text = "Key utama (${primaryProvider.shortName}) gagal, balasan ke $senderName dikirim lewat cadangan (${backupProvider.shortName})."
        post(context, NOTIF_ID_FAILOVER, title, text)
    }

    fun notifyAllFailed(
        context: Context,
        senderName: String,
        errorSummary: String,
        isKeyOrQuotaIssue: Boolean
    ) {
        val safeSummary = ReplyFailoverExecutor.sanitizeErrorSummary(errorSummary)
        val title = if (isKeyOrQuotaIssue) {
            "Cek API key / kuota AI"
        } else {
            "BalasAI gagal membalas $senderName"
        }
        val text = "BalasAI gagal membalas $senderName: $safeSummary"
        post(context, NOTIF_ID_ALL_FAILED, title, text)
    }

    fun notifyOwnerHandoff(
        context: Context,
        senderKey: String,
        senderName: String,
        incomingMessage: String,
        pauseMinutes: Int
    ) {
        ensureChannel(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        val notifId = 4300 + (senderKey.hashCode() and 0x0FFF)
        val previewMsg = incomingMessage.replace(Regex("[\\r\\n]+"), " ").trim().take(240)
        val title = "Serahkan ke owner: $senderName"
        val body = "$previewMsg\n(Bot dijeda $pauseMinutes menit untuk pengirim ini)"

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            notifId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val resumeIntent = Intent(context, OwnerHandoffActionReceiver::class.java).apply {
            action = OwnerHandoffActionReceiver.ACTION_RESUME_SENDER
            putExtra(OwnerHandoffActionReceiver.EXTRA_SENDER_KEY, senderKey)
            putExtra(OwnerHandoffActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
        }
        val resumePendingIntent = PendingIntent.getBroadcast(
            context,
            notifId,
            resumeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_balasai)
            .setContentTitle(title)
            .setContentText(previewMsg)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(contentPendingIntent)
            .addAction(0, "Aktifkan lagi", resumePendingIntent)
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(notifId, notification)
        }
    }

    private fun post(
        context: Context,
        notificationId: Int,
        title: String,
        text: String
    ) {
        ensureChannel(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_balasai)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
        }
    }
}
