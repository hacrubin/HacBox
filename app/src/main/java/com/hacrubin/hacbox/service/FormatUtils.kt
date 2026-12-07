package com.hacrubin.hacbox.service

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object FormatUtils {
    fun formatBytes(bytes: Long): String {
        val v = bytes.coerceAtLeast(0L).toDouble()
        return when {
            v >= 1024.0 * 1024 * 1024 -> String.format(Locale.US, "%.2f GB", v / (1024.0 * 1024 * 1024))
            v >= 1024.0 * 1024 -> String.format(Locale.US, "%.2f MB", v / (1024.0 * 1024))
            v >= 1024.0 -> String.format(Locale.US, "%.1f KB", v / 1024.0)
            else -> "${bytes.coerceAtLeast(0L)} B"
        }
    }

    fun formatSpeed(bytesPerSec: Long): String = "${formatBytes(bytesPerSec)}/s"

    fun formatDuration(durationMs: Long): String {
        val totalSec = (durationMs / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600
        val minutes = (totalSec % 3600) / 60
        val seconds = totalSec % 60
        return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    }

    fun formatTime(timestampMs: Long): String {
        if (timestampMs <= 0L) return "--:--:--"
        return SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(timestampMs))
    }

    fun formatDate(timestampMs: Long): String {
        if (timestampMs <= 0L) return "Never"
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(timestampMs))
    }
}
