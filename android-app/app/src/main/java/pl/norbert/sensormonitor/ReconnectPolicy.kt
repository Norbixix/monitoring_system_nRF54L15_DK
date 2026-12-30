package pl.norbert.sensormonitor

class ReconnectPolicy {
    var address: String? = null
        private set
    private var attempt = 0

    fun start(address: String) { this.address = address; attempt = 0 }
    fun stop() { address = null; attempt = 0 }
    fun ready() { attempt = 0 }
    fun nextDelayMs(): Long {
        check(address != null)
        return (2000L shl attempt.coerceAtMost(4)).coerceAtMost(30000L).also {
            attempt = (attempt + 1).coerceAtMost(4)
        }
    }
}
