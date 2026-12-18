# Backup regression tests

Run `./gradlew testDebugUnitTest` for the JVM suite. Run
`./gradlew connectedDebugAndroidTest` on a disposable emulator with no personal
data. Device tests create and remove test profiles and schedule local jobs.
The Android workflow runs these on API 33 and 35 before signing a release.

For each new bug, add a reproducer alongside the affected behavior, check
that it fails on the broken revision, and retain it with the fix. For failures
that interrupt a transfer, assert what happens to the checkpoint, staged files
and retry state as well as what the user sees.

## Incidents and tests

The numbered rows refer to the [October review](APP_REVIEW_2026-10-07.md).
Search for the class or method in the [JVM](../app/src/test/java/com/d35p4c1t0/piffbackup)
or [device](../app/src/androidTest/java/com/d35p4c1t0/piffbackup) suite.

| Failure | Regression coverage |
| --- | --- |
| Beta 4 paused before the first file | `WorkManagerConfigurationTest` checks the library's range validation. `manualBackupCanStartPauseAndResumeAfterReopen` uses the real application and Android scheduler with isolated Room data. |
| 1. Reconciliation accepted stale content | `checkpointWithoutRunHistoryStillRequiresContentComparison`, `checksumRepairsSameSizeSameTimestampAndVersionsPreserveOldBytes` |
| 2. Incremental selection and transfer disagreed | `IncrementalMediaPlannerTest`, `RsyncCommandBuilderTest`, `DeltaTransferInstrumentedTest` |
| 3. Preview sources changed before confirmation | `sameSizeEditAfterPreviewCannotBeConfirmedEvenWithOriginalTimestamp`, `MetadataIntegrityTest` |
| 4. Recreating a normal preview crashed | `normalPreviewSurvivesRecreationWithAndWithoutUploads`, `emptyFolderCanFinishWithoutStartingATransfer` |
| 5. Initial and reconciliation uploads bypassed durable work | `firstBackupWithNoReportedUploadsStillStagesNonemptyRoots`, `unchangedAllFilesPreviewCanBecomeDurableBackgroundWork` |
| 6. Missing lists blocked recovery | `missingStagedListStopsAfterThreeAttemptsWithoutAdvancingCheckpoint`, `missingPendingFileListRequiresReconciliationAfterRestart` |
| 7. A resolved failure still appeared current | `successfulReconciliationRetiresOldFailureAndCleansOnlyItsArtifacts` |
| 8. Background refresh replaced the current screen | `homeToolsAndPreferencesRenderWithHonestCoverage` |
| 9. Stop requests could miss transfers | `explicitPauseBeforeWorkerStartsPreventsTransferAndPreservesRetryBudget`, `cancellationTerminatesNativeChildProcessAndDrainsPipes` cover stops before execution and during native work. |
| 10. Interrupted enrollment could overwrite the host pin | `HetznerOnboardingCoordinatorTest`, `HostKeyPinTest`, `PasswordKeyInstallerTest` |
| 11. Past success was mistaken for a current check | `checkingAndVerifyingOneFolderCannotClaimUploadsOrWholeProfileVerification`, `homeToolsAndPreferencesRenderWithHonestCoverage` |
| Retry limits were shared across folders and pauses | `systemStopRetainsRetriesAndSuccessfulRootResetsBudgetForNextFolder`, `cancelledRootRetainsCheckpointAndPendingWindow`, `pausingAndResettingJobClearsAttemptCounter` |
| Re-adding a folder failed | `replacingRemovedFolderWithNewIdSucceeds` |
| Remote listings truncated or accepted unsafe paths | `RemoteDirectoryBrowserTest`, `StorageBoxVerificationCommandsTest` |
| Restore lost its selection or overwrote files | `pendingArchiveRestoreSurvivesRecreationWhilePickingDestination`, `RestoreCommandTest`, `ArchiveCipherTest` |
| A late callback restarted terminal work or overwrote a checkpoint | `lateWorkerCannotReviveFailedOrDiscardedOperations`, `staleCompletionCannotOverwriteANewerCheckpoint` |
| Metadata corruption or an upgrade lost durable state | `AllFilesMetadataInstrumentedTest`, `versionOneDatabaseMigratesWithoutLosingProfilesOrCheckpoints` |
| Native output stalled or split multibyte names | `NativeProcessRunnerTest`, `splitUtf8CodePointSurvivesStreamReads` |

The scheduler test does not install two signed APKs or contact an SSH server.
The preview and picker tests seed local state to exercise Android recreation
without network credentials or a system file browser. Native cancellation
tests cannot force every possible process registration interleaving.
