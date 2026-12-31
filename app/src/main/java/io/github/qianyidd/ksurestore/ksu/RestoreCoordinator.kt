package io.github.qianyidd.ksurestore.ksu

import io.github.qianyidd.ksurestore.common.Constants
import io.github.qianyidd.ksurestore.model.AllowlistBackup
import io.github.qianyidd.ksurestore.model.InstalledAppCandidate
import io.github.qianyidd.ksurestore.model.RestoreLog

sealed class BackupOutcome {
    data class Success(
        val backup: AllowlistBackup,
        val log: RestoreLog,
        val toastMessage: String
    ) : BackupOutcome()

    data class Failure(
        val log: RestoreLog,
        val toastMessage: String
    ) : BackupOutcome()
}

sealed class RestoreOutcome {
    data class Completed(
        val log: RestoreLog,
        val toastMessage: String
    ) : RestoreOutcome()

    data class Skipped(
        val reason: String,
        val log: RestoreLog? = null,
        val toastMessage: String? = null
    ) : RestoreOutcome()

    data class Failure(
        val log: RestoreLog,
        val toastMessage: String
    ) : RestoreOutcome()
}

class RestoreCoordinator(
    private val bridge: KsuReflectionBridge,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    fun performBackup(
        handle: NativeHandle,
        managerPackage: String,
        managerVersionName: String,
        managerVersionCode: Long,
        candidates: List<InstalledAppCandidate>,
        uidToPackagesResolver: UidToPackagesResolver? = null
    ): BackupOutcome {
        val now = clock()
        val formatted = AllowlistBackup.formatTimestamp(now)
        val details = mutableListOf<String>()
        details.add("探测接口: ${handle.describeCapabilities()}")
        handle.optionalWarnings.forEach { details.add("警告: $it") }

        val readiness = bridge.checkKernelAndManagerReady(handle, managerPackage)
        if (readiness !is KernelReadyState.Ready) {
            val (ksuVer, reason) = when (readiness) {
                is KernelReadyState.NotActive -> readiness.kernelVersion to readiness.reason
                is KernelReadyState.NotManager -> readiness.kernelVersion to readiness.reason
                is KernelReadyState.Ready -> error("unreachable")
            }
            details.add("备份中止: $reason")
            val log = RestoreLog(
                timestamp = now,
                timestampFormatted = formatted,
                trigger = "BACKUP",
                managerPackage = managerPackage,
                managerVersion = managerVersionName,
                kernelSuVersion = ksuVer,
                backupCount = 0,
                beforeCount = 0,
                successCount = 0,
                alreadyGrantedCount = 0,
                failedCount = 1,
                skippedNotInstalledCount = 0,
                summary = "备份失败: $reason",
                details = details
            )
            return BackupOutcome.Failure(log, "KSU授权备份失败：$reason")
        }

        details.add("内核就绪: version=${readiness.kernelVersion}, auth=${readiness.managerAuthMethod}")
        val readResult = bridge.readAuthorizedApps(handle, candidates, managerPackage, uidToPackagesResolver)
        details.add("扫描策略: ${readResult.strategy}，候选包数=${candidates.size}")
        readResult.notes.forEach { details.add(it) }
        readResult.apps.forEach { app ->
            details.add("[已备份] ${app.appLabel} (${app.packageName}, uid=${app.uid})")
        }

        val backup = AllowlistBackup(
            schemaVersion = 1,
            updatedAt = now,
            updatedAtFormatted = formatted,
            managerPackage = managerPackage,
            managerVersionName = managerVersionName,
            managerVersionCode = managerVersionCode,
            kernelSuVersion = readiness.kernelVersion,
            apps = readResult.apps
        )

        val summary = "备份完成：共备份 ${backup.apps.size} 个已授权应用"
        val log = RestoreLog(
            timestamp = now,
            timestampFormatted = formatted,
            trigger = "BACKUP",
            managerPackage = managerPackage,
            managerVersion = managerVersionName,
            kernelSuVersion = readiness.kernelVersion,
            backupCount = backup.apps.size,
            beforeCount = backup.apps.size,
            successCount = backup.apps.size,
            alreadyGrantedCount = 0,
            failedCount = 0,
            skippedNotInstalledCount = 0,
            summary = summary,
            details = details
        )
        return BackupOutcome.Success(backup, log, "KSU授权备份完成：已备份 ${backup.apps.size} 个应用")
    }

    fun performRestore(
        handle: NativeHandle,
        trigger: String,
        backup: AllowlistBackup?,
        managerPackage: String,
        managerVersionName: String,
        candidates: List<InstalledAppCandidate>,
        uidToPackagesResolver: UidToPackagesResolver? = null
    ): RestoreOutcome {
        val now = clock()
        val formatted = AllowlistBackup.formatTimestamp(now)
        val details = mutableListOf<String>()
        details.add("触发方式: $trigger")
        details.add("探测接口: ${handle.describeCapabilities()}")
        handle.optionalWarnings.forEach { details.add("警告: $it") }

        if (backup == null || backup.apps.isEmpty()) {
            val msg = "备份名单为空，请先执行一次手动备份"
            details.add(msg)
            return if (trigger == Constants.TRIGGER_AUTO) {
                RestoreOutcome.Skipped(msg)
            } else {
                val log = RestoreLog(
                    timestamp = now,
                    timestampFormatted = formatted,
                    trigger = trigger,
                    managerPackage = managerPackage,
                    managerVersion = managerVersionName,
                    kernelSuVersion = -1,
                    backupCount = 0,
                    beforeCount = 0,
                    successCount = 0,
                    alreadyGrantedCount = 0,
                    failedCount = 0,
                    skippedNotInstalledCount = 0,
                    summary = msg,
                    details = details
                )
                RestoreOutcome.Failure(log, "KSU授权恢复：$msg")
            }
        }

        val readiness = bridge.checkKernelAndManagerReady(handle, managerPackage)
        if (readiness !is KernelReadyState.Ready) {
            val (ksuVer, reason) = when (readiness) {
                is KernelReadyState.NotActive -> readiness.kernelVersion to readiness.reason
                is KernelReadyState.NotManager -> readiness.kernelVersion to readiness.reason
                is KernelReadyState.Ready -> error("unreachable")
            }
            details.add("恢复中止: $reason")
            val log = RestoreLog(
                timestamp = now,
                timestampFormatted = formatted,
                trigger = trigger,
                managerPackage = managerPackage,
                managerVersion = managerVersionName,
                kernelSuVersion = ksuVer,
                backupCount = backup.apps.size,
                beforeCount = 0,
                successCount = 0,
                alreadyGrantedCount = 0,
                failedCount = 0,
                skippedNotInstalledCount = 0,
                summary = "恢复跳过: $reason",
                details = details
            )
            return if (trigger == Constants.TRIGGER_AUTO) {
                RestoreOutcome.Skipped(reason, log)
            } else {
                RestoreOutcome.Failure(log, "KSU授权恢复失败：$reason")
            }
        }

        details.add("内核就绪: version=${readiness.kernelVersion}, auth=${readiness.managerAuthMethod}")

        val uidByPackage = HashMap<String, Int>()
        candidates.forEach { c ->
            if (c.packageName.isNotBlank() && c.uid >= 0) {
                uidByPackage[c.packageName] = c.uid
            }
        }
        uidByPackage.putIfAbsent(Constants.SHELL_PACKAGE_NAME, Constants.SHELL_UID)

        val currentRead = bridge.readAuthorizedApps(handle, candidates, managerPackage, uidToPackagesResolver)
        val reportedCount = currentRead.reportedSuperuserCount
        val beforeCount = if (reportedCount != null && reportedCount > currentRead.apps.size) {
            reportedCount
        } else {
            currentRead.apps.size
        }
        details.add("恢复前已授权数=$beforeCount (扫描=${currentRead.apps.size}, 内核计数=${reportedCount ?: "不支持"}), 备份数=${backup.apps.size}")
        currentRead.notes.forEach { details.add(it) }

        val targetApps = backup.apps.filter { it.packageName != managerPackage }
        val installedMissing = mutableListOf<Pair<io.github.qianyidd.ksurestore.model.BackedUpApp, Int>>()
        var alreadyCount = 0
        var skippedNotInstalled = 0

        for (app in targetApps) {
            val resolvedUid = uidByPackage[app.packageName]
            if (resolvedUid == null) {
                skippedNotInstalled++
                details.add("[未安装] ${app.appLabel} (${app.packageName})")
                continue
            }
            val currentlyAllowed = bridge.isPackageAuthorized(handle, app.packageName, resolvedUid)
            if (currentlyAllowed == true) {
                alreadyCount++
            } else {
                installedMissing.add(app to resolvedUid)
            }
        }

        if (trigger == Constants.TRIGGER_AUTO) {
            val needsRestore = beforeCount == 0 || beforeCount < targetApps.size || installedMissing.isNotEmpty()
            if (!needsRestore || installedMissing.isEmpty()) {
                val reason = if (installedMissing.isEmpty()) {
                    "当前授权名单已包含全部已安装备份项（已有 $alreadyCount 个，未安装 $skippedNotInstalled 个），无需恢复"
                } else {
                    "当前授权数充足且无需恢复"
                }
                details.add(reason)
                val log = RestoreLog(
                    timestamp = now,
                    timestampFormatted = formatted,
                    trigger = trigger,
                    managerPackage = managerPackage,
                    managerVersion = managerVersionName,
                    kernelSuVersion = readiness.kernelVersion,
                    backupCount = targetApps.size,
                    beforeCount = beforeCount,
                    successCount = 0,
                    alreadyGrantedCount = alreadyCount,
                    failedCount = 0,
                    skippedNotInstalledCount = skippedNotInstalled,
                    summary = "无需恢复（已有 $alreadyCount 个）",
                    details = details
                )
                return RestoreOutcome.Skipped(reason, log)
            }
        }

        var successCount = 0
        var failedCount = 0

        for ((app, uid) in installedMissing) {
            when (val outcome = bridge.grantAllowSu(handle, app, uid)) {
                is GrantOutcome.Granted -> {
                    successCount++
                    details.add("[成功] ${app.appLabel} (${app.packageName}, uid=$uid)")
                }
                is GrantOutcome.AlreadyGranted -> {
                    alreadyCount++
                    details.add("[已授权] ${app.appLabel} (${app.packageName}, uid=$uid)")
                }
                is GrantOutcome.Failed -> {
                    failedCount++
                    details.add("[失败] ${app.appLabel} (${app.packageName}, uid=$uid): ${outcome.reason}")
                }
            }
        }

        val totalFailedForToast = failedCount + skippedNotInstalled
        val toastMessage = buildString {
            append("KSU授权恢复：成功 $successCount 个，失败 $totalFailedForToast 个")
            if (skippedNotInstalled > 0) {
                append("（未安装 $skippedNotInstalled）")
            }
            if (alreadyCount > 0 && successCount == 0 && totalFailedForToast == 0) {
                append("（全部已授权 $alreadyCount 个）")
            } else if (alreadyCount > 0) {
                append("，已有 $alreadyCount 个")
            }
        }

        val summary = "成功 $successCount 个，失败 $failedCount 个，已有 $alreadyCount 个，未安装 $skippedNotInstalled 个"
        val log = RestoreLog(
            timestamp = now,
            timestampFormatted = formatted,
            trigger = trigger,
            managerPackage = managerPackage,
            managerVersion = managerVersionName,
            kernelSuVersion = readiness.kernelVersion,
            backupCount = targetApps.size,
            beforeCount = beforeCount,
            successCount = successCount,
            alreadyGrantedCount = alreadyCount,
            failedCount = failedCount,
            skippedNotInstalledCount = skippedNotInstalled,
            summary = summary,
            details = details
        )
        return RestoreOutcome.Completed(log, toastMessage)
    }

    fun buildProbeFailureLog(
        trigger: String,
        managerPackage: String,
        managerVersionName: String,
        failure: ProbeResult.Failed
    ): RestoreLog {
        val now = clock()
        return RestoreLog(
            timestamp = now,
            timestampFormatted = AllowlistBackup.formatTimestamp(now),
            trigger = trigger,
            managerPackage = managerPackage,
            managerVersion = managerVersionName,
            kernelSuVersion = -1,
            backupCount = 0,
            beforeCount = 0,
            successCount = 0,
            alreadyGrantedCount = 0,
            failedCount = 1,
            skippedNotInstalledCount = 0,
            summary = "反射接口不兼容：缺少 ${failure.missingSymbols.joinToString(", ")}",
            details = listOf(
                "触发方式: $trigger",
                "管理器包名: $managerPackage ($managerVersionName)",
                failure.detail,
                "建议: 请检查 KernelSU 管理器版本或查看 README 排查章节"
            )
        )
    }
}
