package pl.norbert.sensormonitor

import android.content.Context

class GatewaySettings(context: Context, preferencesName: String = "gateway-label") {
    private val prefs = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)

    init {
        if (!prefs.contains("name")) prefs.edit().putString("name", GatewayName.DEFAULT).apply()
    }

    fun name(): String = prefs.getString("name", GatewayName.DEFAULT)!!
    fun saveName(value: String) {
        check(prefs.edit().putString("name", GatewayName.normalize(value)).commit())
    }
}
