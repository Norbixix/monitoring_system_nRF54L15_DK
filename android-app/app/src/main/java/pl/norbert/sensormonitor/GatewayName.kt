package pl.norbert.sensormonitor

object GatewayName {
    const val DEFAULT = "Magazyn A"
    fun normalize(value: String): String {
        require(value.none { it.isISOControl() }) { "Nazwa nie może zawierać znaków sterujących" }
        return value.trim().also {
            require(it.length in 1..60) { "Nazwa musi mieć od 1 do 60 znaków" }
        }
    }
}
