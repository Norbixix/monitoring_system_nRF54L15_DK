package pl.norbert.sensormonitor

// The connection watermark excludes old metadata and late cached transfers.
class FreshSession {
    private var floor: Long? = null
    private val idleEvents = mutableSetOf<Long>()
    fun begin(records: List<EventRecord>) {
        floor = records.maxOfOrNull { it.id } ?: 0L
        idleEvents.clear()
    }
    fun isNew(id: Long): Boolean = floor?.let { id > it } == true
    fun accept(record: EventRecord): Boolean {
        if (!isNew(record.id) || record.pir != 0) return false
        idleEvents.add(record.id)
        if (idleEvents.size > 16) idleEvents.remove(idleEvents.min())
        return true
    }
    fun isIdle(id: Long): Boolean = isNew(id) && id in idleEvents
}
