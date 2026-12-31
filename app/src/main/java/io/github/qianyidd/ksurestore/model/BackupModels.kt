package io.github.qianyidd.ksurestore.model

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class BackedUpApp(
    val packageName: String,
    val uid: Int,
    val appLabel: String,
    val rootUseDefault: Boolean = true,
    val umountModules: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("packageName", packageName)
        put("uid", uid)
        put("appLabel", appLabel)
        put("rootUseDefault", rootUseDefault)
        put("umountModules", umountModules)
    }

    companion object {
        fun fromJson(obj: JSONObject?): BackedUpApp? {
            if (obj == null) return null
            val pkg = obj.optString("packageName", "").trim()
            if (pkg.isEmpty()) return null
            val uid = obj.optInt("uid", -1)
            val label = obj.optString("appLabel", pkg).ifBlank { pkg }
            val rootUseDefault = obj.optBoolean("rootUseDefault", true)
            val umountModules = obj.optBoolean("umountModules", false)
            return BackedUpApp(
                packageName = pkg,
                uid = uid,
                appLabel = label,
                rootUseDefault = rootUseDefault,
                umountModules = umountModules
            )
        }
    }
}

data class AllowlistBackup(
    val schemaVersion: Int = 1,
    val updatedAt: Long,
    val updatedAtFormatted: String,
    val managerPackage: String,
    val managerVersionName: String,
    val managerVersionCode: Long,
    val kernelSuVersion: Int,
    val apps: List<BackedUpApp>
) {
    fun toJsonString(): String {
        val array = JSONArray()
        apps.forEach { array.put(it.toJson()) }
        return JSONObject().apply {
            put("schemaVersion", schemaVersion)
            put("updatedAt", updatedAt)
            put("updatedAtFormatted", updatedAtFormatted)
            put("managerPackage", managerPackage)
            put("managerVersionName", managerVersionName)
            put("managerVersionCode", managerVersionCode)
            put("kernelSuVersion", kernelSuVersion)
            put("apps", array)
        }.toString(2)
    }

    companion object {
        fun formatTimestamp(ts: Long): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
            return fmt.format(Date(ts))
        }

        fun fromJsonString(raw: String?, onError: ((String) -> Unit)? = null): AllowlistBackup? {
            if (raw.isNullOrBlank()) return null
            return try {
                val obj = JSONObject(raw)
                val appsJson = obj.optJSONArray("apps") ?: JSONArray()
                val apps = mutableListOf<BackedUpApp>()
                val seen = HashSet<String>()
                for (i in 0 until appsJson.length()) {
                    val app = BackedUpApp.fromJson(appsJson.optJSONObject(i)) ?: continue
                    if (seen.add(app.packageName)) {
                        apps.add(app)
                    }
                }
                val updatedAt = obj.optLong("updatedAt", 0L)
                val formatted = obj.optString("updatedAtFormatted", "").ifBlank {
                    if (updatedAt > 0L) formatTimestamp(updatedAt) else "未知时间"
                }
                AllowlistBackup(
                    schemaVersion = obj.optInt("schemaVersion", 1),
                    updatedAt = updatedAt,
                    updatedAtFormatted = formatted,
                    managerPackage = obj.optString("managerPackage", ""),
                    managerVersionName = obj.optString("managerVersionName", ""),
                    managerVersionCode = obj.optLong("managerVersionCode", 0L),
                    kernelSuVersion = obj.optInt("kernelSuVersion", -1),
                    apps = apps
                )
            } catch (t: Throwable) {
                onError?.invoke("解析 backup JSON 失败: ${t.message}")
                null
            }
        }
    }
}

