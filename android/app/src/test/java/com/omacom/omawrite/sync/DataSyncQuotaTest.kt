package com.omacom.omawrite.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DataSyncQuotaTest {

    @Test
    fun restartDelayBacksOffExponentiallyAndCapsAtSixHours() {
        assertEquals(30L * 60 * 1000, DataSyncQuota.nextRestartDelayMs(1))
        assertEquals(60L * 60 * 1000, DataSyncQuota.nextRestartDelayMs(2))
        assertEquals(2L * 60 * 60 * 1000, DataSyncQuota.nextRestartDelayMs(3))
        assertEquals(4L * 60 * 60 * 1000, DataSyncQuota.nextRestartDelayMs(4))
        assertEquals(6L * 60 * 60 * 1000, DataSyncQuota.nextRestartDelayMs(5))
        assertEquals(6L * 60 * 60 * 1000, DataSyncQuota.nextRestartDelayMs(99))
    }

    @Test
    fun zeroOrNegativeTimeoutsStillUseBaseDelay() {
        assertEquals(DataSyncQuota.BASE_RESTART_DELAY_MS, DataSyncQuota.nextRestartDelayMs(0))
        assertEquals(DataSyncQuota.BASE_RESTART_DELAY_MS, DataSyncQuota.nextRestartDelayMs(-5))
    }

    @Test
    fun canRestartFgsOnlyAtOrAfterDeadline() {
        val now = 1_000_000L
        val deadline = DataSyncQuota.nextRestartAtMs(now, 1)
        assertEquals(now + DataSyncQuota.BASE_RESTART_DELAY_MS, deadline)
        assertFalse(DataSyncQuota.canRestartFgs(now, deadline))
        assertFalse(DataSyncQuota.canRestartFgs(deadline - 1, deadline))
        assertTrue(DataSyncQuota.canRestartFgs(deadline, deadline))
        assertTrue(DataSyncQuota.canRestartFgs(deadline + 1, deadline))
    }
}
