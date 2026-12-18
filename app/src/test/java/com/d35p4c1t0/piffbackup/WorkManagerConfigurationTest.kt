package com.d35p4c1t0.piffbackup

import androidx.work.Configuration
import com.d35p4c1t0.piffbackup.scheduling.BackupScheduler
import org.junit.Assert.assertFalse
import org.junit.Test

class WorkManagerConfigurationTest {
    @Test
    fun workManagerAcceptsRangeAndLeavesManualJobIdFree() {
        val min = PiffBackupApp.WORK_MANAGER_JOB_ID_MIN
        val max = PiffBackupApp.WORK_MANAGER_JOB_ID_MAX
        Configuration.Builder().setJobSchedulerJobIdRange(min, max)
        assertFalse(BackupScheduler.NATIVE_JOB_ID in min..max)
    }
}
