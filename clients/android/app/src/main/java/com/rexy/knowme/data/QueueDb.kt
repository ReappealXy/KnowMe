package com.rexy.knowme.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import com.rexy.knowme.collector.UsageTimeline.Span
import org.json.JSONArray
import org.json.JSONObject
import java.util.TimeZone
import java.util.UUID

data class PendingBatch(
    val batchId: String,
    val requestBodyJson: String,
    val eventIds: List<String>
)

class QueueDb private constructor(ctx: Context) :
    SQLiteOpenHelper(ctx.applicationContext, "knowme_queue.db", null, 3) {
    private val owner = ctx.applicationContext

    companion object {
        private const val ROUTE_EPOCH = "route_history_since_ms"

        @Volatile
        private var INSTANCE: QueueDb? = null

        fun get(ctx: Context): QueueDb {
            val app = ctx.applicationContext
            return INSTANCE?.takeIf { it.owner === app } ?: synchronized(this) {
                INSTANCE?.takeIf { it.owner === app } ?: QueueDb(app).also { INSTANCE = it }
            }
        }
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS events_queue (
                seq         INTEGER PRIMARY KEY AUTOINCREMENT,
                event_id    TEXT NOT NULL UNIQUE,
                kind        TEXT NOT NULL,
                occurred_ms INTEGER NOT NULL,
                tz          TEXT NOT NULL,
                payload     TEXT NOT NULL,
                batch_id    TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_eq_batch ON events_queue(batch_id, seq)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS inflight_batches (
                batch_id     TEXT PRIMARY KEY,
                body_json    TEXT NOT NULL,
                created_ms   INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS cursors (
                ckey TEXT PRIMARY KEY,
                cval INTEGER NOT NULL
            )
            """.trimIndent()
        )
        createRouteTable(db)
        createUsageWindows(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Keep v1's queue, sealed batches and cursors intact. Never replay queued
        // locations into history, including after a user clears local data.
        if (oldVersion < 2) createRouteTable(db)
        if (oldVersion < 3) createUsageWindows(db)
    }

    private fun createUsageWindows(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS usage_windows(
            start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL, pkg TEXT NOT NULL,
            PRIMARY KEY(start_ms,end_ms,pkg))""")
    }

    @Synchronized
    internal fun saveWindows(rows: List<Span>) {
        if (rows.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (s in rows) db.execSQL(
                "INSERT OR IGNORE INTO usage_windows(start_ms,end_ms,pkg) VALUES(?,?,?)",
                arrayOf(s.start, s.end, s.pkg))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    @Synchronized
    internal fun usageWindows(from: Long, until: Long): List<Span> {
        val args = arrayOf(from.toString(), until.toString())
        return readableDatabase.rawQuery(
            "SELECT pkg,start_ms,end_ms FROM usage_windows WHERE end_ms>? AND start_ms<? ORDER BY start_ms", args
        ).use { c ->
            buildList {
                while (c.moveToNext()) add(Span(c.getString(0), c.getLong(1), c.getLong(2)))
            }
        }
    }

    @Synchronized
    internal fun pruneWindows(before: Long) {
        writableDatabase.delete("usage_windows","end_ms<=?",arrayOf(before.toString()))
    }

    private fun createRouteTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS route_points (
                time_ms     INTEGER PRIMARY KEY,
                lat         REAL NOT NULL,
                lon         REAL NOT NULL,
                coord_sys   TEXT NOT NULL,
                accuracy_m  REAL,
                label       TEXT NOT NULL,
                epoch_ms    INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (!db.isReadOnly) pruneRoutes(db, RouteHistory())
    }

    private var prunedFromMs: Long? = null

    private fun pruneRoutes(db: SQLiteDatabase, history: RouteHistory) {
        if (prunedFromMs == history.fromMs) return
        db.delete("route_points", "time_ms < ? OR time_ms >= ?",
            arrayOf(history.fromMs.toString(), history.untilMs.toString()))
        prunedFromMs = history.fromMs
    }

    // 0 disables local history. A new epoch rejects stale callbacks and prevents
    // drawing an inferred line across an interval the user chose not to retain.
    @Synchronized
    fun isRouteHistoryEnabled(): Boolean = getCursor(ROUTE_EPOCH, 1L) > 0L

    @Synchronized
    fun setRouteHistoryEnabled(enabled: Boolean) {
        if (enabled == isRouteHistoryEnabled()) return
        writeRouteEpoch(writableDatabase, if (enabled) System.currentTimeMillis() else 0L)
    }

    private fun writeRouteEpoch(db: SQLiteDatabase, epoch: Long) {
        db.execSQL("INSERT OR REPLACE INTO cursors(ckey, cval) VALUES (?, ?)", arrayOf(ROUTE_EPOCH, epoch))
    }

    @Synchronized
    fun clearRouteHistory(): Int {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val count = db.delete("route_points", null, null)
            if (isRouteHistoryEnabled()) writeRouteEpoch(db, System.currentTimeMillis())
            db.setTransactionSuccessful()
            return count
        } finally {
            db.endTransaction()
        }
    }

    /** Newest first, including days with no fixes. Call off the main thread. */
    fun getRouteDays(): List<RouteDay> {
        val history = RouteHistory()
        val points = mutableListOf<RoutePoint>()
        synchronized(this) {
            val db = writableDatabase
            pruneRoutes(db, history)
            db.rawQuery(
                "SELECT time_ms,lat,lon,coord_sys,accuracy_m,label,epoch_ms FROM route_points ORDER BY time_ms",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    points.add(RoutePoint(c.getLong(0), c.getDouble(1), c.getDouble(2), c.getString(3),
                        if (c.isNull(4)) null else c.getDouble(4), c.getString(5), c.getLong(6)))
                }
            }
        }
        return history.days(points)
    }

    private fun saveLocalFix(db: SQLiteDatabase, timeMs: Long, payload: JSONObject) {
        val history = RouteHistory()
        pruneRoutes(db, history)
        val epoch = getCursor(ROUTE_EPOCH, 1L)
        if (epoch == 0L || timeMs < epoch || timeMs !in history.fromMs until history.untilMs) return
        val fix = RoutePoint(
            timeMs, payload.optDouble("lat"), payload.optDouble("lon"), payload.optString("coord_sys"),
            if (payload.isNull("acc_m")) null else payload.optDouble("acc_m"),
            payload.optString("poi_name").trim().ifEmpty { payload.optString("aoi_name").trim() }.take(64),
            epoch
        )
        if (!fix.isUsable()) return
        db.execSQL(
            """INSERT OR IGNORE INTO route_points(time_ms,lat,lon,coord_sys,accuracy_m,label,epoch_ms)
                VALUES (?, ?, ?, ?, ?, ?, ?)""",
            arrayOf(fix.timeMs, fix.lat, fix.lon, fix.coordSys, fix.accuracyM, fix.label, fix.historyEpoch)
        )
    }

    @Synchronized
    fun enqueueEvent(
        kind: String,
        occurredMs: Long,
        payload: JSONObject,
        deterministicEventId: String? = null
    ) {
        val db = writableDatabase
        val eid = deterministicEventId ?: "${kind.replace('.', '-')}-${UUID.randomUUID()}"
        val tzId = TimeZone.getDefault().id ?: "Asia/Shanghai"
        val cv = ContentValues().apply {
            put("event_id", eid)
            put("kind", kind)
            put("occurred_ms", occurredMs)
            put("tz", tzId)
            put("payload", payload.toString())
        }
        val inserted = db.insertWithOnConflict("events_queue", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        // The upload queue always takes priority over the optional local copy.
        try {
            if (kind == "location.fix" && inserted != -1L) saveLocalFix(db, occurredMs, payload)
            if (kind == "collector.status") pruneRoutes(db, RouteHistory())
        } catch (_: SQLiteException) {
            Log.w("QueueDb", "Local route history unavailable")
        }
    }

    @Synchronized
    fun enqueueEventsWithCursor(
        events: List<Triple<String, Long, JSONObject>>,
        eventIds: List<String>,
        cursorKey: String,
        cursorVal: Long
    ): Int {
        val db = writableDatabase
        val tzId = TimeZone.getDefault().id ?: "Asia/Shanghai"
        var added = 0
        db.beginTransaction()
        try {
            for (i in events.indices) {
                val (kind, tsMs, payload) = events[i]
                val cv = ContentValues().apply {
                    put("event_id", eventIds[i])
                    put("kind", kind)
                    put("occurred_ms", tsMs)
                    put("tz", tzId)
                    put("payload", payload.toString())
                }
                val rowId = db.insertWithOnConflict("events_queue", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                if (rowId != -1L) added++
            }
            val ccv = ContentValues().apply {
                put("ckey", cursorKey)
                put("cval", cursorVal)
            }
            db.insertWithOnConflict("cursors", null, ccv, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return added
    }

    @Synchronized
    fun getCursor(cursorKey: String, defaultVal: Long = 0L): Long {
        readableDatabase.rawQuery("SELECT cval FROM cursors WHERE ckey=?", arrayOf(cursorKey)).use { c ->
            if (c.moveToFirst()) return c.getLong(0)
        }
        return defaultVal
    }

    @Synchronized
    fun getQueueStats(): Pair<Int, Long> {
        readableDatabase.rawQuery(
            "SELECT COUNT(*), COALESCE(MIN(occurred_ms), 0) FROM events_queue", null
        ).use { c ->
            if (c.moveToFirst()) return Pair(c.getInt(0), c.getLong(1))
        }
        return Pair(0, 0L)
    }

    @Synchronized
    fun getTodayFixCount(dayStartMs: Long): Int {
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM cursors WHERE ckey='today_fixes_day' AND cval=?",
            arrayOf(dayStartMs.toString())
        ).use { c ->
            if (!c.moveToFirst() || c.getInt(0) == 0) {
                return 0
            }
        }
        return getCursor("today_fixes_count", 0L).toInt()
    }

    @Synchronized
    fun incrementTodayFixCount(dayStartMs: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val savedDay = getCursor("today_fixes_day", 0L)
            val nextCount = if (savedDay == dayStartMs) getCursor("today_fixes_count", 0L) + 1L else 1L
            db.insertWithOnConflict(
                "cursors", null,
                ContentValues().apply { put("ckey", "today_fixes_day"); put("cval", dayStartMs) },
                SQLiteDatabase.CONFLICT_REPLACE
            )
            db.insertWithOnConflict(
                "cursors", null,
                ContentValues().apply { put("ckey", "today_fixes_count"); put("cval", nextCount) },
                SQLiteDatabase.CONFLICT_REPLACE
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Claim or replay an idempotent batch (up to [maxItems] events).
     * Reuses exact previously sealed inflight batch JSON if process crashed or network timed out.
     */
    @Synchronized
    fun claimOrGetNextBatch(maxItems: Int = 100): PendingBatch? {
        val db = writableDatabase

        // 1) Replay existing inflight batch first
        db.rawQuery("SELECT batch_id, body_json FROM inflight_batches ORDER BY created_ms ASC LIMIT 1", null).use { c ->
            if (c.moveToFirst()) {
                val bid = c.getString(0)
                val body = c.getString(1)
                val ids = mutableListOf<String>()
                db.rawQuery("SELECT event_id FROM events_queue WHERE batch_id=? ORDER BY seq ASC", arrayOf(bid)).use { ec ->
                    while (ec.moveToNext()) ids.add(ec.getString(0))
                }
                if (ids.isNotEmpty()) {
                    return PendingBatch(bid, body, ids)
                } else {
                    db.delete("inflight_batches", "batch_id=?", arrayOf(bid))
                }
            }
        }

        // 2) Seal a fresh batch from unbatched rows
        val rows = mutableListOf<JSONObject>()
        val ids = mutableListOf<String>()
        db.rawQuery(
            "SELECT seq, event_id, kind, occurred_ms, tz, payload FROM events_queue WHERE batch_id IS NULL ORDER BY seq ASC LIMIT ?",
            arrayOf(maxItems.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val seq = c.getLong(0)
                val eid = c.getString(1)
                val kind = c.getString(2)
                val occ = c.getLong(3)
                val tz = c.getString(4)
                val payloadStr = c.getString(5)
                ids.add(eid)
                rows.add(
                    JSONObject().apply {
                        put("event_id", eid)
                        put("kind", kind)
                        put("occurred_ms", occ)
                        put("tz", tz)
                        put("source_seq", seq)
                        put("payload", JSONObject(payloadStr))
                    }
                )
            }
        }
        if (rows.isEmpty()) return null

        val nowMs = System.currentTimeMillis()
        val bid = "b-$nowMs-${UUID.randomUUID().toString().take(8)}"
        val root = JSONObject().apply {
            put("schema_version", 1)
            put("batch_id", bid)
            put("sent_at_ms", nowMs)
            put("events", JSONArray(rows))
        }
        val bodyStr = root.toString()

        db.beginTransaction()
        try {
            for (eid in ids) {
                db.update(
                    "events_queue",
                    ContentValues().apply { put("batch_id", bid) },
                    "event_id=?",
                    arrayOf(eid)
                )
            }
            db.insertWithOnConflict(
                "inflight_batches",
                null,
                ContentValues().apply {
                    put("batch_id", bid)
                    put("body_json", bodyStr)
                    put("created_ms", nowMs)
                },
                SQLiteDatabase.CONFLICT_REPLACE
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }

        return PendingBatch(bid, bodyStr, ids)
    }

    @Synchronized
    fun confirmBatchDelivered(batchId: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("events_queue", "batch_id=?", arrayOf(batchId))
            db.delete("inflight_batches", "batch_id=?", arrayOf(batchId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun unsealBatchForSplit(batchId: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("UPDATE events_queue SET batch_id=NULL WHERE batch_id=?", arrayOf(batchId))
            db.delete("inflight_batches", "batch_id=?", arrayOf(batchId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
