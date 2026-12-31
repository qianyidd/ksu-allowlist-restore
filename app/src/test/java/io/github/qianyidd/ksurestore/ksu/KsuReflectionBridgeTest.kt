package io.github.qianyidd.ksurestore.ksu

import io.github.qianyidd.ksurestore.common.Constants
import io.github.qianyidd.ksurestore.model.AllowlistBackup
import io.github.qianyidd.ksurestore.model.BackedUpApp
import io.github.qianyidd.ksurestore.model.InstalledAppCandidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KsuReflectionBridgeTest {

    private val bridge = KsuReflectionBridge()
    private val coordinator = RestoreCoordinator(bridge, clock = { 1735689600000L })

    private val candidates = listOf(
        InstalledAppCandidate("com.termux", 10201, "Termux"),
        InstalledAppCandidate("bin.mt.plus", 10202, "MT管理器"),
        InstalledAppCandidate("org.example.tool", 10203, "Tool")
    )

    @Test
    fun legacyLayoutBackupAndRestoreWork() {
        fake.legacy.Natives.reset(version = 11900, becomeResult = true)
        fake.legacy.Natives.grantedMap["com.termux"] = fake.legacy.Natives.Profile(
            name = "com.termux",
            currentUid = 10201,
            allowSu = true,
            rootUseDefault = true
        )
        fake.legacy.Natives.grantedMap["bin.mt.plus"] = fake.legacy.Natives.Profile(
            name = "bin.mt.plus",
            currentUid = 10202,
            allowSu = true,
            rootUseDefault = false
        )

        val probe = bridge.probe(javaClass.classLoader!!, "fake.legacy")
        assertTrue(probe is ProbeResult.Ready)
        val handle = (probe as ProbeResult.Ready).handle

        val backupOutcome = coordinator.performBackup(
            handle = handle,
            managerPackage = "fake.legacy",
            managerVersionName = "1.0.5",
            managerVersionCode = 11900L,
            candidates = candidates,
            uidToPackagesResolver = { uid ->
                candidates.filter { it.uid == uid }.map { it.packageName }
            }
        )
        assertTrue(backupOutcome is BackupOutcome.Success)
        val backup = (backupOutcome as BackupOutcome.Success).backup
        assertEquals(2, backup.apps.size)

        // Simulate cold boot clearing allowlist
        fake.legacy.Natives.grantedMap.clear()

        val restoreOutcome = coordinator.performRestore(
            handle = handle,
            trigger = Constants.TRIGGER_AUTO,
            backup = backup,
            managerPackage = "fake.legacy",
            managerVersionName = "1.0.5",
            candidates = candidates
        )
        assertTrue(restoreOutcome is RestoreOutcome.Completed)
        val log = (restoreOutcome as RestoreOutcome.Completed).log
        assertEquals(2, log.successCount)
        assertEquals(0, log.failedCount)
        assertTrue(fake.legacy.Natives.grantedMap["com.termux"]?.allowSu == true)
        assertEquals(false, fake.legacy.Natives.grantedMap["bin.mt.plus"]?.rootUseDefault)
    }

    @Test
    fun modernLayoutWithoutGetAllowListPreservesFlagsAndHandlesAutoSkipAndUninstalled() {
        fake.modern.Natives.reset(version = 32680, isManager = true)
        fake.modern.Natives.grantedMap["com.termux"] = fake.modern.Natives.Profile(
            name = "com.termux",
            currentUid = 10201,
            allowSu = true,
            flags = 1L,
            context = "u:r:ksu:s0"
        )

        val probe = bridge.probe(javaClass.classLoader!!, "fake.modern")
        assertTrue(probe is ProbeResult.Ready)
        val handle = (probe as ProbeResult.Ready).handle

        val backup = AllowlistBackup(
            updatedAt = 1L,
            updatedAtFormatted = "now",
            managerPackage = "fake.modern",
            managerVersionName = "3.3.1",
            managerVersionCode = 32680L,
            kernelSuVersion = 32680,
            apps = listOf(
                BackedUpApp("com.termux", 10201, "Termux"),
                BackedUpApp("bin.mt.plus", 10202, "MT管理器"),
                BackedUpApp("com.uninstalled.app", 10999, "GoneApp")
            )
        )

        // Auto restore should restore missing installed app and report uninstalled cleanly
        val partialRestore = coordinator.performRestore(
            handle = handle,
            trigger = Constants.TRIGGER_AUTO,
            backup = backup,
            managerPackage = "fake.modern",
            managerVersionName = "3.3.1",
            candidates = candidates
        )
        assertTrue(partialRestore is RestoreOutcome.Completed)
        val completed = partialRestore as RestoreOutcome.Completed
        assertEquals(1, completed.log.successCount)
        assertEquals(1, completed.log.alreadyGrantedCount)
        assertEquals(0, completed.log.failedCount)
        assertEquals(1, completed.log.skippedNotInstalledCount)
        assertEquals("u:r:ksu:s0", fake.modern.Natives.grantedMap["bin.mt.plus"]?.context)
        assertEquals(1L, fake.modern.Natives.grantedMap["bin.mt.plus"]?.flags)
        assertTrue(completed.toastMessage.contains("成功 1 个，失败 1 个"))

        // Second auto restore should skip without Toast when all installed apps are already authorized
        val secondRestore = coordinator.performRestore(
            handle = handle,
            trigger = Constants.TRIGGER_AUTO,
            backup = backup,
            managerPackage = "fake.modern",
            managerVersionName = "3.3.1",
            candidates = candidates
        )
        assertTrue(secondRestore is RestoreOutcome.Skipped)
    }

    @Test
    fun brokenLayoutReportsMissingMethodExplicitly() {
        val probe = bridge.probe(javaClass.classLoader!!, "fake.broken")
        assertTrue(probe is ProbeResult.Failed)
        val failed = probe as ProbeResult.Failed
        assertTrue(
            "Expected setAppProfile in missingSymbols: ${failed.missingSymbols}",
            failed.missingSymbols.any { it.contains("setAppProfile") }
        )
        val log = coordinator.buildProbeFailureLog(Constants.TRIGGER_AUTO, "fake.broken", "9.9.9", failed)
        assertTrue(log.summary.contains("setAppProfile"))
    }

    @Test
    fun inactiveKernelSkipsAutoRestoreSafely() {
        fake.modern.Natives.reset(version = -1, isManager = false)
        val probe = bridge.probe(javaClass.classLoader!!, "fake.modern")
        val handle = (probe as ProbeResult.Ready).handle

        val backup = AllowlistBackup(
            updatedAt = 1L,
            updatedAtFormatted = "now",
            managerPackage = "fake.modern",
            managerVersionName = "3.3.1",
            managerVersionCode = 32680L,
            kernelSuVersion = 32680,
            apps = listOf(BackedUpApp("com.termux", 10201, "Termux"))
        )

        val autoResult = coordinator.performRestore(
            handle = handle,
            trigger = Constants.TRIGGER_AUTO,
            backup = backup,
            managerPackage = "fake.modern",
            managerVersionName = "3.3.1",
            candidates = candidates
        )
        assertTrue(autoResult is RestoreOutcome.Skipped)
        assertNotNull((autoResult as RestoreOutcome.Skipped).log)
        assertTrue(autoResult.reason.contains("未激活"))
        assertTrue(fake.modern.Natives.grantedMap.isEmpty())
    }
}
