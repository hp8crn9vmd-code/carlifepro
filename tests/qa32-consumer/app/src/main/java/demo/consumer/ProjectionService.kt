package demo.consumer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import carlife.phone.protocol.DeviceInfo
import carlife.phone.sdk.*
import carlife.phone.session.SessionConfig

/**
 * The foreground service a host app needs for screen capture (docs/INTEGRATION.md). It goes to the foreground with
 * type mediaProjection after the user's consent, then hands the projection to the SDK's ScreenCapture (QA-35).
 */
class ProjectionService : Service() {
    private var session: ProjectionSession? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("projection", "Projection", NotificationManager.IMPORTANCE_LOW))
        val note = Notification.Builder(this, "projection").setContentTitle("Projecting").setSmallIcon(android.R.drawable.ic_menu_view).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, note)
        val port = intent?.getIntExtra("port", 0) ?: 0
        @Suppress("DEPRECATION") val data = intent?.getParcelableExtra<Intent>("data")
        if (port <= 0 || data == null) { stopSelf(); return START_NOT_STICKY }
        val projection: MediaProjection = getSystemService(MediaProjectionManager::class.java)
            .getMediaProjection(intent.getIntExtra("code", 0), data)
        val routes = Routes(SessionConfig(DeviceInfo(brand = "demo", model = "consumer")))
        session = ScreenCapture(projection, resources.displayMetrics.densityDpi, playback = false)
            .start(routes.debug(Mode.USB_DEBUGGING, port), object : Listener {
                override fun onEvent(event: Event) { Log.i(MainActivity.TAG, "capture event ${event.phase} ${event.reason ?: ""}") }
                override fun onStream(output: Output) { Log.i(MainActivity.TAG, "capture stream ${output.format}") }
            })
        Log.i(MainActivity.TAG, "capture started")
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        session?.close()
        Log.i(MainActivity.TAG, "capture service destroyed")
        super.onDestroy()
    }
}
