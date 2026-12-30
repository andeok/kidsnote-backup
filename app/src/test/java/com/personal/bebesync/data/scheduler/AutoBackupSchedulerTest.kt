package com.personal.bebesync.data.scheduler

import android.app.AlarmManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.personal.bebesync.data.settings.UserSettings
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.ZonedDateTime

@RunWith(RobolectricTestRunner::class)
class AutoBackupSchedulerTest {
    private lateinit var context: Context
    private lateinit var scheduler: AutoBackupScheduler
    private lateinit var alarmManager: AlarmManager
    private val nowMillis = ZonedDateTime.parse("2024-01-15T21:59:00Z").toInstant().toEpochMilli()

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        scheduler = AutoBackupScheduler(context)
        alarmManager = context.getSystemService(AlarmManager::class.java)
    }

    @Config(sdk = [29])
    @Test
    fun api29_shouldRegisterAndCancelAlarm() {
        val settings = enabledSettings()

        assertNotNull(scheduler.scheduleNext(settings, nowMillis))
        val alarmsBeforeCancel = shadowOf(alarmManager).scheduledAlarms.size
        assertTrue(alarmsBeforeCancel > 0)

        assertNull(scheduler.scheduleNext(settings.copy(autoBackupEnabled = false), nowMillis))
        assertTrue(shadowOf(alarmManager).scheduledAlarms.size < alarmsBeforeCancel)
        assertNull(scheduler.scheduleNext(settings.copy(autoBackupDays = emptySet()), nowMillis))
    }

    @Config(sdk = [31])
    @Test
    fun api31_shouldRegisterAndCancelAlarmWithoutExactAlarmPermission() {
        val settings = enabledSettings()

        assertNotNull(scheduler.scheduleNext(settings, nowMillis))
        val alarmsBeforeCancel = shadowOf(alarmManager).scheduledAlarms.size
        assertTrue(alarmsBeforeCancel > 0)

        assertNull(scheduler.scheduleNext(settings.copy(autoBackupEnabled = false), nowMillis))
        assertTrue(shadowOf(alarmManager).scheduledAlarms.size < alarmsBeforeCancel)
    }

    private fun enabledSettings() = UserSettings(
        autoBackupEnabled = true,
        autoBackupDays = setOf(1, 2, 3, 4, 5),
        autoBackupHour = 22,
        autoBackupMinute = 0,
    )
}
