package com.yk.browser.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import com.yk.browser.R
import com.yk.browser.ui.DownloadsActivity
import java.io.File

/** Download notifications: progress (speed · downloaded/total · ETA) with
 *  Pause/Resume + Cancel actions, and a completed notification that opens the file. */
object DownloadNotifier {
    const val CHANNEL_ID = "yk_downloads"
    private const val CHANNEL_NAME = "ডাউনলোড"

    fun notificationId(id: Long) = (10000 + id).toInt()

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW
            ).apply { description = "ডাউনলোডের অগ্রগতি" }
        )
    }

    private fun base(context: Context, entity: DownloadEntity): NotificationCompat.Builder {
        ensureChannel(context)
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(entity.fileName)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
    }

    /** Generic "starting" notification so the service can go foreground immediately. */
    fun buildStarting(context: Context): Notification {
        ensureChannel(context)
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle("ডাউনলোড শুরু হচ্ছে")
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }

    fun updateProgress(context: Context, entity: DownloadEntity, stats: LiveStats?) {
        val downloaded = stats?.downloadedBytes ?: entity.downloadedBytes
        val total = entity.totalBytes
        val speed = stats?.speedBytesPerSec ?: 0
        val eta = stats?.etaSeconds ?: -1
        val text = buildString {
            if (speed > 0) append(formatSize(speed)).append("/s · ")
            append(formatSize(downloaded))
            if (total > 0) append(" / ").append(formatSize(total))
            if (eta > 0) append(" · ").append(formatEta(eta))
        }
        val builder = base(context, entity)
            .setContentText(text)
            .setContentIntent(openDownloadsIntent(context))
            .setProgress(
                100,
                if (total > 0) ((downloaded * 100) / total).toInt().coerceIn(0, 100) else 0,
                total <= 0
            )
            .addAction(
                R.drawable.ic_pause, "বিরতি",
                serviceIntent(context, DownloadService.ACTION_PAUSE, entity.id)
            )
            .addAction(
                R.drawable.ic_close, "বাতিল",
                serviceIntent(context, DownloadService.ACTION_CANCEL, entity.id)
            )
        notify(context, entity.id, builder.build())
    }

    fun showPaused(context: Context, entity: DownloadEntity) {
        val text = if (entity.status == DownloadStatus.PAUSED_NO_NETWORK) {
            "নেটওয়ার্ক নেই · থেমে আছে"
        } else {
            "থেমে আছে · ${formatSize(entity.downloadedBytes)}" +
                if (entity.totalBytes > 0) " / ${formatSize(entity.totalBytes)}" else ""
        }
        val builder = base(context, entity)
            .setContentText(text)
            .setContentIntent(openDownloadsIntent(context))
            .setProgress(
                100,
                if (entity.totalBytes > 0) {
                    ((entity.downloadedBytes * 100) / entity.totalBytes).toInt().coerceIn(0, 100)
                } else 0,
                entity.totalBytes <= 0
            )
            .addAction(
                R.drawable.ic_play, "চালু করুন",
                serviceIntent(context, DownloadService.ACTION_RESUME, entity.id)
            )
            .addAction(
                R.drawable.ic_close, "বাতিল",
                serviceIntent(context, DownloadService.ACTION_CANCEL, entity.id)
            )
        notify(context, entity.id, builder.build())
    }

    fun showCompleted(context: Context, entity: DownloadEntity) {
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle("ডাউনলোড সম্পন্ন")
            .setContentText("${entity.fileName} · ${formatSize(entity.downloadedBytes)}")
            .setOnlyAlertOnce(true)
            .setOngoing(false)
            .setAutoCancel(true)
            .setContentIntent(openFileIntent(context, entity) ?: openDownloadsIntent(context))
        notify(context, entity.id, builder.build())
    }

    fun showFailed(context: Context, entity: DownloadEntity) {
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle("ডাউনলোড ব্যর্থ")
            .setContentText(entity.fileName)
            .setOnlyAlertOnce(true)
            .setOngoing(false)
            .setAutoCancel(true)
            .setContentIntent(openDownloadsIntent(context))
            .addAction(
                R.drawable.ic_replay, "আবার চেষ্টা",
                serviceIntent(context, DownloadService.ACTION_RESUME, entity.id)
            )
        notify(context, entity.id, builder.build())
    }

    fun cancel(context: Context, id: Long) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(notificationId(id))
    }

    fun cancelAll(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancelAll()
    }

    private fun notify(context: Context, id: Long, notification: Notification) {
        ensureChannel(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(notificationId(id), notification)
    }

    private fun serviceIntent(context: Context, action: String, id: Long): PendingIntent {
        val intent = Intent(context, DownloadService::class.java).apply {
            this.action = action
            putExtra(DownloadService.EXTRA_DOWNLOAD_ID, id)
        }
        return PendingIntent.getService(
            context, notificationId(id) + action.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun openDownloadsIntent(context: Context): PendingIntent {
        val intent = Intent(context, DownloadsActivity::class.java)
        return PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** Tap a completed notification to open the file (grants a one-time read). */
    private fun openFileIntent(context: Context, entity: DownloadEntity): PendingIntent? {
        val uri = fileUri(context, entity) ?: return null
        val mime = entity.mimeType.ifBlank { "*/*" }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return try {
            PendingIntent.getActivity(
                context, notificationId(entity.id), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } catch (e: Exception) {
            null
        }
    }

    /** Public: the content/file URI of a downloaded file, for opening/sharing. */
    fun fileUri(context: Context, entity: DownloadEntity): Uri? {
        return try {
            when {
                entity.fileUri != null -> Uri.parse(entity.fileUri)
                entity.filePath != null -> {
                    val file = File(entity.filePath)
                    if (!file.exists()) null
                    else FileProvider.getUriForFile(
                        context, "com.yk.browser.fileprovider", file
                    )
                }
                else -> null
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Bengali-digit size, e.g. "৩.২ MB". */
    fun formatSize(bytes: Long): String {
        val (value, unit) = when {
            bytes >= 1024L * 1024L -> String.format("%.1f", bytes / (1024.0 * 1024.0)) to "MB"
            bytes >= 1024L -> String.format("%.0f", bytes / 1024.0) to "KB"
            bytes > 0 -> bytes.toString() to "B"
            else -> "0" to "B"
        }
        return "${toBn(value)} $unit"
    }

    fun formatEta(seconds: Long): String {
        return if (seconds >= 60) {
            val m = seconds / 60
            "${toBn(m.toString())} মিনিট বাকি"
        } else {
            "${toBn(seconds.toString())} সেকেন্ড বাকি"
        }
    }

    fun toBn(s: String): String = s.map { c ->
        if (c in '0'..'9') "০১২৩৪৫৬৭৮৯"[c - '0'] else c
    }.joinToString("")
}
