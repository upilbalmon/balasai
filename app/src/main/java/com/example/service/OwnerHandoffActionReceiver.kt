package com.example.service

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.BalasAiApplication

/**
 * Menerima aksi tombol "Aktifkan lagi" dari notifikasi Serahkan ke owner
 * untuk menghapus jeda balasan otomatis pada pengirim tertentu.
 */
class OwnerHandoffActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_RESUME_SENDER) return
        val senderKey = intent.getStringExtra(EXTRA_SENDER_KEY)?.takeIf { it.isNotBlank() } ?: return
        val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0)

        val container = (context.applicationContext as? BalasAiApplication)?.container
        container?.ownerHandoffManager?.resumeSender(senderKey)
        container?.diagnosticsTracker?.record(
            DiagnosticStage.FGS,
            "Jeda owner diakhiri lewat tombol Aktifkan lagi",
            sender = senderKey.substringAfter('|', "")
        )

        if (notificationId != 0) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            manager?.cancel(notificationId)
        }
    }

    companion object {
        const val ACTION_RESUME_SENDER = "com.example.ACTION_RESUME_OWNER_HANDOFF"
        const val EXTRA_SENDER_KEY = "extra_sender_key"
        const val EXTRA_NOTIFICATION_ID = "extra_notification_id"
    }
}
