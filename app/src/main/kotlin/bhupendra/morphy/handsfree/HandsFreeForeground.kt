package bhupendra.morphy.handsfree

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import bhupendra.morphy.MainActivity
import bhupendra.morphy.R
import bhupendra.morphy.agent.LiveService

/**
 * The listening notification, and a way to drop it before the socket and microphone finish closing.
 * [HandsFreeStopSignal] is invoked from [bhupendra.morphy.agent.LiveSession.stop] so a tap on Stop
 * clears the shade even when the service has not reached [Service.onDestroy] yet.
 */
object HandsFreeStopSignal {
    @Volatile private var dismiss: (() -> Unit)? = null

    fun bind(dismiss: () -> Unit) { this.dismiss = dismiss }

    fun unbind(dismiss: () -> Unit) {
        if (this.dismiss === dismiss) this.dismiss = null
    }

    fun dismissNow() { dismiss?.invoke() }
}

object HandsFreeNotifications {
    const val CHANNEL = "morphy_live"
    const val ID = 42

    fun build(service: Service): Notification {
        val nm = service.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Hands-free", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Shown while Morphy is listening hands-free"
            setSound(null, null)
        })
        val open = PendingIntent.getActivity(
            service, 0,
            Intent(service, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            service, 1,
            Intent(service, LiveService::class.java).setAction(LiveService.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(service, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle("Morphy is listening")
            .setContentText("Hands-free · talk any time")
            .setOngoing(true)
            .setContentIntent(open)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }
}
