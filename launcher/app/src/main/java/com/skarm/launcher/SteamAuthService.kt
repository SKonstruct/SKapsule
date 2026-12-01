package com.skarm.launcher

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Keeps :game alive while frenchpress is mid Steam login. Approving the QR in the Steam app forces a tab-out; without
 * elevated priority Android reaps the backgrounded JVM, the poll dies, and (the refresh token being saved only after a
 * successful logon) the next launch asks for the QR again. Runs in :game, started and stopped strictly around the auth
 * attempt (SteamSession.attempt() via NativeBridge.steamKeepAlive), so other backgrounding tears down normally.
 */
class SteamAuthService : Service() {

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        val notif: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.steam_login_notif_title))
            .setContentText(getString(R.string.steam_login_notif_text))
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
        // Bounded by attempt()'s try/finally: if Android kills us there is nothing to resume, so do not recreate.
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = getSystemService(NotificationManager::class.java)
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            mgr.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.steam_login_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
    }

    private companion object {
        const val CHANNEL_ID = "steam_login"
        const val NOTIF_ID = 4242
    }
}
