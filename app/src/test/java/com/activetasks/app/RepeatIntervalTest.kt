// Copyright (c) 2026 Vern McGeorge. All rights reserved.
package com.activetasks.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class RepeatIntervalTest {
    private val zone = ZoneId.of("America/New_York")

    private fun ms(year: Int, month: Int, day: Int, hour: Int, minute: Int = 0): Long =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, zone).toInstant().toEpochMilli()

    @Test
    fun repeatDate_addsDaysWeeksAndCalendarMonths() {
        val start = LocalDate.of(2026, 1, 31)
        assertEquals(LocalDate.of(2026, 2, 2), repeatDate(start, 2, RepeatUnit.DAYS))
        assertEquals(LocalDate.of(2026, 2, 7), repeatDate(start, 1, RepeatUnit.WEEKS))
        assertEquals("Jan 31 + 1 month clamps to the end of February", LocalDate.of(2026, 2, 28), repeatDate(start, 1, RepeatUnit.MONTHS))
    }

    @Test
    fun repeatDate_treatsAnAmountBelowOneAsOne() {
        assertEquals(LocalDate.of(2026, 3, 2), repeatDate(LocalDate.of(2026, 3, 1), 0, RepeatUnit.DAYS))
    }

    @Test
    fun repeatAtMicros_isLocalMidnightOfTheTargetDay_whateverTheTimeOfCompletion() {
        val at2pm = repeatAtMicros(ms(2026, 12, 6, 14), 1, RepeatUnit.WEEKS, zone)
        val at1am = repeatAtMicros(ms(2026, 12, 6, 1), 1, RepeatUnit.WEEKS, zone)
        val expected = ZonedDateTime.of(2026, 12, 13, 0, 0, 0, 0, zone).toInstant().toEpochMilli() * 1_000L
        assertEquals(expected, at2pm)
        assertEquals(expected, at1am)
    }

    @Test
    fun repeatAtMicros_isInMicrosecondsNotMilliseconds() {
        val value = repeatAtMicros(ms(2026, 12, 6, 14), 1, RepeatUnit.DAYS, zone)
        // ~1.8e15 for a date in 2026; a milliseconds value would be ~1.8e12.
        assertTrue(value > 1_000_000_000_000_000L)
        assertTrue(value < 9_007_199_254_740_992L) // exact in a double, which Sheets and JavaScript use
    }

    @Test
    fun isDueNow_isTrueForNoDateAndFromTheStartOfTheDayOn() {
        val repeatAt = repeatAtMicros(ms(2026, 12, 6, 14), 1, RepeatUnit.DAYS, zone)
        assertTrue(isDueNow(null, ms(2026, 12, 6, 14)))
        assertFalse("the evening before", isDueNow(repeatAt, ms(2026, 12, 6, 23, 59)))
        assertTrue("midnight itself", isDueNow(repeatAt, ms(2026, 12, 7, 0)))
        assertTrue("any time that day", isDueNow(repeatAt, ms(2026, 12, 7, 15)))
    }

    @Test
    fun dueItems_leavesOutOnlyItemsWhoseRepeatDateHasNotArrived() {
        val now = ms(2026, 12, 6, 14)
        val later = repeatAtMicros(now, 3, RepeatUnit.DAYS, zone)
        val items = listOf(
            ToDoItem(id = "a", description = "A", list = "L"),
            ToDoItem(id = "b", description = "B", list = "L", repeatAtMicros = later),
            ToDoItem(id = "c", description = "C", list = "L", repeatAtMicros = 1L)
        )
        assertEquals(listOf("a", "c"), dueItems(items, now).map { it.id })
    }

    @Test
    fun repeatAtMicros_roundTripsThroughItemAndPendingJson() {
        val item = ToDoItem(id = "a", description = "A", list = "L", repeatAtMicros = 1_790_000_000_000_000L)
        assertEquals(1_790_000_000_000_000L, readToDoItems(writeToDoItems(listOf(item))).single().repeatAtMicros)
        assertNull(readToDoItems(writeToDoItems(listOf(item.copy(repeatAtMicros = null)))).single().repeatAtMicros)

        val change = PendingChange(PendingOp.SET_REPEAT, "a", "L", "A", "t-1", 0.4f, 0.6f, repeatAtMicros = 1_790_000_000_000_000L)
        assertEquals(change.copy(queuedAtEpochMs = 0L).repeatAtMicros, readPendingChanges(writePendingChanges(listOf(change))).single().repeatAtMicros)
    }

    @Test
    fun setRepeat_isNotACompletion_andReplacesAnUnsentPriorityChange() {
        val priority = PendingChange(PendingOp.SET_PRIORITY, "a", "L", "A", "t-1", 0.1f, 0.1f)
        val repeat = PendingChange(PendingOp.SET_REPEAT, "a", "L", "A", "t-1", 0.8f, 0.8f, repeatAtMicros = 5L)
        assertFalse(repeat.isCompletion)
        assertEquals(listOf(repeat), enqueuePendingChange(listOf(priority), repeat))
    }

    @Test
    fun aLaterPriorityChange_doesNotEraseAnUnsentRepeatDate() {
        val repeat = PendingChange(PendingOp.SET_REPEAT, "a", "L", "A", "t-1", 0.8f, 0.8f, repeatAtMicros = 5L)
        val priority = PendingChange(PendingOp.SET_PRIORITY, "a", "L", "A", "t-1", 0.2f, 0.2f)
        assertEquals(listOf(repeat, priority), enqueuePendingChange(listOf(repeat), priority))
    }

    @Test
    fun reconcileWithSheet_laysAnUnsentRepeatOverTheSheetsOlderRead() {
        val sheet = ToDoItem(id = "sheet-t-1", description = "A", list = "L", taskId = "t-1", importance = 0.1f, urgency = 0.1f)
        val local = sheet.copy(progress = 40)
        val pending = listOf(
            PendingChange(PendingOp.SET_REPEAT, "sheet-t-1", "L", "A", "t-1", 0.9f, 0.7f, repeatAtMicros = 77L)
        )
        val result = reconcileWithSheet(listOf(sheet), listOf(local), pending).single()
        assertEquals(0.9f, result.importance)
        assertEquals(0.7f, result.urgency)
        assertEquals(77L, result.repeatAtMicros)
    }

    @Test
    fun toDoItemsFromReferredRows_carriesTheSheetsRepeatDate() {
        val csv = "Enabled,Description,Link,Task ID\nTRUE,Do it,,t-1\n"
        val items = toDoItemsFromReferredRows(csv, "L", mapOf("id:t-1" to SheetPriority(0.5f, 0.5f, repeatAtMicros = 99L)))
        assertEquals(99L, items.single().repeatAtMicros)
    }

    @Test
    fun sendPendingChange_dropsAChangeWithNoTaskId_insteadOfGuessingARow() {
        val change = PendingChange(PendingOp.SET_REPEAT, "a", "L", "A", taskId = null)
        assertEquals(SheetWriteOutcome.RowNotFound, sendPendingChange("https://script.google.com/macros/s/x/exec", change))
    }

    @Test
    fun parseWriteOutcome_treatsTheStructuredNoSuchRowCodeAsRowNotFound() {
        assertEquals(
            SheetWriteOutcome.RowNotFound,
            parseWriteOutcome(200, """{"ok":false,"error":"whatever wording","code":"no_such_row"}""")
        )
    }

    @Test
    fun setRepeat_toMicroTasking_isACompletion_andStaysGoneAcrossAStaleSync() {
        val sent = PendingChange(PendingOp.SET_REPEAT, "sheet-t-1", "L", "A", "t-1", 0.5f, 0.5f, repeatAtMicros = 5L, owner = OWNER_MICROTASKING)
        val kept = sent.copy(owner = OWNER_ACTIVETASKS)
        assertTrue(sent.isCompletion)
        assertFalse(kept.isCompletion)
        val staleRead = ToDoItem(id = "sheet-t-1", description = "A", list = "L", taskId = "t-1")
        assertTrue(reconcileWithSheet(listOf(staleRead), listOf(staleRead), listOf(sent)).isEmpty())
        assertEquals(1, reconcileWithSheet(listOf(staleRead), listOf(staleRead), listOf(kept)).size)
    }

    @Test
    fun pendingChange_ownerRoundTripsThroughJson() {
        val change = PendingChange(PendingOp.SET_REPEAT, "a", "L", "A", "t-1", owner = OWNER_MICROTASKING)
        assertEquals(OWNER_MICROTASKING, readPendingChanges(writePendingChanges(listOf(change))).single().owner)
        assertNull(readPendingChanges(writePendingChanges(listOf(change.copy(owner = null)))).single().owner)
    }
}
