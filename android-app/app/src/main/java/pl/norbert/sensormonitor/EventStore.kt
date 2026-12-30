package pl.norbert.sensormonitor

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray

data class EventKey(val device: String, val boot: String, val id: Long) {
    val stableId get() = "$device/$boot/$id"
    fun args() = arrayOf(device, boot, id.toString())
}
data class SavedEvent(val key: EventKey, val firstSeen: Long, val pir: Int?, val uptimeMs: Long?,
                      val tofState: Int?, val cameraState: Int?, val tofError: Int?, val cameraError: Int?,
                      val hasMap: Boolean, val photoBytes: Int, val displayId: Long = key.id)
data class EventDetail(val event: SavedEvent, val map: List<Int>?, val jpeg: ByteArray?)

// UI and upload workers use separate connections. Transactions keep payloads,
// deletion tombstones and the durable outbox consistent across both callers.
class EventStore(context: Context, name: String = "events.db") : SQLiteOpenHelper(context, name, null, 3) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE events (
            device TEXT NOT NULL, boot TEXT NOT NULL, event_id INTEGER NOT NULL,
            first_seen INTEGER NOT NULL, pir INTEGER, uptime INTEGER,
            tof_state INTEGER, camera_state INTEGER, tof_error INTEGER, camera_error INTEGER,
            map TEXT, jpeg BLOB, deleted INTEGER NOT NULL DEFAULT 0, display_id INTEGER,
            PRIMARY KEY(device, boot, event_id))""")
        createCounter(db)
        createOutbox(db)
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 3) createOutbox(db)
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE events ADD COLUMN display_id INTEGER")
            createCounter(db)
            // Preserve historical data and order; transport IDs never change.
            var number = 1L
            db.rawQuery("SELECT rowid FROM events WHERE deleted=0 ORDER BY first_seen, event_id", null).use { c ->
                while (c.moveToNext()) {
                    db.execSQL("UPDATE events SET display_id=? WHERE rowid=?", arrayOf(number++, c.getLong(0)))
                }
            }
            db.execSQL("UPDATE history_counter SET next_id=?", arrayOf(number))
        }
    }
    private fun createCounter(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE history_counter (next_id INTEGER NOT NULL)")
        db.execSQL("INSERT INTO history_counter VALUES (1)")
    }
    private val where = "device=? AND boot=? AND event_id=?"

    private fun createOutbox(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE outbox (device TEXT NOT NULL, boot TEXT NOT NULL,
            event_id INTEGER NOT NULL, payload TEXT NOT NULL, sent INTEGER NOT NULL DEFAULT 0,
            error TEXT, PRIMARY KEY(device,boot,event_id))""")
    }

    // 'captured' record before its BLE payload has actually reached the phone.
    fun queueReady() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.rawQuery("""SELECT device,boot,event_id FROM events WHERE deleted=0 AND pir=0
                AND tof_state IN (1,2,3) AND camera_state IN (1,2,3)
                AND (tof_state<>1 OR map IS NOT NULL) AND (camera_state<>1 OR jpeg IS NOT NULL)
                AND NOT EXISTS (SELECT 1 FROM outbox o WHERE o.device=events.device
                    AND o.boot=events.boot AND o.event_id=events.event_id)""", null).use { c ->
                while (c.moveToNext()) {
                    val key = EventKey(c.getString(0), c.getString(1), c.getLong(2))
                    val detail = detail(key) ?: continue
                    db.insertOrThrow("outbox", null, ContentValues().apply {
                        put("device", key.device); put("boot", key.boot); put("event_id", key.id)
                        put("payload", CloudPayload.encode(detail))
                    })
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    fun pendingUpload(): Pair<EventKey, String>? = readableDatabase.rawQuery(
        "SELECT device,boot,event_id,payload FROM outbox WHERE sent=0 AND error IS NULL ORDER BY rowid LIMIT 1", null).use { c ->
        if (!c.moveToFirst()) null else EventKey(c.getString(0), c.getString(1), c.getLong(2)) to c.getString(3)
    }
    fun uploadResult(key: EventKey, error: String?) {
        writableDatabase.update("outbox", ContentValues().apply {
            put("sent", if (error == null) 1 else 0)
            if (error == null) putNull("error") else put("error", error)
        }, where, key.args())
    }
    fun retryUploads() { writableDatabase.execSQL("UPDATE outbox SET error=NULL WHERE sent=0") }
    fun uploadCounts(): String = readableDatabase.rawQuery(
        "SELECT COALESCE(SUM(sent),0), COALESCE(SUM(CASE WHEN sent=0 THEN 1 ELSE 0 END),0) FROM outbox", null).use { c ->
        c.moveToFirst(); "Wysłane: ${c.getInt(0)} / oczekujące: ${c.getInt(1)}"
    }

    private fun merge(key: EventKey, values: ContentValues) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val seed = ContentValues().apply {
                put("device", key.device); put("boot", key.boot); put("event_id", key.id)
                put("first_seen", System.currentTimeMillis())
                db.rawQuery("SELECT next_id FROM history_counter", null).use { c ->
                    check(c.moveToFirst()); put("display_id", c.getLong(0))
                }
            }
            if (db.insertWithOnConflict("events", null, seed, SQLiteDatabase.CONFLICT_IGNORE) != -1L) {
                db.execSQL("UPDATE history_counter SET next_id=next_id+1")
            }
            // terminal capture metadata back to pending on such a replay.
            db.query("events", arrayOf("tof_state", "camera_state"), where, key.args(), null, null, null).use { c ->
                if (c.moveToFirst()) {
                    listOf("tof_state" to "tof_error", "camera_state" to "camera_error").forEachIndexed { i, (state, error) ->
                        if (values.containsKey(state) && values.getAsInteger(state) == 0 && !c.isNull(i) && c.getInt(i) != 0) {
                            values.remove(state); values.remove(error)
                        }
                    }
                }
            }
            db.update("events", values, "$where AND deleted=0", key.args())
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    fun metadata(key: EventKey, record: EventRecord) {
        require(key.id == record.id)
        if (record.pir != 0 || record.id == 0L) return
        merge(key, ContentValues().apply {
            put("pir", record.pir); put("uptime", record.uptimeMs)
            put("tof_state", record.tofState); put("camera_state", record.cameraState)
            put("tof_error", record.tofError); put("camera_error", record.cameraError)
        })
    }
    fun map(key: EventKey, frame: TofMessage.Frame) {
        require(key.id == frame.sequence && frame.pir in 0..1 && frame.millimetres.size == 64 &&
            frame.millimetres.all { it in -32768..32767 })
        if (frame.pir != 0) return
        merge(key, ContentValues().apply { put("pir", 0); put("map", JSONArray(frame.millimetres).toString()) })
    }
    fun photo(key: EventKey, frame: JpegFrame) {
        require(key.id == frame.sequence && frame.bytes.size in 4..32768)
        merge(key, ContentValues().apply { put("jpeg", frame.bytes) })
    }
    private fun Cursor.nullableInt(column: String): Int? = getColumnIndexOrThrow(column).let {
        if (isNull(it)) null else getInt(it)
    }
    private fun Cursor.summary(): SavedEvent = SavedEvent(
        EventKey(getString(getColumnIndexOrThrow("device")), getString(getColumnIndexOrThrow("boot")),
            getLong(getColumnIndexOrThrow("event_id"))), getLong(getColumnIndexOrThrow("first_seen")),
        nullableInt("pir"), getColumnIndexOrThrow("uptime").let { if (isNull(it)) null else getLong(it) },
        nullableInt("tof_state"), nullableInt("camera_state"), nullableInt("tof_error"), nullableInt("camera_error"),
        getInt(getColumnIndexOrThrow("has_map")) != 0, getInt(getColumnIndexOrThrow("photo_bytes")),
        getLong(getColumnIndexOrThrow("display_id")))
    private val columns = "device,boot,event_id,first_seen,pir,uptime,tof_state,camera_state,tof_error,camera_error," +
        "display_id,(map IS NOT NULL) AS has_map, COALESCE(length(jpeg),0) AS photo_bytes"

    fun list(): List<SavedEvent> = readableDatabase.rawQuery(
        "SELECT $columns FROM events WHERE deleted=0 ORDER BY display_id DESC", null).use { c ->
        buildList { while (c.moveToNext()) add(c.summary()) }
    }
    fun detail(key: EventKey): EventDetail? = readableDatabase.rawQuery(
        "SELECT $columns,map,jpeg FROM events WHERE $where AND deleted=0", key.args()).use { c ->
        if (!c.moveToFirst()) null else {
            val map = c.getString(c.getColumnIndexOrThrow("map"))?.let { json ->
                val a = JSONArray(json); List(a.length()) { a.getInt(it) }
            }
            EventDetail(c.summary(), map, c.getBlob(c.getColumnIndexOrThrow("jpeg")))
        }
    }
    fun delete(key: EventKey) {
        // Retain only a tombstone to prevent cached BLE retransmissions restoring a deleted event.
        val db = writableDatabase
        db.beginTransaction()
        try {
        db.update("events", ContentValues().apply {
            put("deleted", 1); putNull("map"); putNull("jpeg")
        }, where, key.args())
        db.delete("outbox", where, key.args())
        db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun clearHistory() {
        // One atomic UPDATE clears payloads and metadata across all devices/boots.
        // Keep identity tombstones only, so cached BLE replays cannot restore them.
        val db = writableDatabase
        db.beginTransaction()
        try {
        db.update("events", ContentValues().apply {
            put("deleted", 1); put("first_seen", 0)
            listOf("pir", "uptime", "tof_state", "camera_state", "tof_error",
                "camera_error", "map", "jpeg", "display_id").forEach { putNull(it) }
        }, null, null)
        db.execSQL("UPDATE history_counter SET next_id=1")
        db.delete("outbox", null, null)
        db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
}
