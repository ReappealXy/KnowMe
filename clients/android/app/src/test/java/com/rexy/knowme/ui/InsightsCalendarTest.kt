package com.rexy.knowme.ui

import android.widget.Button
import android.widget.TextView
import androidx.core.view.descendants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w360dp-h800dp-mdpi")
class InsightsCalendarTest {
    @Test fun markedDatesShowDotsAndSelectTheExactLocalDate() {
        val marked = setOf(LocalDate.of(2026, 12, 19), LocalDate.of(2026, 12, 23))
        var selected: LocalDate? = null
        val view = showRecordCalendar(RuntimeEnvironment.getApplication(), LocalDate.of(2026, 12, 23), marked) {
            selected = it
        }
        val labels = view.descendants.filterIsInstance<TextView>().map { it.text.toString() }
        assertTrue(labels.any { it.contains("19") && it.contains("•") })
        assertTrue(labels.any { it.contains("23") && it.contains("•") })
        view.descendants.filterIsInstance<Button>().first { it.text.toString().startsWith("19") }.performClick()
        assertEquals(LocalDate.of(2026, 12, 19), selected)
    }

    @Test fun calendarRendersEveryDayOfTheMonth() {
        val view = showRecordCalendar(RuntimeEnvironment.getApplication(), LocalDate.of(2026, 2, 1), emptySet()) {}
        val labels = view.descendants.filterIsInstance<Button>().map { it.text.toString() }
        assertTrue(labels.any { it == "1" })
        assertTrue(labels.any { it == "28" })
    }
}
