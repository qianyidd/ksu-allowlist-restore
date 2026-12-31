package io.github.qianyidd.ksurestore.storage

import android.os.Environment
import io.github.qianyidd.ksurestore.common.Constants
import io.github.qianyidd.ksurestore.model.AllowlistBackup
import io.github.qianyidd.ksurestore.model.ModuleConfig
import io.github.qianyidd.ksurestore.model.RestoreLog
import java.io.File

class BackupStorage(
    private val baseDir: File,
    private val logger: (String) -> Unit = {}
) {
    val backupFile: File get() = File(baseDir, Constants.BACKUP_FILE_NAME)
    val restoreLogFile: File get() = File(baseDir, Constants.RESTORE_LOG_FILE_NAME)
    val configFile: File get() = File(baseDir, Constants.CONFIG_FILE_NAME)

    fun ensureDirectory(): Boolean {
        return try {
            if (baseDir.exists()) {
                baseDir.isDirectory
            } else {
                baseDir.mkdirs()
            }
        } catch (t: Throwable) {
            logger("创建备份目录失败 ${baseDir.absolutePath}: ${t.message}")
            false
        }
    }

    fun writeAtomic(target: File, content: String): Boolean {
        return try {
            if (!ensureDirectory()) {
                return false
            }
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (target.exists() && !target.delete()) {
                // On some Android FUSE/sdcardfs implementations renameTo overwrites fine without delete.
            }
            val renamed = tmp.renameTo(target)
            if (!renamed) {
                logger("临时文件重命名失败，回退直接写入 ${target.name}")
                target.writeText(content, Charsets.UTF_8)
                runCatching { tmp.delete() }
            }
            true
        } catch (t: Throwable) {
            logger("写入文件失败 ${target.absolutePath}: ${t.message}")
            false
        }
    }

    fun readTextOrNull(file: File): String? {
        return try {
            if (!file.exists() || !file.canRead()) return null
            file.readText(Charsets.UTF_8)
        } catch (t: Throwable) {
            logger("读取文件失败 ${file.absolutePath}: ${t.message}")
            null
        }
    }

    fun saveBackup(backup: AllowlistBackup): Boolean {
        return writeAtomic(backupFile, backup.toJsonString())
    }

    fun loadBackup(): AllowlistBackup? {
        val raw = readTextOrNull(backupFile) ?: return null
        return AllowlistBackup.fromJsonString(raw, logger)
    }

    fun saveRestoreLog(log: RestoreLog): Boolean {
        return writeAtomic(restoreLogFile, log.toJsonString())
    }

    fun loadRestoreLog(): RestoreLog? {
        val raw = readTextOrNull(restoreLogFile) ?: return null
        return RestoreLog.fromJsonString(raw, logger)
    }

    fun saveConfig(config: ModuleConfig): Boolean {
        return writeAtomic(configFile, config.toJsonString())
    }

    fun loadConfig(): ModuleConfig? {
        val raw = readTextOrNull(configFile) ?: return null
        return ModuleConfig.fromJsonString(raw, logger)
    }

    companion object {
        fun defaultExternalDir(): File {
            return File(Environment.getExternalStorageDirectory(), Constants.BACKUP_DIR_NAME)
        }

        fun createExternal(logger: (String) -> Unit = {}): BackupStorage {
            return BackupStorage(defaultExternalDir(), logger)
        }
    }
}
