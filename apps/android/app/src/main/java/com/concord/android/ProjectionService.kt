package com.concord.android

import android.app.*
import android.content.*
import android.os.Binder
import android.os.IBinder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout

class ProjectionService : CaptureService(21, "projection", "Transmissão de tela", "Concord está transmitindo sua tela")
class MicrophoneService : CaptureService(22, "voice", "Voz da sala", "Microfone ativo no Concord")

abstract class CaptureService(
    private val id: Int, private val channel: String, private val label: String, private val title: String
) : Service() {
    override fun onBind(intent: Intent): IBinder {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel, label, NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        startForeground(id, Notification.Builder(this, channel)
            .setContentTitle(title)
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

internal class CaptureBinding(private val app: Application, private val service: Class<out CaptureService>) {
    private var connection: ServiceConnection? = null

    suspend fun start(stopped: () -> Unit) {
        val ready = CompletableDeferred<Unit>()
        val binding = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                ready.complete(Unit)
            }
            override fun onServiceDisconnected(name: ComponentName) = stopped()
        }
        check(app.bindService(Intent(app, service), binding, Context.BIND_AUTO_CREATE))
        connection = binding
        withTimeout(5000) { ready.await() }
    }

    fun stop() {
        connection?.let { app.unbindService(it) }
        connection = null
    }
}
