package com.d35p4c1t0.piffbackup

import android.content.Context
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.d35p4c1t0.piffbackup.backup.BackupMapping
import com.d35p4c1t0.piffbackup.backup.CanonicalLocalRoot
import com.d35p4c1t0.piffbackup.backup.RemoteRelativePath
import com.d35p4c1t0.piffbackup.data.DurableBackupStore
import com.d35p4c1t0.piffbackup.data.DurableConfigurationStore
import com.d35p4c1t0.piffbackup.data.EpochMillisClock
import com.d35p4c1t0.piffbackup.data.FolderMappingInput
import com.d35p4c1t0.piffbackup.data.MappingModeValue
import com.d35p4c1t0.piffbackup.data.PendingJobStatusValue
import com.d35p4c1t0.piffbackup.data.PendingRootStatusValue
import com.d35p4c1t0.piffbackup.data.PiffBackupDatabase
import com.d35p4c1t0.piffbackup.data.RootExecutionOutcome
import com.d35p4c1t0.piffbackup.data.StorageBoxProfileInput
import com.d35p4c1t0.piffbackup.media.MediaGenerationWindow
import com.d35p4c1t0.piffbackup.media.MediaPlanningResult
import com.d35p4c1t0.piffbackup.media.MediaStoreCheckpoint
import com.d35p4c1t0.piffbackup.media.MediaStoreMapping
import com.d35p4c1t0.piffbackup.media.MediaStoreSnapshot
import com.d35p4c1t0.piffbackup.media.PlannedMediaTransfer
import com.d35p4c1t0.piffbackup.scheduling.BackupScheduler
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class RoomDurabilityInstrumentedTest {
    @Test
    fun checkingAndVerifyingOneFolderCannotClaimUploadsOrWholeProfileVerification() = withFixture { fixture ->
        fixture.store.recordCheck(PROFILE_ID)
        val checked = requireNotNull(fixture.store.health(PROFILE_ID)?.lastCheckedAtEpochMillis)
        fixture.store.recordVerification(PROFILE_ID, "VERIFY_SAMPLE", MAPPING_CAMERA)
        fixture.reopenDatabase()
        val health = requireNotNull(fixture.store.health(PROFILE_ID))
        assertEquals(checked, health.lastCheckedAtEpochMillis)
        assertTrue(requireNotNull(health.lastVerifiedAtEpochMillis) > checked)
        assertEquals("VERIFY_SAMPLE", health.verificationScope)
        val dao = fixture.database.dao()
        assertEquals(health.lastVerifiedAtEpochMillis, dao.folderHealth(MAPPING_CAMERA)?.lastVerifiedAtEpochMillis)
        assertNull(dao.folderHealth(MAPPING_MOVIES)?.lastVerifiedAtEpochMillis)
        assertEquals(checked, dao.folderHealth(MAPPING_MOVIES)?.lastCheckedAtEpochMillis)
        assertNull(fixture.store.latestSuccessfulRun(PROFILE_ID))
        assertEquals(10L, fixture.store.checkpointForPlanning(PROFILE_ID, VOLUME)?.successfulGeneration)
    }

    @Test
    fun manualBackupCanStartPauseAndResumeAfterReopen() = withFixture { fixture ->
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PiffBackupApp
        app.awaitReady()
        // The system can dispatch immediately. Keep the synthetic job in the fixture DB
        // so the app worker cannot perform a real transfer.
        val pending = fixture.createPendingJob()
        val paths = pending.roots.map { it.fileListPath }
        val id = pending.job.id
        val executor = app.backupExecutor
        ActivityScenario.launch(MainActivity::class.java).use {
            // Android 14+ requires a visible activity for a user-initiated transfer.
            var scheduler = BackupScheduler(app, fixture.store, executor)
            try {
                assertTrue(scheduler.schedule(id, pending.job.totalBytes))
                assertEquals(PendingJobStatusValue.QUEUED, fixture.store.pendingJob(id)?.job?.status)
                scheduler.pause(id)
                assertTrue(executor.wasExplicitlyPaused(id))
                fixture.reopenDatabase()
                scheduler = BackupScheduler(app, fixture.store, executor)
                val recovered = fixture.store.recoverOnLaunch().single()
                assertEquals(PendingJobStatusValue.PAUSED, recovered.job.status)
                assertTrue(scheduler.schedule(id, recovered.job.totalBytes))
                assertFalse(executor.wasExplicitlyPaused(id))
                val resumed = requireNotNull(fixture.store.pendingJob(id))
                assertEquals(PendingJobStatusValue.QUEUED, resumed.job.status)
                assertEquals(paths, resumed.roots.map { root -> root.fileListPath })
                assertTrue(paths.all { path -> File(path).isFile })
                assertEquals(10L, fixture.store.checkpointForPlanning(PROFILE_ID, VOLUME)?.successfulGeneration)
            } finally {
                scheduler.pause(id)
                executor.clearStop(id)
            }
        }
    }

    @Test
    fun systemStopRetainsRetriesAndSuccessfulRootResetsBudgetForNextFolder() = withFixture { fixture ->
        val store = fixture.store
        val id = fixture.createPendingJob().job.id
        store.beginAttempt(id)
        store.markRootRunning(id, MAPPING_CAMERA)
        store.markInterrupted(id, paused = false)
        val stopped = requireNotNull(store.pendingJob(id))
        assertEquals(PendingJobStatusValue.RETRYABLE, stopped.job.status)
        assertEquals(1, stopped.job.attempts)
        store.beginAttempt(id)
        store.markRootRunning(id, MAPPING_CAMERA)
        val retry = store.recordRootOutcome(id, MAPPING_CAMERA, RootExecutionOutcome.RETRYABLE_FAILURE,
            0, 0, 30)
        assertEquals(2, retry.job.attempts)
        store.beginAttempt(id)
        store.markRootRunning(id, MAPPING_CAMERA)
        val next = store.recordRootOutcome(id, MAPPING_CAMERA, RootExecutionOutcome.SUCCESS,
            2, 20, 0, uploadedFiles = 1, uploadedBytes = 7)
        assertEquals(0, next.job.attempts)
        store.markRootRunning(id, MAPPING_MOVIES)
        store.recordRootOutcome(id, MAPPING_MOVIES, RootExecutionOutcome.SUCCESS,
            1, 30, 0, uploadedFiles = 0, uploadedBytes = 0)
        val history = store.history(PROFILE_ID).single()
        assertEquals(3L, history.discoveredFiles)
        assertEquals(1L, history.uploadedFiles)
        assertEquals(7L, history.uploadedBytes)
    }

    @Test
    fun successfulReconciliationRetiresOldFailureAndCleansOnlyItsArtifacts() = withFixture { fixture ->
        val failed = fixture.createPendingJob()
        fixture.store.failJob(failed.job.id, "EXECUTION_FAILED")
        assertEquals(failed.job.id, fixture.store.latestProblemJob(PROFILE_ID)?.id)
        fixture.store.completeInitialAdoption("recheck", PROFILE_ID, failed.job.configurationRevision,
            MediaStoreCheckpoint(VOLUME, "v1", 25L), 1L, 3L, 0L, 0L)
        fixture.reopenDatabase()
        assertNull(fixture.store.latestProblemJob(PROFILE_ID))
        assertEquals(1, fixture.store.cleanupSucceededJobs())
        assertTrue(failed.roots.none { File(it.fileListPath).exists() })
        assertTrue(fixture.work.resolve("unrelated.keep").isFile)
        assertEquals(25L, fixture.store.checkpointForPlanning(PROFILE_ID, VOLUME)?.successfulGeneration)
    }

    @Test
    fun staleCompletionCannotOverwriteANewerCheckpoint() = withFixture { fixture ->
        val id = fixture.createPendingJob().job.id
        val dao = fixture.database.dao()
        val original = requireNotNull(dao.checkpoint(PROFILE_ID, VOLUME))
        dao.upsertCheckpoint(original.copy(successfulGeneration = 30L))
        for (mapping in listOf(MAPPING_CAMERA, MAPPING_MOVIES)) {
            fixture.store.markRootRunning(id, mapping)
            fixture.store.recordRootOutcome(id, mapping, RootExecutionOutcome.SUCCESS, 0, 0, 0)
        }
        assertEquals(PendingJobStatusValue.NEEDS_RECONCILIATION, fixture.store.pendingJob(id)?.job?.status)
        assertEquals(30L, fixture.store.checkpointForPlanning(PROFILE_ID, VOLUME)?.successfulGeneration)
        assertTrue(fixture.store.history(PROFILE_ID).isEmpty())
    }

    @Test
    fun runningJobSurvivesDatabaseReopenAndBecomesRetryable() = withFixture { fixture ->
        val pending = fixture.createPendingJob()
        fixture.store.markRootRunning(pending.job.id, MAPPING_CAMERA)
        fixture.reopenDatabase()

        val recovered = fixture.store.recoverOnLaunch()

        assertEquals(1, recovered.size)
        assertEquals(PendingJobStatusValue.RETRYABLE, recovered.single().job.status)
        assertEquals(PendingRootStatusValue.RETRYABLE, recovered.single().roots.first().status)
        assertEquals(10L, recovered.single().job.previousGeneration)
        assertEquals(20L, recovered.single().job.targetGeneration)
        assertTrue(File(recovered.single().roots.first().fileListPath).isFile)
    }

    @Test
    fun checkpointAdvancesOnlyAfterEveryRootSucceedsAndCleanupIsExact() = withFixture { fixture ->
        val pending = fixture.createPendingJob()
        fixture.store.markRootRunning(pending.job.id, MAPPING_CAMERA)
        fixture.store.recordRootOutcome(
            pending.job.id,
            MAPPING_CAMERA,
            RootExecutionOutcome.SUCCESS,
            completedFiles = 2L,
            completedBytes = 20L,
            rsyncExitCode = 0,
        )
        assertEquals(10L, fixture.store.checkpointForPlanning(PROFILE_ID, VOLUME)?.successfulGeneration)

        fixture.store.markRootRunning(pending.job.id, MAPPING_MOVIES)
        val completed = fixture.store.recordRootOutcome(
            pending.job.id,
            MAPPING_MOVIES,
            RootExecutionOutcome.SUCCESS,
            completedFiles = 1L,
            completedBytes = 30L,
            rsyncExitCode = 0,
        )

        assertEquals(PendingJobStatusValue.SUCCEEDED, completed.job.status)
        assertEquals(20L, fixture.store.checkpointForPlanning(PROFILE_ID, VOLUME)?.successfulGeneration)
        assertEquals(1, fixture.database.dao().backupRuns().size)
        assertEquals(completed.job.id, fixture.store.latestSuccessfulRun(PROFILE_ID)?.id)
        val listPaths = completed.roots.map { File(it.fileListPath) }
        assertTrue(listPaths.all { it.exists() })

        assertEquals(1, fixture.store.cleanupSucceededJobs())
        assertTrue(listPaths.none { it.exists() })
        assertNull(fixture.store.pendingJob(pending.job.id))
        assertEquals(1, fixture.database.dao().backupRuns().size)
        assertTrue(fixture.work.resolve("unrelated.keep").isFile)
    }

    @Test
    fun cancelledRootRetainsCheckpointAndPendingWindow() = withFixture { fixture ->
        val pending = fixture.createPendingJob()
        fixture.store.beginAttempt(pending.job.id)
        fixture.store.markRootRunning(pending.job.id, MAPPING_CAMERA)

        val paused = fixture.store.recordRootOutcome(
            pending.job.id,
            MAPPING_CAMERA,
            RootExecutionOutcome.CANCELLED,
            completedFiles = 1L,
            completedBytes = 5L,
            rsyncExitCode = 20,
            sanitizedErrorCode = "USER_CANCELLED",
        )

        assertEquals(PendingJobStatusValue.PAUSED, paused.job.status)
        assertEquals(0, paused.job.attempts)
        assertEquals(10L, fixture.store.checkpointForPlanning(PROFILE_ID, VOLUME)?.successfulGeneration)
        assertEquals(10L, paused.job.previousGeneration)
        assertEquals(20L, paused.job.targetGeneration)
        assertTrue(paused.roots.all { File(it.fileListPath).exists() })
    }

    @Test
    fun missingPendingFileListRequiresReconciliationAfterRestart() = withFixture { fixture ->
        val pending = fixture.createPendingJob()
        File(pending.roots.first().fileListPath).delete()
        fixture.reopenDatabase()

        assertTrue(fixture.store.recoverOnLaunch().isEmpty())
        val invalid = fixture.store.pendingJob(pending.job.id)
        assertEquals(PendingJobStatusValue.NEEDS_RECONCILIATION, invalid?.job?.status)
        assertEquals("FILE_LIST_MISSING", invalid?.job?.sanitizedErrorCode)
        assertEquals(10L, fixture.store.checkpointForPlanning(PROFILE_ID, VOLUME)?.successfulGeneration)
    }

    @Test
    fun mappingsCannotChangeWhilePendingWorkExists() = withFixture { fixture ->
        fixture.createPendingJob()
        var rejected = false
        try {
            fixture.configuration.replaceMappings(PROFILE_ID, fixture.mappingInputs())
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)
        assertFalse(fixture.database.dao().activeJobs().isEmpty())
    }

    private fun withFixture(block: suspend (Fixture) -> Unit) = runBlocking {
        val fixture = Fixture(InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            fixture.initialize()
            block(fixture)
        } finally {
            fixture.close()
        }
    }

    @Test fun selectionPolicyAndInvalidatedCheckpointSurviveReopenTogether() = withFixture { fixture ->
        val before = requireNotNull(fixture.configuration.profile(PROFILE_ID)).configurationRevision
        fixture.configuration.updateSelectionPolicy(com.d35p4c1t0.piffbackup.data.BackupSelectionEntity(PROFILE_ID,"**/*.tmp",false))
        fixture.reopenDatabase()
        assertEquals("**/*.tmp",fixture.database.dao().selectionPolicy(PROFILE_ID)?.exclusions)
        assertEquals(false,fixture.database.dao().selectionPolicy(PROFILE_ID)?.includeHidden)
        assertEquals(before+1,fixture.configuration.profile(PROFILE_ID)?.configurationRevision)
        assertEquals(null,fixture.store.checkpointForPlanning(PROFILE_ID,VOLUME))
    }

    @Test fun replacingRemovedFolderWithNewIdSucceeds() = withFixture { fixture ->
        val readded = fixture.mappingInputs().mapIndexed { index, mapping ->
            mapping.copy(
                id = "readded-$index",
                mode = if (index == 0) MappingModeValue.ALL_FILES else mapping.mode,
            )
        }
        val saved = fixture.configuration.replaceMappings(PROFILE_ID, readded)
        assertEquals(listOf("readded-0", "readded-1"), saved.map { it.id })
        assertEquals(MappingModeValue.ALL_FILES, saved.first().mode)
    }

    @Test fun pausingAndResettingJobClearsAttemptCounter() = withFixture { fixture ->
        val pending = fixture.createPendingJob()
        fixture.store.beginAttempt(pending.job.id)
        fixture.store.beginAttempt(pending.job.id)
        assertEquals(2, fixture.store.pendingJob(pending.job.id)?.job?.attempts)

        fixture.store.markJobPaused(pending.job.id)
        assertEquals(0, fixture.store.pendingJob(pending.job.id)?.job?.attempts)

        fixture.store.beginAttempt(pending.job.id)
        fixture.store.resetAttempts(pending.job.id)
        assertEquals(0, fixture.store.pendingJob(pending.job.id)?.job?.attempts)
    }

    private class Fixture(
        private val context: Context,
    ) {
        private val databaseName = "phase4-${System.nanoTime()}.db"
        val work = File(context.cacheDir, "phase4-${System.nanoTime()}").apply { mkdirs() }
        private val volume = File(work, "shared").apply { mkdirs() }
        private val lists = File(work, "lists").apply { mkdirs() }
        private val clock = IncrementingClock()
        lateinit var database: PiffBackupDatabase
        lateinit var configuration: DurableConfigurationStore
        lateinit var store: DurableBackupStore

        suspend fun initialize() {
            File(work, "unrelated.keep").writeText("keep")
            openDatabase()
            configuration.saveProfile(
                StorageBoxProfileInput(
                    id = PROFILE_ID,
                    username = "u123456",
                    hostname = "u123456.your-storagebox.de",
                    remoteBasePath = "Backups",
                    setupCompleted = true,
                ),
            )
            configuration.replaceMappings(PROFILE_ID, mappingInputs())
            store.establishCheckpoint(PROFILE_ID, MediaStoreCheckpoint(VOLUME, "v1", 10L))
        }

        fun mappingInputs(): List<FolderMappingInput> = listOf(
            mappingInput(MAPPING_CAMERA, "DCIM/Camera", "Backups/Camera"),
            mappingInput(MAPPING_MOVIES, "Movies", "Backups/Videos"),
        )

        suspend fun createPendingJob(): com.d35p4c1t0.piffbackup.data.DurablePendingJob {
            val cameraList = File(lists, "camera.from0").apply { writeBytes(byteArrayOf('a'.code.toByte(), 0)) }
            val moviesList = File(lists, "movies.from0").apply { writeBytes(byteArrayOf('b'.code.toByte(), 0)) }
            val plan = MediaPlanningResult.Incremental(
                snapshot = MediaStoreSnapshot(VOLUME, "v1", 20L),
                window = MediaGenerationWindow(10L, 20L),
                transfers = listOf(
                    PlannedMediaTransfer(
                        mapping = mediaMapping("DCIM/Camera", "Backups/Camera"),
                        fileList = cameraList,
                        itemCount = 2L,
                        totalBytes = 20L,
                    ),
                    PlannedMediaTransfer(
                        mapping = mediaMapping("Movies", "Backups/Videos"),
                        fileList = moviesList,
                        itemCount = 1L,
                        totalBytes = 30L,
                    ),
                ),
            )
            return store.persistIncrementalPlan(JOB_ID, PROFILE_ID, plan)
        }

        fun reopenDatabase() {
            database.close()
            openDatabase()
        }

        fun close() {
            if (::database.isInitialized) database.close()
            context.deleteDatabase(databaseName)
            work.deleteRecursively()
        }

        private fun openDatabase() {
            database = PiffBackupDatabase.open(context, databaseName)
            configuration = DurableConfigurationStore(database, volume, clock)
            store = DurableBackupStore(database, lists, clock)
        }

        private fun mappingInput(id: String, local: String, remote: String): FolderMappingInput {
            val localDirectory = File(volume, local).apply { mkdirs() }
            return FolderMappingInput(
                id = id,
                displayName = id,
                treeUri = "content://com.android.externalstorage.documents/tree/primary%3A${local.replace('/', '%')}",
                canonicalLocalPath = localDirectory.path,
                relativeMediaStorePrefix = "$local/",
                relativeRemotePath = remote,
                mode = MappingModeValue.MEDIA_FAST,
            )
        }

        private fun mediaMapping(local: String, remote: String): MediaStoreMapping =
            MediaStoreMapping.create(
                mapping = BackupMapping(
                    localRoot = CanonicalLocalRoot.create(File(volume, local).path, volume),
                    remoteRoot = RemoteRelativePath.create(remote),
                ),
                volumeRoot = volume,
            )
    }

    private class IncrementingClock : EpochMillisClock {
        private var value = 1_000L
        override fun now(): Long = value++
    }

    private companion object {
        const val PROFILE_ID = "profile"
        const val MAPPING_CAMERA = "camera"
        const val MAPPING_MOVIES = "movies"
        const val JOB_ID = "job"
        const val VOLUME = "external_primary"
    }
}
