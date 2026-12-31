package io.github.qianyidd.ksurestore.xposed

import android.app.Activity
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.util.Log
import android.widget.Toast
import io.github.qianyidd.ksurestore.common.Constants
import io.github.qianyidd.ksurestore.ksu.BackupOutcome
import io.github.qianyidd.ksurestore.ksu.HostShellHelper
import io.github.qianyidd.ksurestore.ksu.KernelReadyState
import io.github.qianyidd.ksurestore.ksu.KsuReflectionBridge
import io.github.qianyidd.ksurestore.ksu.ProbeResult
import io.github.qianyidd.ksurestore.ksu.RestoreCoordinator
import io.github.qianyidd.ksurestore.ksu.RestoreOutcome
import io.github.qianyidd.ksurestore.ksu.UidToPackagesResolver
import io.github.qianyidd.ksurestore.model.AllowlistBackup
import io.github.qianyidd.ksurestore.model.BackedUpApp
import io.github.qianyidd.ksurestore.model.InstalledAppCandidate
import io.github.qianyidd.ksurestore.model.RestoreLog
import io.github.qianyidd.ksurestore.storage.HostBackupStore
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class PillHealth {
    UNKNOWN,
    READY,
    KERNEL_INACTIVE,
    ERROR
}

enum class AppGrantStatus {
    GRANTED,
    REVOKED,
    NOT_INSTALLED,
    UNKNOWN
}

data class BackedUpAppEntry(
    val app: BackedUpApp,
    val status: AppGrantStatus
)

data class PanelSnapshot(
    val managerPackage: String,
    val managerVersionName: String,
    val managerVersionCode: Long,
    val probeReady: Boolean,
    val probeDetail: String,
    val kernelReady: Boolean,
    val kernelVersion: Int,
    val kernelStatusText: String,
    val storageChannel: String,
    val backupFilePath: String,
    val autoRestoreEnabled: Boolean,
    val backup: AllowlistBackup?,
    val entries: List<BackedUpAppEntry>,
    val lastLog: RestoreLog?,
    val pillHealth: PillHealth
)

