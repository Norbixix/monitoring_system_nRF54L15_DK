package pl.norbert.sensormonitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class GatewayService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val monitor get() = (application as MonitorApplication).monitor

    companion object {
        private const val CHANNEL = "ble_gateway"
        private const val NOTIFICATION = 41
        private const val STOP = "pl.norbert.sensormonitor.STOP_GATEWAY"
        fun clearTarget(context: Context) {
            context.getSharedPreferences("gateway", MODE_PRIVATE).edit().remove("address").commit()
        }
    }

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Odbiór BLE w tle", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            monitor.disconnect()
            stopSelf()
            return START_NOT_STICKY
        }
        val prefs = getSharedPreferences("gateway", MODE_PRIVATE)
        val address = intent?.getStringExtra("address") ?: prefs.getString("address", null)
        if (address == null || !BluetoothAdapter.checkBluetoothAddress(address) || !monitor.permitted()) {
            clearTarget(this)
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            startForeground(NOTIFICATION, notification("Uruchamianie odbioru BLE"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (_: RuntimeException) {
            clearTarget(this)
            monitor.showError("System nie zezwolił na odbiór w tle. Połącz ponownie z otwartej aplikacji.")
            stopSelf()
            return START_NOT_STICKY
        }
        prefs.edit().putString("address", address).commit()
        monitor.startGateway(address)
        if (observerStarted.not()) {
            observerStarted = true
            scope.launch {
                monitor.state.map { it.gatewayName to it.message }.distinctUntilChanged().collect { (_, message) ->
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(message))
                }
            }
        }
        return START_STICKY
    }

    private var observerStarted = false

    private fun notification(message: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, GatewayService::class.java).setAction(STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_gateway)
            .setContentTitle("Sensor Monitor · ${monitor.state.value.gatewayName}")
            .setContentText(message)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(Notification.Action.Builder(null, "Rozłącz", stop).build())
            .build()
    }

    override fun onDestroy() {
        scope.cancel()
        monitor.pauseGateway()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
