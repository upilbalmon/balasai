package com.example.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import com.example.BalasAiApplication

/**
 * Membangunkan HP saat jeda antrean habis. delay() pada coroutine tidak berjalan
 * selama CPU tidur, sehingga tanpa alarm ini balasan menunggu sampai HP aktif.
 */
class ReplyAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val container = (context.applicationContext as? BalasAiApplication)?.container ?: return
        // Beri waktu coroutine pengirim mengambil wake lock-nya sendiri.
        (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BalasAI::AlarmWakeLock")
            .acquire(HANDOFF_WAKE_LOCK_MS)
        container.diagnosticsTracker.record(DiagnosticStage.FGS, "ALARM bunyi")
        container.replyQueueScheduler.dispatchDue()
    }

    companion object {
        private const val HANDOFF_WAKE_LOCK_MS = 10_000L

        fun schedule(context: Context, senderKey: String, triggerAtMs: Long) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val intent = Intent(context, ReplyAlarmReceiver::class.java)
                .setData(Uri.parse("balasai://queue/" + Uri.encode(senderKey)))
            val pendingIntent = PendingIntent.getBroadcast(
                context, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val exactAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                alarmManager.canScheduleExactAlarms()
            val result = runCatching {
                if (exactAllowed) {
                    alarmManager.setAlarmClock(
                        AlarmManager.AlarmClockInfo(triggerAtMs, null),
                        pendingIntent
                    )
                } else {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent)
                }
            }
            val delaySec = (triggerAtMs - System.currentTimeMillis()) / 1000L
            val hasil = result.fold(
                onSuccess = { "OK" },
                onFailure = { "${it.javaClass.simpleName}: ${it.message}" }
            )
            (context.applicationContext as? BalasAiApplication)?.container?.diagnosticsTracker?.record(
                DiagnosticStage.FGS,
                "ALARM pasang exact=$exactAllowed jeda=$delaySec hasil=$hasil"
            )
        }
    }
}
