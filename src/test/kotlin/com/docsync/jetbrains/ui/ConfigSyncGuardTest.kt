package com.docsync.jetbrains.ui

import com.docsync.jetbrains.cli.CliResult
import com.docsync.jetbrains.cli.DocSyncCliRunner
import com.docsync.jetbrains.settings.DocSyncSettings
import com.docsync.jetbrains.settings.ModuleMapping
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class ConfigSyncGuardTest {

    @Test
    fun editorPreviewAChangeRcToBConfirmProducesZeroWrites() {
        val tmpDir = Files.createTempDirectory("docsync-guard-preview-").toFile()
        try {
            val rcFile = File(tmpDir, ".docsyncrc.yaml")
            rcFile.writeText("apifox_project: 10001\n", StandardCharsets.UTF_8)
            val liveState = DocSyncSettings.State(docSourceType = "config")

            // 1. Capture snapshot at editor preview start (project A)
            val previewSnapshot = ConfigSyncGuard.captureOffEdt(liveState, tmpDir.absolutePath)
            assertTrue(previewSnapshot.isVerified)

            // 2. External modification switches .docsyncrc.yaml to project B before user clicks Confirm
            rcFile.writeText("apifox_project: 20002\n", StandardCharsets.UTF_8)

            // 3. Confirm sync invokes production ConfigSyncGuard.executeGuardedWrite
            val writeCalls = AtomicInteger(0)
            val (verdict, res) = ConfigSyncGuard.executeGuardedWrite(
                expected = previewSnapshot,
                liveStateProvider = { liveState },
                projectBasePath = tmpDir.absolutePath
            ) { _, preExecCheck ->
                val abort = preExecCheck()
                if (abort != null) {
                    CliResult(DocSyncCliRunner.EXIT_CODE_CONFIG_CHANGED, "", abort)
                } else {
                    writeCalls.incrementAndGet()
                    CliResult(0, "ok", "")
                }
            }

            assertTrue("Expected Aborted verdict when rc changed to B", verdict is SyncGuardVerdict.Aborted)
            assertNull(res)
            assertEquals("Must perform 0 writes when rc changed", 0, writeCalls.get())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun rcChangedDuringTokenLoadWindowBeforeCliExecProducesZeroWrites() {
        val tmpDir = Files.createTempDirectory("docsync-guard-race-").toFile()
        try {
            val rcFile = File(tmpDir, ".docsyncrc.yaml")
            rcFile.writeText("apifox_project: 10001\n", StandardCharsets.UTF_8)
            val liveState = DocSyncSettings.State(docSourceType = "config")
            val snapshot = ConfigSyncGuard.captureOffEdt(liveState, tmpDir.absolutePath)

            val cliExecCalls = AtomicInteger(0)
            val (verdict, res) = ConfigSyncGuard.executeGuardedWrite(
                expected = snapshot,
                liveStateProvider = { liveState },
                projectBasePath = tmpDir.absolutePath
            ) { _, preExecCheck ->
                // Simulate rc modification happening while loadTokens() is waiting
                rcFile.writeText("apifox_project: 99999\n", StandardCharsets.UTF_8)
                val abort = preExecCheck()
                if (abort != null) {
                    CliResult(DocSyncCliRunner.EXIT_CODE_CONFIG_CHANGED, "", abort)
                } else {
                    cliExecCalls.incrementAndGet()
                    CliResult(0, "ok", "")
                }
            }

            assertTrue("preExecCheck must abort before CLI exec", verdict is SyncGuardVerdict.Aborted)
            assertEquals(DocSyncCliRunner.EXIT_CODE_CONFIG_CHANGED, res?.exitCode)
            assertEquals("CLI must NOT execute after mid-wait rc change", 0, cliExecCalls.get())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun staleCommitGateReportASwitchedToBProducesZeroWrites() {
        val tmpDir = Files.createTempDirectory("docsync-guard-gate-").toFile()
        try {
            val liveState = DocSyncSettings.State(
                docSourceType = "apifox",
                apifoxProjectId = "10001",
                moduleMappings = mutableListOf(ModuleMapping("order-service", "11", "orders", "order-service"))
            )
            // Snapshot captured during commit check for project A
            val gateSnapshot = ConfigSyncGuard.captureOffEdt(liveState, tmpDir.absolutePath)

            // Later user switches plugin settings to project B, then clicks old warning notification & attempts sync
            liveState.apifoxProjectId = "20002"

            val writeCalls = AtomicInteger(0)
            val groupResult = ConfigSyncGuard.executeGuardedGroupWrites(
                expected = gateSnapshot,
                groups = listOf("order-service", "user-service"),
                liveStateProvider = { liveState },
                projectBasePath = tmpDir.absolutePath
            ) { _, _, _, preExecCheck ->
                val abort = preExecCheck()
                if (abort != null) {
                    CliResult(DocSyncCliRunner.EXIT_CODE_CONFIG_CHANGED, "", abort)
                } else {
                    writeCalls.incrementAndGet()
                    CliResult(0, "ok", "")
                }
            }

            assertNotNull("Expected abort reason when settings switched from A to B", groupResult.abortedReason)
            assertTrue(groupResult.completedGroups.isEmpty())
            assertEquals("Must perform 0 writes on stale commit gate report", 0, writeCalls.get())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun unchangedConfigAllowsExpectedWriteWithConfirmedImmutableSnapshot() {
        val tmpDir = Files.createTempDirectory("docsync-guard-ok-").toFile()
        try {
            File(tmpDir, ".docsyncrc.yaml").writeText("apifox_project: 10001\n", StandardCharsets.UTF_8)
            val liveState = DocSyncSettings.State(
                docSourceType = "apifox",
                apifoxProjectId = "10001"
            )
            val snapshot = ConfigSyncGuard.captureOffEdt(liveState, tmpDir.absolutePath)

            val writeCalls = AtomicInteger(0)
            var usedProjectId = ""
            val (verdict, res) = ConfigSyncGuard.executeGuardedWrite(
                expected = snapshot,
                liveStateProvider = { liveState },
                projectBasePath = tmpDir.absolutePath
            ) { confirmedState, preExecCheck ->
                assertNull(preExecCheck())
                writeCalls.incrementAndGet()
                usedProjectId = confirmedState.apifoxProjectId
                CliResult(0, "synced", "")
            }

            assertTrue(verdict is SyncGuardVerdict.Allowed)
            assertEquals(0, res?.exitCode)
            assertEquals(1, writeCalls.get())
            assertEquals("10001", usedProjectId)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun missingOrInvalidSnapshotRejectsWrites() {
        val tmpDir = Files.createTempDirectory("docsync-guard-missing-").toFile()
        try {
            val liveState = DocSyncSettings.State(docSourceType = "apifox", apifoxProjectId = "10001")
            val writeCalls = AtomicInteger(0)

            // 1. Null snapshot
            val (vNull, _) = ConfigSyncGuard.executeGuardedWrite(
                expected = null,
                liveStateProvider = { liveState },
                projectBasePath = tmpDir.absolutePath
            ) { _, _ ->
                writeCalls.incrementAndGet()
                CliResult(0, "", "")
            }
            assertTrue(vNull is SyncGuardVerdict.Aborted)

            // 2. Unreadable / unverified snapshot
            val badSnapshot = DocSyncConfigSnapshot(
                stateSnapshot = liveState.deepCopy(),
                stateFingerprint = DocSyncUiHelpers.computeStateFingerprint(liveState),
                effectiveFingerprint = null,
                rcReadable = false
            )
            val (vBad, _) = ConfigSyncGuard.executeGuardedWrite(
                expected = badSnapshot,
                liveStateProvider = { liveState },
                projectBasePath = tmpDir.absolutePath
            ) { _, _ ->
                writeCalls.incrementAndGet()
                CliResult(0, "", "")
            }
            assertTrue(vBad is SyncGuardVerdict.Aborted)
            assertEquals("Missing/invalid snapshot must never allow writes", 0, writeCalls.get())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun multiGroupWriteAbortsSubsequentGroupsWhenConfigChangesMidWay() {
        val tmpDir = Files.createTempDirectory("docsync-guard-midway-").toFile()
        try {
            val rcFile = File(tmpDir, ".docsyncrc.yaml")
            rcFile.writeText("apifox_project: 10001\n", StandardCharsets.UTF_8)
            val liveState = DocSyncSettings.State(docSourceType = "config")
            val snapshot = ConfigSyncGuard.captureOffEdt(liveState, tmpDir.absolutePath)

            val writtenGroups = mutableListOf<String>()
            val result = ConfigSyncGuard.executeGuardedGroupWrites(
                expected = snapshot,
                groups = listOf("group-A", "group-B", "group-C"),
                liveStateProvider = { liveState },
                projectBasePath = tmpDir.absolutePath
            ) { group, idx, _, preExecCheck ->
                val abort = preExecCheck()
                if (abort != null) {
                    CliResult(DocSyncCliRunner.EXIT_CODE_CONFIG_CHANGED, "", abort)
                } else {
                    writtenGroups.add(group)
                    if (idx == 0) {
                        // Simulate user editing .docsyncrc.yaml after group-A succeeds
                        rcFile.writeText("apifox_project: 30003\n", StandardCharsets.UTF_8)
                    }
                    CliResult(0, "ok", "")
                }
            }

            assertNotNull("Expected mid-way abort reason", result.abortedReason)
            assertEquals(listOf("group-A"), result.completedGroups)
            assertEquals(listOf("group-A"), writtenGroups)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
