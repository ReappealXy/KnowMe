package com.rexy.knowme.data

import android.database.sqlite.SQLiteDatabase
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class MobileCacheTest {
    private val context = RuntimeEnvironment.getApplication()
    private val cache = MobileCache(context)
    private val week = "health/trends/2026-12-20?days=7"
    private val month = "health/trends/2026-12-20?days=30"
    private val timeline = "day/2026-12-20"

    @After fun cleanup() {
        cache.clear()
        cache.close()
    }

    @Test fun accountAndQueryArePartOfTheCacheKey() {
        cache.put("one", week, "weekly", "v1", 12)
        cache.put("one", month, "monthly", null, 20)
        cache.put("two", week, "different", "v2", 10)
        cache.close()
        val next = MobileCache(context)
        assertEquals(MobileCache.Entry("weekly", "v1", 12), next.read("one", week))
        assertEquals(MobileCache.Entry("monthly", null, 20), next.read("one", month))
        assertEquals("different", next.read("two", week)?.payload)
        assertNull(next.read("two", month))
        next.remove("one", week)
        assertNull(cache.read("one", week))
        assertNotNull(cache.read("two", week))
        assertNotNull(cache.read("one", month))
        cache.clear()
        assertNull(next.read("one", month))
        assertNull(next.read("two", week))
    }

    @Test fun validationRetainsPayloadWithoutCreatingAnEmptyEntry() {
        cache.touch("one", week, "test", 1)
        assertNull(cache.read("one", week))
        cache.put("one", week, "data", "v1", 3)
        cache.touch("one", week, null, 6)
        assertEquals(MobileCache.Entry("data", "v1", 6), cache.read("one", week))
        cache.touch("one", week, "v2", 8)
        assertEquals(MobileCache.Entry("data", "v2", 8), cache.read("one", week))
    }

    @Test fun failedReplacementKeepsPreviousPartsAndAllowsNextWrite() {
        cache.put("one", week, "original", "v1", 1)
        val file = context.getDatabasePath("knowme_mobile_cache.db")
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            // Fail after the old entry has been replaced and the first new part inserted.
            db.execSQL("""CREATE TRIGGER fail_second_part BEFORE INSERT ON parts
                WHEN NEW.part_no = 1 BEGIN SELECT RAISE(ABORT, 'test write error'); END""")
            try {
                cache.put("one", week, "x".repeat(300_000), "v2", 2)
            } finally {
                db.execSQL("DROP TRIGGER fail_second_part")
            }
        }
        assertEquals(MobileCache.Entry("original", "v1", 1), cache.read("one", week))
        cache.put("one", week, "updated", "v3", 3)
        assertEquals(MobileCache.Entry("updated", "v3", 3), cache.read("one", week))
    }

    @Test fun deletingRoutesAlsoForgetsMixedTimelinesAndLeavesHealthAlone() {
        val routeKeys = listOf(timeline, "dates", "history/2026-12-20", "history/2026-12-20?days=7")
        for (key in routeKeys + listOf(week, "health/dates")) {
            cache.put("one", key, "data", null, 1)
            cache.put("two", key, "data", null, 1)
        }
        cache.clearRoutes()
        for (account in listOf("one", "two")) {
            for (key in routeKeys) assertNull(cache.read(account, key))
            assertNotNull(cache.read(account, week))
            assertNotNull(cache.read(account, "health/dates"))
        }
        cache.clearAccount("one")
        assertNull(cache.read("one", "health/dates"))
        assertNull(cache.read("one", week))
        assertNotNull(cache.read("two", "health/dates"))
        assertNotNull(cache.read("two", week))
        assertEquals(2L, partCount())
    }

    @Test fun bigUnicodeDaySpansCursorWindowsAndCanBeReplaced() {
        val body = "手机端".repeat(260_000)
        cache.put("one", timeline, body, "long", 1)
        assertEquals(body, cache.read("one", timeline)?.payload)
        cache.put("one", timeline, "smaller", null, 2)
        assertEquals(MobileCache.Entry("smaller", null, 2), cache.read("one", timeline))
        assertEquals(1L, partCount())
        cache.clear()
        assertEquals(0L, partCount())
    }

    @Test fun entryLimitUsesValidationTimeAcrossAccounts() {
        val small = MobileCache(context, maxEntries = 2)
        small.put("one", week, "a", null, 1)
        small.put("two", month, "b", null, 2)
        small.touch("one", week, null, 3)
        small.put("three", timeline, "c", null, 4)
        assertNull(small.read("two", month))
        assertEquals("a", small.read("one", week)?.payload)
        assertEquals("c", small.read("three", timeline)?.payload)
        assertEquals(2L, partCount())
    }

    @Test fun byteLimitUsesUtf8AndOversizeWritesPreservePriorData() {
        val small = MobileCache(context, maxBytes = 8)
        small.put("one", week, "周", null, 1)
        small.put("one", month, "月", null, 2)
        small.put("one", timeline, "日", null, 3)
        assertNull(small.read("one", week))
        assertEquals("月", small.read("one", month)?.payload)
        small.put("one", timeline, "正文过大", null, 4)
        assertEquals("日", small.read("one", timeline)?.payload)
        assertEquals(2L, partCount())
    }

    private fun partCount(): Long {
        val file = context.getDatabasePath("knowme_mobile_cache.db")
        return SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.compileStatement("SELECT count(*) FROM parts").use { it.simpleQueryForLong() }
        }
    }
}
