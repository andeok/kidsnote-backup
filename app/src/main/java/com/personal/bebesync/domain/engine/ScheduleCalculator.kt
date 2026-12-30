package com.personal.bebesync.domain.engine

import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/** Pure Kotlin weekday and time calculations for automatic backups. */
object ScheduleCalculator {
    val DEFAULT_DAYS: Set<DayOfWeek> = setOf(
        DayOfWeek.MONDAY,
        DayOfWeek.TUESDAY,
        DayOfWeek.WEDNESDAY,
        DayOfWeek.THURSDAY,
        DayOfWeek.FRIDAY,
    )
    const val DEFAULT_HOUR: Int = 22
    const val DEFAULT_MINUTE: Int = 0

    fun computeNextTrigger(
        now: ZonedDateTime,
        selectedDays: Set<DayOfWeek>,
        hour: Int,
        minute: Int,
    ): ZonedDateTime? {
        if (selectedDays.isEmpty() || hour !in 0..23 || minute !in 0..59) return null

        for (offset in 0L..7L) {
            val candidate = now.toLocalDate()
                .plusDays(offset)
                .atTime(hour, minute)
                .atZone(now.zone)
            if (candidate.dayOfWeek in selectedDays && candidate.isAfter(now)) return candidate
        }
        return null
    }

    fun computeNextTriggerMillis(
        nowMillis: Long,
        selectedIsoDays: Set<Int>,
        hour: Int,
        minute: Int,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Long? {
        val selectedDays = selectedIsoDays
            .filter { it in 1..7 }
            .mapTo(mutableSetOf()) { DayOfWeek.of(it) }
        if (selectedDays.isEmpty()) return null
        val now = Instant.ofEpochMilli(nowMillis).atZone(zoneId)
        return computeNextTrigger(now, selectedDays, hour, minute)
            ?.toInstant()
            ?.toEpochMilli()
    }
}
