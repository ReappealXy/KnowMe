package com.rexy.knowme.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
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
    SQLiteOpenHelper(ctx.applicationContext, "knowme_queue.db", null, 1) {

    companion object {
        @Volatile
        private var INSTANCE: QueueDb? = null

        fun get(ctx: Context): QueueDb =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: QueueDb(ctx).also { INSTANCE = it }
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
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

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
        db.insertWithOnConflict("events_queue", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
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
