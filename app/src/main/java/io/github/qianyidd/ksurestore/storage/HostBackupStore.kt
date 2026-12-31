package io.github.qianyidd.ksurestore.storage

import android.content.Context
import android.content.SharedPreferences
import io.github.qianyidd.ksurestore.common.Constants
import io.github.qianyidd.ksurestore.ksu.HostShellHelper
import io.github.qianyidd.ksurestore.model.AllowlistBackup
import io.github.qianyidd.ksurestore.model.ModuleConfig
import io.github.qianyidd.ksurestore.model.RestoreLog

data class SaveResult(
    val sdcardSaved: Boolean,
    val channel: String
)

/**
 * 3-tier persistence strictly inside KernelSU Manager process:
 *   1. Direct File I/O on /sdcard/ksu-allowlist-backup/
 *   2. Root-shell fallback via KernelSU's own libksud.so/su when manager lacks storage permission
 *   3. Manager private SharedPreferences mirror so UI loads instantly even before temp-root
 */
class HostBackupStore(
    private val context: Context,
    private val shellHelper: HostShellHelper,
    private val managerPackage: String,
    private val logger: (String) -> Unit = {}
) {
    private val externalStorage = BackupStorage.createExternal(logger)

    @Volatile
    private var lastChannelSummary: String = "待探测"

    private val prefs: SharedPreferences?
        get() = runCatching {
            context.getSharedPreferences(Constants.HOST_PRIVATE_PREFS_NAME, Context.MODE_PRIVATE)
        }.getOrNull()

    fun getStorageChannelSummary(): String = lastChannelSummary

    fun getBackupFilePath(): String = externalStorage.backupFile.absolutePath

    fun loadBackup(allowRootFallback: Boolean = true): AllowlistBackup? {
        val candidates = mutableListOf<AllowlistBackup>()

        val direct = externalStorage.loadBackup()
        if (direct != null) {
            candidates.add(direct)
            lastChannelSummary = "直接读写 /sdcard"
        }

        if (allowRootFallback && direct == null) {
            val rootRaw = shellHelper.readFileAsRoot(Constants.BACKUP_FILE_NAME)
            val fromRoot = AllowlistBackup.fromJsonString(rootRaw, logger)
            if (fromRoot != null) {
                candidates.add(fromRoot)
                lastChannelSummary = "Root 通道读写 /sdcard"
            }
        }

        val cachedRaw = prefs?.getString(Constants.KEY_BACKUP_JSON, null)
        AllowlistBackup.fromJsonString(cachedRaw, logger)?.let { candidates.add(it) }

        val freshest = candidates.maxByOrNull { it.updatedAt }
        if (freshest != null && candidates.size > 1) {
            // Keep private cache up to date with freshest backup from sdcard.
            prefs?.edit()
                ?.putString(Constants.KEY_BACKUP_JSON, freshest.toJsonString())
                ?.putLong(Constants.KEY_BACKUP_UPDATED_AT, freshest.updatedAt)
                ?.apply()
        }
        return freshest
    }

    fun saveBackup(backup: AllowlistBackup): SaveResult {
        val json = backup.toJsonString()
        prefs?.edit()
            ?.putString(Constants.KEY_BACKUP_JSON, json)
            ?.putLong(Constants.KEY_BACKUP_UPDATED_AT, backup.updatedAt)
            ?.apply()

        if (externalStorage.saveBackup(backup)) {
            lastChannelSummary = "直接读写 /sdcard"
            return SaveResult(sdcardSaved = true, channel = lastChannelSummary)
        }

        if (shellHelper.writeFileAsRoot(Constants.BACKUP_FILE_NAME, json)) {
            lastChannelSummary = "Root 通道读写 /sdcard"
            return SaveResult(sdcardSaved = true, channel = lastChannelSummary)
        }

        lastChannelSummary = "仅私有缓存（/sdcard 写入失败）"
        return SaveResult(sdcardSaved = false, channel = lastChannelSummary)
    }

    fun loadRestoreLog(allowRootFallback: Boolean = true): RestoreLog? {
        val candidates = mutableListOf<RestoreLog>()

        externalStorage.loadRestoreLog()?.let { candidates.add(it) }
        if (allowRootFallback && candidates.isEmpty()) {
            val raw = shellHelper.readFileAsRoot(Constants.RESTORE_LOG_FILE_NAME)
            RestoreLog.fromJsonString(raw, logger)?.let { candidates.add(it) }
        }
        val cachedRaw = prefs?.getString(Constants.KEY_LAST_LOG_JSON, null)
        RestoreLog.fromJsonString(cachedRaw, logger)?.let { candidates.add(it) }

        return candidates.maxByOrNull { it.timestamp }
    }

    fun saveRestoreLog(log: RestoreLog): SaveResult {
        val json = log.toJsonString()
        prefs?.edit()
            ?.putString(Constants.KEY_LAST_LOG_JSON, json)
            ?.apply()

        if (externalStorage.saveRestoreLog(log)) {
            if (!lastChannelSummary.startsWith("直接")) {
                lastChannelSummary = "直接读写 /sdcard"
            }
            return SaveResult(sdcardSaved = true, channel = "直接读写 /sdcard")
        }

        if (shellHelper.writeFileAsRoot(Constants.RESTORE_LOG_FILE_NAME, json)) {
            lastChannelSummary = "Root 通道读写 /sdcard"
            return SaveResult(sdcardSaved = true, channel = lastChannelSummary)
        }

        return SaveResult(sdcardSaved = false, channel = "仅私有缓存（/sdcard 写入失败）")
    }

    fun loadAutoRestoreEnabled(allowRootFallback: Boolean = false): Boolean {
        val p = prefs
        if (p != null && p.contains(Constants.KEY_AUTO_RESTORE_ENABLED)) {
            return p.getBoolean(Constants.KEY_AUTO_RESTORE_ENABLED, true)
        }
        externalStorage.loadConfig()?.let { cfg ->
            p?.edit()?.putBoolean(Constants.KEY_AUTO_RESTORE_ENABLED, cfg.autoRestoreEnabled)?.apply()
            return cfg.autoRestoreEnabled
        }
        if (allowRootFallback) {
            val raw = shellHelper.readFileAsRoot(Constants.CONFIG_FILE_NAME)
            ModuleConfig.fromJsonString(raw, logger)?.let { cfg ->
                p?.edit()?.putBoolean(Constants.KEY_AUTO_RESTORE_ENABLED, cfg.autoRestoreEnabled)?.apply()
                return cfg.autoRestoreEnabled
            }
        }
        return true
    }

    fun saveAutoRestoreEnabled(enabled: Boolean): Boolean {
        prefs?.edit()?.putBoolean(Constants.KEY_AUTO_RESTORE_ENABLED, enabled)?.apply()
        val cfg = ModuleConfig(autoRestoreEnabled = enabled, targetManagerPackage = managerPackage)
        if (externalStorage.saveConfig(cfg)) {
            lastChannelSummary = "直接读写 /sdcard"
            return true
        }
        val ok = shellHelper.writeFileAsRoot(Constants.CONFIG_FILE_NAME, cfg.toJsonString())
        if (ok) {
            lastChannelSummary = "Root 通道读写 /sdcard"
        }
        return ok
    }

    fun getFabYFraction(): Float {
        return prefs?.getFloat(Constants.KEY_FAB_Y_FRACTION, 0.72f)?.coerceIn(0.12f, 0.88f) ?: 0.72f
    }

    fun isFabOnRight(): Boolean {
        return prefs?.getBoolean(Constants.KEY_FAB_ON_RIGHT, true) ?: true
    }

    fun saveFabPosition(yFraction: Float, onRight: Boolean) {
        prefs?.edit()
            ?.putFloat(Constants.KEY_FAB_Y_FRACTION, yFraction.coerceIn(0.12f, 0.88f))
            ?.putBoolean(Constants.KEY_FAB_ON_RIGHT, onRight)
            ?.apply()
    }
}