class ManagerHostController(
    private val app: Application,
    private val targetClassLoader: ClassLoader,
    private val managerPackage: String,
    private val logger: (Int, String) -> Unit
) {
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ksu-restore-worker").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bridge = KsuReflectionBridge { msg -> logger(Log.WARN, msg) }
    private val coordinator = RestoreCoordinator(bridge)
    private val shellHelper = HostShellHelper(
        nativeLibraryDir = runCatching { app.applicationInfo.nativeLibraryDir }.getOrNull(),
        logger = { msg -> logger(Log.WARN, msg) }
    )
    private val store = HostBackupStore(
        context = app,
        shellHelper = shellHelper,
        managerPackage = managerPackage,
        logger = { msg -> logger(Log.WARN, msg) }
    )
    private val panelController = InManagerPanelController(
        controller = this,
        store = store,
        logger = logger
    )

    private val autoRestoreInFlight = AtomicBoolean(false)
    private val autoRestoreCompleted = AtomicBoolean(false)
    private val autoRestoreDeferredForInactiveKernel = AtomicBoolean(false)
    private val initialAutoRestoreScheduled = AtomicBoolean(false)

    @Volatile
    private var cachedProbe: ProbeResult? = null

    @Volatile
    private var lastPillHealth: PillHealth = PillHealth.UNKNOWN

    @Volatile
    private var lastBackupCount: Int = 0

    fun onApplicationCreated() {
        logger(Log.INFO, "ManagerHostController 已初始化: pkg=$managerPackage")
    }

    fun onActivityCreated(activity: Activity) {
        if (shouldSkipActivity(activity)) return
        if (!isUserUnlocked()) {
            logger(Log.INFO, "用户尚未解锁，跳过挂载 UI 与自动恢复")
            return
        }
        panelController.attachToActivity(activity)
        panelController.updateBadge(lastPillHealth, lastBackupCount)

        if (initialAutoRestoreScheduled.compareAndSet(false, true)) {
            mainHandler.postDelayed({
                worker.execute {
                    tryAutoRestore()
                }
            }, 800L)
        }
    }

    fun onActivityResumed(activity: Activity) {
        if (shouldSkipActivity(activity)) return
        if (!isUserUnlocked()) return
        panelController.attachToActivity(activity)
        panelController.updateBadge(lastPillHealth, lastBackupCount)

        // If earlier auto-restore skipped because temp-root wasn't loaded yet, retry when user returns.
        if (!autoRestoreCompleted.get() && autoRestoreDeferredForInactiveKernel.get()) {
            worker.execute {
                tryAutoRestore()
            }
        }
    }

    fun onActivityDestroyed(activity: Activity) {
        panelController.onActivityDestroyed(activity)
    }

    private fun shouldSkipActivity(activity: Activity): Boolean {
        val name = activity.javaClass.name
        return name.contains("WebUI", ignoreCase = true)
    }

    private fun tryAutoRestore() {
        if (autoRestoreCompleted.get()) return
        if (!autoRestoreInFlight.compareAndSet(false, true)) return
        try {
            val probe = probeOrCached()
            val backup = store.loadBackup(allowRootFallback = true)
            lastBackupCount = backup?.apps?.size ?: 0

            val autoEnabled = store.loadAutoRestoreEnabled(allowRootFallback = true)
            if (!autoEnabled) {
                logger(Log.INFO, "自动恢复开关已关闭，跳过启动检测")
                autoRestoreCompleted.set(true)
                updateHealthFromProbe(probe)
                return
            }

            if (backup == null || backup.apps.isEmpty()) {
                logger(Log.INFO, "未发现有效备份名单，跳过自动恢复")
                autoRestoreCompleted.set(true)
                updateHealthFromProbe(probe)
                return
            }

            val (verName, _) = getManagerVersionInfo()
            if (probe !is ProbeResult.Ready) {
                val failed = probe as ProbeResult.Failed
                val log = coordinator.buildProbeFailureLog(Constants.TRIGGER_AUTO, managerPackage, verName, failed)
                store.saveRestoreLog(log)
                autoRestoreCompleted.set(true)
                lastPillHealth = PillHealth.ERROR
                panelController.updateBadge(lastPillHealth, lastBackupCount)
                return
            }

            val candidates = collectAllCandidates(includeRoot = true)
            val outcome = coordinator.performRestore(
                handle = probe.handle,
                trigger = Constants.TRIGGER_AUTO,
                backup = backup,
                managerPackage = managerPackage,
                managerVersionName = verName,
                candidates = candidates,
                uidToPackagesResolver = buildUidResolver(candidates)
            )

            when (outcome) {
                is RestoreOutcome.Completed -> {
                    autoRestoreCompleted.set(true)
                    autoRestoreDeferredForInactiveKernel.set(false)
                    lastPillHealth = PillHealth.READY
                    store.saveRestoreLog(outcome.log)
                    showToast(outcome.toastMessage)
                }
                is RestoreOutcome.Skipped -> {
                    logger(Log.INFO, "自动恢复跳过: ${outcome.reason}")
                    val notActive = outcome.reason.contains("未激活") || outcome.reason.contains("version=")
                    if (notActive) {
                        autoRestoreDeferredForInactiveKernel.set(true)
                        lastPillHealth = PillHealth.KERNEL_INACTIVE
                    } else {
                        autoRestoreCompleted.set(true)
                        autoRestoreDeferredForInactiveKernel.set(false)
                        lastPillHealth = PillHealth.READY
                    }
                    outcome.log?.let { store.saveRestoreLog(it) }
                }
                is RestoreOutcome.Failure -> {
                    autoRestoreCompleted.set(true)
                    lastPillHealth = PillHealth.ERROR
                    store.saveRestoreLog(outcome.log)
                }
            }
            panelController.updateBadge(lastPillHealth, lastBackupCount)
        } catch (t: Throwable) {
            logger(Log.ERROR, "自动恢复异常: ${t.javaClass.simpleName}: ${t.message}")
            lastPillHealth = PillHealth.ERROR
            panelController.updateBadge(lastPillHealth, lastBackupCount)
        } finally {
            autoRestoreInFlight.set(false)
        }
    }

    fun loadPanelSnapshot(callback: (PanelSnapshot) -> Unit) {
        worker.execute {
            val snap = buildSnapshot(allowRootIo = true)
            mainHandler.post { callback(snap) }
        }
    }

    fun performManualBackup(callback: (PanelSnapshot) -> Unit) {
        worker.execute {
            try {
                val (verName, verCode) = getManagerVersionInfo()
                val probe = probeOrCached()
                if (probe !is ProbeResult.Ready) {
                    val failed = probe as ProbeResult.Failed
                    val log = coordinator.buildProbeFailureLog("BACKUP", managerPackage, verName, failed)
                    store.saveRestoreLog(log)
                    showToast("KSU授权备份失败：接口不兼容，请在面板查看详情")
                } else {
                    val candidates = collectAllCandidates(includeRoot = true)
                    when (val outcome = coordinator.performBackup(
                        handle = probe.handle,
                        managerPackage = managerPackage,
                        managerVersionName = verName,
                        managerVersionCode = verCode,
                        candidates = candidates,
                        uidToPackagesResolver = buildUidResolver(candidates)
                    )) {
                        is BackupOutcome.Success -> {
                            val saveRes = store.saveBackup(outcome.backup)
                            store.saveRestoreLog(outcome.log)
                            lastBackupCount = outcome.backup.apps.size
                            lastPillHealth = PillHealth.READY
                            val toast = if (saveRes.sdcardSaved) {
                                "${outcome.toastMessage}（${saveRes.channel}）"
                            } else {
                                "${outcome.toastMessage}（仅写入私有缓存，/sdcard 写入失败）"
                            }
                            showToast(toast)
                        }
                        is BackupOutcome.Failure -> {
                            store.saveRestoreLog(outcome.log)
                            showToast(outcome.toastMessage)
                        }
                    }
                }
            } catch (t: Throwable) {
                logger(Log.ERROR, "手动备份异常: ${t.javaClass.simpleName}: ${t.message}")
                showToast("KSU授权备份异常：${t.message}")
            }
            val snap = buildSnapshot(allowRootIo = true)
            mainHandler.post { callback(snap) }
        }
    }

    fun performManualRestore(callback: (PanelSnapshot) -> Unit) {
        worker.execute {
            try {
                val (verName, _) = getManagerVersionInfo()
                val probe = probeOrCached()
                val backup = store.loadBackup(allowRootFallback = true)
                if (probe !is ProbeResult.Ready) {
                    val failed = probe as ProbeResult.Failed
                    val log = coordinator.buildProbeFailureLog(Constants.TRIGGER_MANUAL, managerPackage, verName, failed)
                    store.saveRestoreLog(log)
                    showToast("KSU授权恢复失败：接口不兼容，请在面板查看详情")
                } else {
                    val candidates = collectAllCandidates(includeRoot = true)
                    val outcome = coordinator.performRestore(
                        handle = probe.handle,
                        trigger = Constants.TRIGGER_MANUAL,
                        backup = backup,
                        managerPackage = managerPackage,
                        managerVersionName = verName,
                        candidates = candidates,
                        uidToPackagesResolver = buildUidResolver(candidates)
                    )
                    when (outcome) {
                        is RestoreOutcome.Completed -> {
                            autoRestoreCompleted.set(true)
                            autoRestoreDeferredForInactiveKernel.set(false)
                            lastPillHealth = PillHealth.READY
                            store.saveRestoreLog(outcome.log)
                            showToast(outcome.toastMessage)
                        }
                        is RestoreOutcome.Skipped -> {
                            outcome.log?.let { store.saveRestoreLog(it) }
                            showToast(outcome.toastMessage ?: outcome.reason)
                        }
                        is RestoreOutcome.Failure -> {
                            store.saveRestoreLog(outcome.log)
                            showToast(outcome.toastMessage)
                        }
                    }
                }
            } catch (t: Throwable) {
                logger(Log.ERROR, "手动恢复异常: ${t.javaClass.simpleName}: ${t.message}")
                showToast("KSU授权恢复异常：${t.message}")
            }
            val snap = buildSnapshot(allowRootIo = true)
            mainHandler.post { callback(snap) }
        }
    }

    fun setAutoRestoreEnabled(enabled: Boolean, callback: (Boolean) -> Unit) {
        worker.execute {
            val sdcardOk = store.saveAutoRestoreEnabled(enabled)
            mainHandler.post { callback(sdcardOk) }
        }
    }

    fun removeBackedUpApp(packageName: String, callback: (PanelSnapshot) -> Unit) {
        worker.execute {
            val backup = store.loadBackup(allowRootFallback = true)
            if (backup != null) {
                val now = System.currentTimeMillis()
                val updated = backup.copy(
                    updatedAt = now,
                    updatedAtFormatted = AllowlistBackup.formatTimestamp(now),
                    apps = backup.apps.filterNot { it.packageName == packageName }
                )
                val res = store.saveBackup(updated)
                lastBackupCount = updated.apps.size
                showToast(
                    if (res.sdcardSaved) "已移除并更新备份（${res.channel}）"
                    else "已从私有缓存移除（/sdcard 写入失败）"
                )
            }
            val snap = buildSnapshot(allowRootIo = false)
            mainHandler.post { callback(snap) }
        }
    }

    private fun buildSnapshot(allowRootIo: Boolean): PanelSnapshot {
        val (verName, verCode) = getManagerVersionInfo()
        val probe = probeOrCached()
        val backup = store.loadBackup(allowRootFallback = allowRootIo)
        val lastLog = store.loadRestoreLog(allowRootFallback = allowRootIo)
        val autoEnabled = store.loadAutoRestoreEnabled(allowRootFallback = allowRootIo)
        lastBackupCount = backup?.apps?.size ?: 0

        var kernelReady = false
        var kernelVersion = -1
        val kernelStatusText: String
        val pillHealth: PillHealth

        val handle = (probe as? ProbeResult.Ready)?.handle
        if (handle == null) {
            val failed = probe as ProbeResult.Failed
            kernelStatusText = "反射接口不兼容：${failed.detail}"
            pillHealth = PillHealth.ERROR
        } else {
            when (val readiness = bridge.checkKernelAndManagerReady(handle, managerPackage)) {
                is KernelReadyState.Ready -> {
                    kernelReady = true
                    kernelVersion = readiness.kernelVersion
                    kernelStatusText = "内核已激活 (version=$kernelVersion, ${readiness.managerAuthMethod})"
                    pillHealth = PillHealth.READY
                }
                is KernelReadyState.NotActive -> {
                    kernelVersion = readiness.kernelVersion
                    kernelStatusText = readiness.reason
                    pillHealth = PillHealth.KERNEL_INACTIVE
                }
                is KernelReadyState.NotManager -> {
                    kernelVersion = readiness.kernelVersion
                    kernelStatusText = readiness.reason
                    pillHealth = PillHealth.ERROR
                }
            }
        }

        val candidates = collectAllCandidates(includeRoot = allowRootIo && kernelReady)
        val uidByPkg = HashMap<String, Int>()
        candidates.forEach { uidByPkg[it.packageName] = it.uid }
        uidByPkg.putIfAbsent(Constants.SHELL_PACKAGE_NAME, Constants.SHELL_UID)

        val entries = backup?.apps.orEmpty().map { appItem ->
            val uid = uidByPkg[appItem.packageName]
            val status = when {
                uid == null -> AppGrantStatus.NOT_INSTALLED
                handle == null || !kernelReady -> AppGrantStatus.UNKNOWN
                else -> when (bridge.isPackageAuthorized(handle, appItem.packageName, uid)) {
                    true -> AppGrantStatus.GRANTED
                    false -> AppGrantStatus.REVOKED
                    null -> AppGrantStatus.UNKNOWN
                }
            }
            BackedUpAppEntry(appItem, status)
        }

        lastPillHealth = pillHealth
        panelController.updateBadge(pillHealth, lastBackupCount)

        return PanelSnapshot(
            managerPackage = managerPackage,
            managerVersionName = verName,
            managerVersionCode = verCode,
            probeReady = probe is ProbeResult.Ready,
            probeDetail = when (probe) {
                is ProbeResult.Ready -> probe.handle.describeCapabilities()
                is ProbeResult.Failed -> probe.detail
            },
            kernelReady = kernelReady,
            kernelVersion = kernelVersion,
            kernelStatusText = kernelStatusText,
            storageChannel = store.getStorageChannelSummary(),
            backupFilePath = store.getBackupFilePath(),
            autoRestoreEnabled = autoEnabled,
            backup = backup,
            entries = entries,
            lastLog = lastLog,
            pillHealth = pillHealth
        )
    }

    private fun updateHealthFromProbe(probe: ProbeResult) {
        lastPillHealth = when (probe) {
            is ProbeResult.Failed -> PillHealth.ERROR
            is ProbeResult.Ready -> {
                when (bridge.checkKernelAndManagerReady(probe.handle, managerPackage)) {
                    is KernelReadyState.Ready -> PillHealth.READY
                    is KernelReadyState.NotActive -> PillHealth.KERNEL_INACTIVE
                    is KernelReadyState.NotManager -> PillHealth.ERROR
                }
            }
        }
        panelController.updateBadge(lastPillHealth, lastBackupCount)
    }

    private fun probeOrCached(): ProbeResult {
        val current = cachedProbe
        if (current is ProbeResult.Ready) return current
        val probed = bridge.probe(targetClassLoader, managerPackage)
        cachedProbe = probed
        return probed
    }

    private fun collectAllCandidates(includeRoot: Boolean): List<InstalledAppCandidate> {
        val map = LinkedHashMap<String, InstalledAppCandidate>()
        val pm = app.packageManager

        // Source 1: manager's own PackageManager (complete on Android 8–10, partial on Android 11+)
        try {
            @Suppress("DEPRECATION")
            val packages = pm.getInstalledPackages(0)
            for (pi in packages) {
                val ai = pi.applicationInfo ?: continue
                val pkg = pi.packageName ?: continue
                val label = runCatching { ai.loadLabel(pm).toString() }.getOrDefault(pkg).ifBlank { pkg }
                map[pkg] = InstalledAppCandidate(pkg, ai.uid, label)
            }
        } catch (t: Throwable) {
            logger(Log.WARN, "读取本地已安装应用列表失败: ${t.message}")
        }

        // Source 2: root shell `pm list packages -U` (ensures full visibility on Android 11–14)
        if (includeRoot) {
            val rootPackages = shellHelper.listInstalledPackagesAsRoot()
            for ((pkg, uid) in rootPackages) {
                if (!map.containsKey(pkg)) {
                    val label = runCatching {
                        val ai = pm.getApplicationInfo(pkg, 0)
                        ai.loadLabel(pm).toString().ifBlank { pkg }
                    }.getOrDefault(pkg)
                    map[pkg] = InstalledAppCandidate(pkg, uid, label)
                }
            }
        }

        map.putIfAbsent(
            Constants.SHELL_PACKAGE_NAME,
            InstalledAppCandidate(Constants.SHELL_PACKAGE_NAME, Constants.SHELL_UID, "Shell")
        )
        return map.values.toList()
    }

    private fun buildUidResolver(candidates: List<InstalledAppCandidate>): UidToPackagesResolver {
        val pm = app.packageManager
        val byUid = HashMap<Int, MutableList<String>>()
        candidates.forEach { c ->
            byUid.getOrPut(c.uid) { mutableListOf() }.add(c.packageName)
        }
        return UidToPackagesResolver { uid ->
            val merged = LinkedHashSet<String>()
            runCatching { pm.getPackagesForUid(uid)?.forEach { merged.add(it) } }
            byUid[uid]?.forEach { merged.add(it) }
            merged.toList()
        }
    }

    private fun getManagerVersionInfo(): Pair<String, Long> {
        return try {
            val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.packageManager.getPackageInfo(managerPackage, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                app.packageManager.getPackageInfo(managerPackage, 0)
            }
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pi.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pi.versionCode.toLong()
            }
            (pi.versionName ?: "unknown") to code
        } catch (_: Throwable) {
            "unknown" to 0L
        }
    }

    private fun isUserUnlocked(): Boolean {
        return try {
            val um = app.getSystemService(UserManager::class.java)
            um?.isUserUnlocked ?: true
        } catch (_: Throwable) {
            true
        }
    }

    private fun showToast(message: String) {
        mainHandler.post {
            try {
                Toast.makeText(app, message, Toast.LENGTH_LONG).show()
            } catch (t: Throwable) {
                logger(Log.WARN, "弹 Toast 失败: ${t.message}")
            }
        }
    }
}
