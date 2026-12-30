package pl.norbert.sensormonitor

import android.app.Application

class MonitorApplication : Application() {
    // Activity recreation and background reception share one BLE session and writer.
    val monitor by lazy { MonitorController(this) }
}