data class RestoreLog(
    val timestamp: Long,
    val timestampFormatted: String,
    val trigger: String,
    val managerPackage: String,
    val managerVersion: String,
    val kernelSuVersion: Int,
    val backupCount: Int,
    val beforeCount: Int,
    val successCount: Int,
    val alreadyGrantedCount: Int,
    val failedCount: Int,
    val skippedNotInstalledCount: Int,
    val summary: String,
    val details: List<String>
) {
    fun toJsonString(): String {
        val detailsArray = JSONArray()
        details.forEach { detailsArray.put(it) }
        return JSONObject().apply {
            put("timestamp", timestamp)
            put("timestampFormatted", timestampFormatted)
            put("trigger", trigger)
            put("managerPackage", managerPackage)
            put("managerVersion", managerVersion)
            put("kernelSuVersion", kernelSuVersion)
            put("backupCount", backupCount)
            put("beforeCount", beforeCount)
            put("successCount", successCount)
            put("alreadyGrantedCount", alreadyGrantedCount)
            put("failedCount", failedCount)
            put("skippedNotInstalledCount", skippedNotInstalledCount)
            put("summary", summary)
            put("details", detailsArray)
        }.toString(2)
    }

    companion object {
        fun fromJsonString(raw: String?, onError: ((String) -> Unit)? = null): RestoreLog? {
            if (raw.isNullOrBlank()) return null
            return try {
                val obj = JSONObject(raw)
                val detailsArr = obj.optJSONArray("details") ?: JSONArray()
                val details = mutableListOf<String>()
                for (i in 0 until detailsArr.length()) {
                    details.add(detailsArr.optString(i, ""))
                }
                val ts = obj.optLong("timestamp", 0L)
                val formatted = obj.optString("timestampFormatted", "").ifBlank {
                    if (ts > 0L) AllowlistBackup.formatTimestamp(ts) else "未知时间"
                }
                RestoreLog(
                    timestamp = ts,
                    timestampFormatted = formatted,
                    trigger = obj.optString("trigger", "UNKNOWN"),
                    managerPackage = obj.optString("managerPackage", ""),
                    managerVersion = obj.optString("managerVersion", ""),
                    kernelSuVersion = obj.optInt("kernelSuVersion", -1),
                    backupCount = obj.optInt("backupCount", 0),
                    beforeCount = obj.optInt("beforeCount", 0),
                    successCount = obj.optInt("successCount", 0),
                    alreadyGrantedCount = obj.optInt("alreadyGrantedCount", 0),
                    failedCount = obj.optInt("failedCount", 0),
                    skippedNotInstalledCount = obj.optInt("skippedNotInstalledCount", 0),
                    summary = obj.optString("summary", ""),
                    details = details
                )
            } catch (t: Throwable) {
                onError?.invoke("解析 restore log JSON 失败: ${t.message}")
                null
            }
        }
    }
}

data class InstalledAppCandidate(
    val packageName: String,
    val uid: Int,
    val appLabel: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("packageName", packageName)
        put("uid", uid)
        put("appLabel", appLabel)
    }

    companion object {
        fun listToJsonString(list: List<InstalledAppCandidate>): String {
            val arr = JSONArray()
            list.forEach { arr.put(it.toJson()) }
            return arr.toString()
        }

        fun listFromJsonString(raw: String?, onError: ((String) -> Unit)? = null): List<InstalledAppCandidate> {
            if (raw.isNullOrBlank()) return emptyList()
            return try {
                val arr = JSONArray(raw)
                val result = mutableListOf<InstalledAppCandidate>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val pkg = obj.optString("packageName", "").trim()
                    val uid = obj.optInt("uid", -1)
                    if (pkg.isEmpty() || uid < 0) continue
                    val label = obj.optString("appLabel", pkg).ifBlank { pkg }
                    result.add(InstalledAppCandidate(pkg, uid, label))
                }
                result
            } catch (t: Throwable) {
                onError?.invoke("解析已安装应用列表失败: ${t.message}")
                emptyList()
            }
        }
    }
}

data class ModuleConfig(
    val autoRestoreEnabled: Boolean = true,
    val targetManagerPackage: String = "me.weishu.kernelsu"
) {
    fun toJsonString(): String = JSONObject().apply {
        put("autoRestoreEnabled", autoRestoreEnabled)
        put("targetManagerPackage", targetManagerPackage)
    }.toString(2)

    companion object {
        fun fromJsonString(raw: String?, onError: ((String) -> Unit)? = null): ModuleConfig? {
            if (raw.isNullOrBlank()) return null
            return try {
                val obj = JSONObject(raw)
                ModuleConfig(
                    autoRestoreEnabled = obj.optBoolean("autoRestoreEnabled", true),
                    targetManagerPackage = obj.optString("targetManagerPackage", "me.weishu.kernelsu")
                        .ifBlank { "me.weishu.kernelsu" }
                )
            } catch (t: Throwable) {
                onError?.invoke("解析 config JSON 失败: ${t.message}")
                null
            }
        }
    }
}
