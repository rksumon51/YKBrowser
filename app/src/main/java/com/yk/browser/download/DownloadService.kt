package com.yk.browser.download

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/**
 * Foreground holder for the fast download engine: keeps the process alive while
 * downloads run and carries the progress notification. The engine does the
 * downloading; this service only goes foreground and stops itself when idle.
 * When it stops, paused downloads keep their regular notifications (detach).
 */
class DownloadService : Service() {

    companion object {
        const val ACTION_START = "com.yk.browser.download.START"
        const val ACTION_PAUSE = "com.yk.browser.download.PAUSE"
        const val ACTION_RESUME = "com.yk.browser.download.RESUME"
        const val ACTION_CANCEL = "com.yk.browser.download.CANCEL"
        const val EXTRA_DOWNLOAD_ID = "download_id"
    }

    private val handler = Handler(Looper.getMainLooper())

    private val idleCheck = object : Runnable {
        override fun run() {
            if (!DownloadEngine.hasActive()) {
                // Detach: paused downloads keep their notification, service stops.
                stopForeground(STOP_FOREGROUND_DETACH)
                stopSelf()
            } else {
                handler.postDelayed(this, 1000)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        DownloadNotifier.ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getLongExtra(EXTRA_DOWNLOAD_ID, -1) ?: -1
        when (intent?.action) {
            ACTION_START -> {
                if (id > 0) {
                    startForeground(
                        DownloadNotifier.notificationId(id),
                        DownloadNotifier.buildStarting(this)
                    )
                    scheduleIdleCheck()
                }
            }
            ACTION_RESUME -> {
                if (id > 0) {
                    DownloadEngine.resume(this, id)
                    startForeground(
                        DownloadNotifier.notificationId(id),
                        DownloadNotifier.buildStarting(this)
                    )
                    scheduleIdleCheck()
                }
            }
            ACTION_PAUSE -> {
                if (id > 0) DownloadEngine.pause(this, id)
                // Stop only when nothing is active (other downloads may still run).
                scheduleIdleCheck()
            }
            ACTION_CANCEL -> {
                if (id > 0) DownloadEngine.cancel(this, id)
                scheduleIdleCheck()
            }
        }
        return START_NOT_STICKY
    }

    private fun scheduleIdleCheck() {
        handler.removeCallbacks(idleCheck)
        handler.postDelayed(idleCheck, 1000)
    }

    override fun onDestroy() {
        handler.removeCallbacks(idleCheck)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
