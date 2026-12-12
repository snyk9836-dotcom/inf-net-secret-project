package com.netbridge.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/** Foreground service so the mesh survives the app being backgrounded (shows a persistent notification). */
class MeshService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val node get() = Mesh.get(this)
    private val refresh = object : Runnable {
        override fun run() {
            getSystemService(NotificationManager::class.java).notify(1, build())
            handler.postDelayed(this, 10_000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("mesh", "NetBridge mesh", NotificationManager.IMPORTANCE_LOW))
    }

    private fun build(): Notification {
        val s = node.snapshot()
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, MeshService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val text = s.headline + if (s.pending.isNotEmpty()) " · ${s.pending.size} request(s) awaiting approval" else ""
        return NotificationCompat.Builder(this, "mesh").setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("NetBridge").setContentText(text).setContentIntent(open).setOngoing(true)
            .addAction(0, "Stop", stop).build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { stopSelf(); return START_NOT_STICKY }
        ServiceCompat.startForeground(this, 1, build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        node.start()
        handler.removeCallbacks(refresh); handler.postDelayed(refresh, 10_000)
        return START_STICKY
    }

    override fun onDestroy() { handler.removeCallbacks(refresh); node.stop(); super.onDestroy() }
    override fun onBind(i: Intent?): IBinder? = null
}
