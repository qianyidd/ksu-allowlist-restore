package io.github.qianyidd.ksurestore.model

import io.github.qianyidd.ksurestore.storage.BackupStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupModelsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun backupRoundTripAndDeduplication() {
        val original = AllowlistBackup(
            schemaVersion = 1,
            updatedAt = 1735689600000L,
            updatedAtFormatted = "2025-01-01 00:00:00",
            managerPackage = "me.weishu.kernelsu",
            managerVersionName = "3.3.1",
            managerVersionCode = 32680L,
            kernelSuVersion = 32680,
            apps = listOf(
                BackedUpApp("com.termux", 10234, "Termux", rootUseDefault = true, umountModules = false),
                BackedUpApp("bin.mt.plus", 10235, "MT管理器", rootUseDefault = false, umountModules = true)
            )
        )

        val json = original.toJsonString()
        val parsed = AllowlistBackup.fromJsonString(json)

        assertNotNull(parsed)
        assertEquals(original.managerPackage, parsed!!.managerPackage)
        assertEquals(original.kernelSuVersion, parsed.kernelSuVersion)
        assertEquals(2, parsed.apps.size)
        assertEquals("com.termux", parsed.apps[0].packageName)
        assertEquals(10235, parsed.apps[1].uid)
        assertEquals(false, parsed.apps[1].rootUseDefault)
    }

    @Test
    fun corruptJsonReturnsNullWithoutCrashing() {
        val errors = mutableListOf<String>()
        val backup = AllowlistBackup.fromJsonString("{broken json", errors::add)
        val log = RestoreLog.fromJsonString("not-json", errors::add)
        val config = ModuleConfig.fromJsonString("[1,2,3]", errors::add)

        assertNull(backup)
        assertNull(log)
        assertNull(config)
        assertEquals(3, errors.size)
    }

    @Test
    fun storageAtomicSaveAndLoadInTempDir() {
        val dir = tempFolder.newFolder("ksu-allowlist-backup")
        val storage = BackupStorage(dir)

        val backup = AllowlistBackup(
            updatedAt = 12345L,
            updatedAtFormatted = "1970-01-01 00:00:12",
            managerPackage = "me.weishu.kernelsu",
            managerVersionName = "1.0.5",
            managerVersionCode = 12000L,
            kernelSuVersion = 12000,
            apps = listOf(BackedUpApp("com.example.rootapp", 10111, "RootApp"))
        )
        assertTrue(storage.saveBackup(backup))
        val loadedBackup = storage.loadBackup()
        assertNotNull(loadedBackup)
        assertEquals(1, loadedBackup!!.apps.size)
        assertEquals("com.example.rootapp", loadedBackup.apps[0].packageName)

        val log = RestoreLog(
            timestamp = 12346L,
            timestampFormatted = "1970-01-01 00:00:12",
            trigger = "AUTO",
            managerPackage = "me.weishu.kernelsu",
            managerVersion = "1.0.5",
            kernelSuVersion = 12000,
            backupCount = 1,
            beforeCount = 0,
            successCount = 1,
            alreadyGrantedCount = 0,
            failedCount = 0,
            skippedNotInstalledCount = 0,
            summary = "成功 1 个，失败 0 个",
            details = listOf("[成功] RootApp")
        )
        assertTrue(storage.saveRestoreLog(log))
        val loadedLog = storage.loadRestoreLog()
        assertNotNull(loadedLog)
        assertEquals("AUTO", loadedLog!!.trigger)
        assertEquals(1, loadedLog.successCount)

        val cfg = ModuleConfig(autoRestoreEnabled = false, targetManagerPackage = "com.rifsxd.ksunext")
        assertTrue(storage.saveConfig(cfg))
        val loadedCfg = storage.loadConfig()
        assertNotNull(loadedCfg)
        assertEquals(false, loadedCfg!!.autoRestoreEnabled)
        assertEquals("com.rifsxd.ksunext", loadedCfg.targetManagerPackage)
    }
}
