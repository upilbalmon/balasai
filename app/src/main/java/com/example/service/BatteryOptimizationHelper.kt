package com.example.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

data class OemBatteryGuide(
    val id: String,
    val brandLabel: String,
    val steps: List<String>
)

object BatteryOptimizationHelper {

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    @SuppressLint("BatteryLife")
    fun openRequestIgnoreBatteryOptimizations(context: Context) {
        val directIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val opened = runCatching {
            context.startActivity(directIntent)
            true
        }.getOrDefault(false)

        if (!opened) {
            openBatteryOptimizationSettingsList(context)
        }
    }

    fun openBatteryOptimizationSettingsList(context: Context) {
        val listIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val opened = runCatching {
            context.startActivity(listIntent)
            true
        }.getOrDefault(false)

        if (!opened) {
            openAppDetailsSettings(context)
        }
    }

    fun openAppDetailsSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    val allGuides: List<OemBatteryGuide> = listOf(
        OemBatteryGuide(
            id = "xiaomi",
            brandLabel = "Xiaomi / HyperOS",
            steps = listOf(
                "Buka Info Aplikasi BalasAI → Penghemat Baterai → pilih 'Tidak ada pembatasan'.",
                "Aktifkan 'Mulai Otomatis' (Autostart) di Pengaturan → Aplikasi → Izin.",
                "Kunci BalasAI di layar Recent Apps (tekan lama kartu aplikasi → ikon gembok)."
            )
        ),
        OemBatteryGuide(
            id = "oppo",
            brandLabel = "Oppo / Realme",
            steps = listOf(
                "Buka Info Aplikasi BalasAI → Penggunaan Baterai → aktifkan 'Izinkan aktivitas latar belakang'.",
                "Aktifkan 'Izinkan peluncuran otomatis' (Auto-launch) agar layanan tidak berhenti saat layar mati.",
                "Matikan opsi 'Jeda aktivitas aplikasi jika tidak digunakan'."
            )
        ),
        OemBatteryGuide(
            id = "vivo",
            brandLabel = "Vivo / iQOO",
            steps = listOf(
                "Buka Pengaturan → Baterai → Konsumsi Daya Latar Belakang Tinggi → aktifkan BalasAI.",
                "Buka Info Aplikasi → Baterai → pilih 'Tidak dibatasi'.",
                "Aktifkan izin Autostart di Pengaturan Aplikasi."
            )
        ),
        OemBatteryGuide(
            id = "samsung",
            brandLabel = "Samsung OneUI",
            steps = listOf(
                "Buka Info Aplikasi BalasAI → Baterai → pilih 'Tidak dibatasi' (Unrestricted).",
                "Tambahkan BalasAI ke 'Aplikasi yang tidak pernah tidur' di Perawatan Perangkat → Baterai.",
                "Pastikan 'Hapus izin jika aplikasi tidak digunakan' dalam kondisi nonaktif."
            )
        ),
        OemBatteryGuide(
            id = "generic",
            brandLabel = "Android Umum",
            steps = listOf(
                "Buka Info Aplikasi BalasAI → Penggunaan Baterai → pilih 'Tidak dibatasi'.",
                "Pastikan notifikasi BalasAI diizinkan agar layanan latar belakang tetap aktif.",
                "Izinkan akses notifikasi dan jangan tutup paksa (Force Stop) aplikasi."
            )
        )
    )

    fun detectCurrentOemGuide(manufacturer: String = Build.MANUFACTURER.orEmpty()): OemBatteryGuide {
        val m = manufacturer.lowercase()
        val id = when {
            m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") -> "xiaomi"
            m.contains("oppo") || m.contains("realme") || m.contains("oneplus") -> "oppo"
            m.contains("vivo") || m.contains("iqoo") -> "vivo"
            m.contains("samsung") -> "samsung"
            else -> "generic"
        }
        return allGuides.first { it.id == id }
    }
}
