package com.personal.bebesync.domain.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.DayOfWeek
import java.time.ZoneId
import java.time.ZonedDateTime

class ScheduleCalculatorTest {
    private val zone = ZoneId.of("UTC")

    private fun at(value: String) = ZonedDateTime.parse(value).withZoneSameInstant(zone)

    @Test
    fun weekdayBeforeDefaultTime_shouldTriggerSameDay() {
        val result = ScheduleCalculator.computeNextTrigger(
            at("2024-01-15T21:59:00Z"),
            ScheduleCalculator.DEFAULT_DAYS,
            ScheduleCalculator.DEFAULT_HOUR,
            ScheduleCalculator.DEFAULT_MINUTE,
        )
        assertEquals(at("2024-01-15T22:00:00Z"), result)
    }

    @Test
    fun exactSelectedTime_shouldTriggerNextDayNotSameInstant() {
        val result = ScheduleCalculator.computeNextTrigger(
            at("2024-01-15T22:00:00Z"),
            ScheduleCalculator.DEFAULT_DAYS,
            22,
            0,
        )
        assertEquals(at("2024-01-16T22:00:00Z"), result)
    }

    @Test
    fun fridayExactTime_shouldSkipWeekend() {
        val result = ScheduleCalculator.computeNextTrigger(
            at("2024-01-19T22:00:00Z"),
            ScheduleCalculator.DEFAULT_DAYS,
            22,
            0,
        )
        assertEquals(at("2024-01-22T22:00:00Z"), result)
    }

    @Test
    fun singleSelectedDay_shouldWrapAfterSevenDays() {
        val result = ScheduleCalculator.computeNextTrigger(
            at("2024-01-15T22:00:00Z"),
            setOf(DayOfWeek.MONDAY),
            22,
            0,
        )
        assertEquals(at("2024-01-22T22:00:00Z"), result)
    }

    @Test
    fun invalidSchedule_shouldReturnNull() {
        val now = at("2024-01-15T21:59:00Z")
        assertNull(ScheduleCalculator.computeNextTrigger(now, emptySet(), 22, 0))
        assertNull(ScheduleCalculator.computeNextTrigger(now, ScheduleCalculator.DEFAULT_DAYS, 24, 0))
        assertNull(ScheduleCalculator.computeNextTrigger(now, ScheduleCalculator.DEFAULT_DAYS, 22, 60))
        assertNull(ScheduleCalculator.computeNextTriggerMillis(now.toInstant().toEpochMilli(), emptySet(), 22, 0, zone))
    }

    @Test
    fun millisCalculator_shouldIgnoreInvalidIsoDays() {
        val now = at("2024-01-15T21:59:00Z").toInstant().toEpochMilli()
        val result = ScheduleCalculator.computeNextTriggerMillis(
            now,
            setOf(0, 1, 8),
            22,
            0,
            zone,
        )
        assertEquals(at("2024-01-15T22:00:00Z").toInstant().toEpochMilli(), result)
    }
}
