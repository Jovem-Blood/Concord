package com.concord.android

import android.app.*
import android.content.*
import android.os.Binder
import android.os.IBinder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout

// Bound only for the duration of a Cloudflare projection. LiveKit manages its own service.
class ProjectionService : Service() {
    override fun onBind(intent: Intent): IBinder {
        val channel = "projection"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel, "Transmissão de tela", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        startForeground(21, Notification.Builder(this, channel)
            .setContentTitle("Concord está transmitindo sua tela")
            .setContentText("Toque para voltar à sala")
            .setContentIntent(open)
            .setOngoing(true)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .build())
        return Binder()
    }

    override fun onUnbind(intent: Intent): Boolean {
        stopForeground(STOP_FOREGROUND_REMOVE)
        return false
    }
}

internal class ProjectionBinding(private val app: Application) {
    private var connection: ServiceConnection? = null

    suspend fun start(stopped: () -> Unit) {
        val ready = CompletableDeferred<Unit>()
        val binding = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                ready.complete(Unit)
            }
            override fun onServiceDisconnected(name: ComponentName) = stopped()
        }
        check(app.bindService(Intent(app, ProjectionService::class.java), binding, Context.BIND_AUTO_CREATE))
        connection = binding
        withTimeout(5000) { ready.await() }
    }

    fun stop() {
        connection?.let { app.unbindService(it) }
        connection = null
    }
}
