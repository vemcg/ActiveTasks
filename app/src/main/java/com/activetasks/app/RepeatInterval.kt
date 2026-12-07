// Copyright (c) 2026 Vern McGeorge. All rights reserved.
package com.activetasks.app

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * "Show me this again in N days/weeks/months" - the repeat date a task gets when it is completed
 * for now (SPEC.md "Ownership and repeat date"). Identical in MicroTasking's `RepeatInterval.kt`;
 * change them in step.
 *
 * The date is stored on the Sheet as a number of **microseconds since the epoch** at **local
 * midnight (00:00) of the day the task should come back**, so a task completed at 2 PM with "in a
 * week" is due from the start of that day, not 2 PM. Due means `now >= repeatAt`.
 */
enum class RepeatUnit(val label: String) {
    DAYS("Days"),
    WEEKS("Weeks"),
    MONTHS("Months")
}

/**
 * The target day [amount] [unit]s after [today] (months are calendar months: Jan 31 + 1 month is
 * Feb 28/29). [amount] below 1 counts as 1.
 */
fun repeatDate(today: LocalDate, amount: Int, unit: RepeatUnit): LocalDate {
    val n = amount.coerceAtLeast(1).toLong()
    return when (unit) {
        RepeatUnit.DAYS -> today.plusDays(n)
        RepeatUnit.WEEKS -> today.plusWeeks(n)
        RepeatUnit.MONTHS -> today.plusMonths(n)
    }
}

/** Microseconds since the epoch at 00:00 local time on [date] in [zone]. */
fun startOfDayMicros(date: LocalDate, zone: ZoneId = ZoneId.systemDefault()): Long {
    val start: Instant = date.atStartOfDay(zone).toInstant()
    return start.epochSecond * 1_000_000L + start.nano / 1_000L
}

/** The value to store for "again in [amount] [unit]s", counted from the day of [nowEpochMs]. */
fun repeatAtMicros(
    nowEpochMs: Long,
    amount: Int,
    unit: RepeatUnit,
    zone: ZoneId = ZoneId.systemDefault()
): Long {
    val today = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()
    return startOfDayMicros(repeatDate(today, amount, unit), zone)
}

/** True when a task with this repeat date may be shown at [nowEpochMs]: no repeat date, or it has arrived. */
fun isDueNow(repeatAtMicros: Long?, nowEpochMs: Long): Boolean =
    repeatAtMicros == null || nowEpochMs * 1_000L >= repeatAtMicros
