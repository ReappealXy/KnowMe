package com.rexy.knowme.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import androidx.core.database.sqlite.transaction
import java.lang.ref.WeakReference

/**
 * Worker-thread storage for previously authenticated responses. The caller supplies
 * an opaque account identifier, never a bearer token. This app-private SQLite file is
 * separate from the upload queue and drafts. It relies on the Android sandbox and
 * has no application-level encryption. The byte budget covers UTF-8 bodies, excluding SQLite
 * metadata, unused pages and temporary journals. Eviction is by last validation.
 */
internal class MobileCache(
    context: Context,
    private val maxBytes: Long = 64L * 1024 * 1024,
    private val maxEntries: Int = 1024
) {
    data class Entry(val payload: String, val etag: String?, val checkedAt: Long)

    private val store = storeFor(context.applicationContext)

    fun read(account: String, path: String): Entry? = try {
        synchronized(store) {
            store.readableDatabase.rawQuery(
                """SELECT e.byte_count, e.etag, e.checked_at, p.part_no, p.body
                   FROM entries e JOIN parts p ON e.id = p.entry_id
                   WHERE e.account = ? AND e.path = ? ORDER BY p.part_no""",
                arrayOf(account, path)
            ).use { cursor ->
                if (!cursor.moveToFirst()) return null
                val size = cursor.getLong(0)
                if (size !in 0L..MAX_BODY_BYTES) return null
                val etag = cursor.getString(1)
                val checkedAt = cursor.getLong(2)
                val bytes = ByteArray(size.toInt())
                var offset = 0
                var part = 0
                do {
                    if (cursor.getInt(3) != part++) return null
                    val chunk = cursor.getBlob(4)
                    if (chunk.size > bytes.size - offset) return null
                    chunk.copyInto(bytes, offset)
                    offset += chunk.size
                } while (cursor.moveToNext())
                if (offset != bytes.size) return null
                Entry(String(bytes, Charsets.UTF_8), etag, checkedAt)
            }
        }
    } catch (_: SQLiteException) {
        null
    }

    fun put(account: String, path: String, payload: String, etag: String?, checkedAt: Long) {
        if (payload.length > MAX_BODY_BYTES) return
        val bytes = payload.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BODY_BYTES || bytes.size > maxBytes) return
        store.update {
            transaction {
                val id = replaceOrThrow("entries", null, ContentValues().apply {
                    put("account", account)
                    put("path", path)
                    put("etag", etag)
                    put("checked_at", checkedAt)
                    put("byte_count", bytes.size)
                })
                // Android's CursorWindow cannot always hold a whole day of activity.
                // Split the encoded bytes, then decode only after reassembly.
                var offset = 0
                var part = 0
                do {
                    val end = minOf(offset + PART_BYTES, bytes.size)
                    execSQL("INSERT INTO parts(entry_id, part_no, body) VALUES (?, ?, ?)",
                        arrayOf(id, part++, bytes.copyOfRange(offset, end)))
                    offset = end
                } while (offset < bytes.size)
                trim(this)
            }
        }
    }

    fun touch(account: String, path: String, etag: String?, checkedAt: Long) {
        store.update {
            execSQL("""UPDATE entries SET checked_at = ?, etag = COALESCE(?, etag)
                       WHERE account = ? AND path = ?""", arrayOf(checkedAt, etag, account, path))
        }
    }

    fun remove(account: String, path: String) {
        synchronized(store) {
            store.writableDatabase.delete("entries", "account = ? AND path = ?", arrayOf(account, path))
        }
    }

    fun clearAccount(account: String) {
        synchronized(store) {
            store.writableDatabase.delete("entries", "account = ?", arrayOf(account))
        }
    }

    // A day timeline includes stay locations. The general calendar marks track dates.
    fun clearRoutes() {
        synchronized(store) {
            store.writableDatabase.delete("entries",
                "path GLOB 'history/*' OR path GLOB 'day/*' OR path = 'dates'", null)
        }
    }

    fun clear() {
        synchronized(store) {
            val db = store.writableDatabase
            db.delete("entries", null, null)
            runCatching { db.execSQL("VACUUM") }
        }
    }

    internal fun close() = synchronized(store) { store.close() }

    private fun trim(db: SQLiteDatabase) {
        val keep = db.rawQuery("SELECT byte_count FROM entries ORDER BY checked_at DESC, id DESC", null).use { c ->
            var bytes = 0L
            var rows = 0
            while (c.moveToNext()) {
                bytes += c.getLong(0)
                if (bytes > maxBytes || rows == maxEntries) break
                rows++
            }
            if (rows == c.count) return
            rows
        }
        db.execSQL("""DELETE FROM entries WHERE id IN
            (SELECT id FROM entries ORDER BY checked_at DESC, id DESC LIMIT -1 OFFSET ?)""", arrayOf(keep))
    }

    private class Store(context: Context) : SQLiteOpenHelper(context, "knowme_mobile_cache.db", null, 1) {
        val owner = WeakReference(context)

        // Keep the same Store lock as reads and deletes. ART rejected the DEX generated
        // for an inline synchronized block inside a SQLiteException handler on Android 15.
        @Synchronized
        fun update(work: SQLiteDatabase.() -> Unit) {
            try {
                writableDatabase.work()
            } catch (_: SQLiteException) {
                // A full disk can prevent caching. Continue with the live result.
            }
        }

        override fun onConfigure(db: SQLiteDatabase) {
            db.setForeignKeyConstraintsEnabled(true)
            db.rawQuery("PRAGMA secure_delete=ON", null).use { it.moveToFirst() }
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE entries (
                id INTEGER PRIMARY KEY, account TEXT NOT NULL, path TEXT NOT NULL,
                etag TEXT, checked_at INTEGER NOT NULL, byte_count INTEGER NOT NULL,
                UNIQUE(account, path))""")
            db.execSQL("CREATE INDEX entries_by_time ON entries(checked_at, id)")
            db.execSQL("""CREATE TABLE parts (
                entry_id INTEGER NOT NULL REFERENCES entries(id) ON DELETE CASCADE,
                part_no INTEGER NOT NULL, body BLOB NOT NULL,
                PRIMARY KEY(entry_id, part_no))""")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS parts")
            db.execSQL("DROP TABLE IF EXISTS entries")
            onCreate(db)
        }
    }

    companion object {
        private const val MAX_BODY_BYTES = 8L * 1024 * 1024
        private const val PART_BYTES = 256 * 1024
        private var shared: Store? = null

        @Synchronized
        private fun storeFor(app: Context): Store {
            shared?.let { current ->
                if (current.owner.get() === app) return current
                synchronized(current) { current.close() }
            }
            return Store(app).also { shared = it }
        }
    }
}
