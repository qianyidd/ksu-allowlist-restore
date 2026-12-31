package io.github.qianyidd.ksurestore.ksu

import io.github.qianyidd.ksurestore.common.Constants
import io.github.qianyidd.ksurestore.model.BackedUpApp
import io.github.qianyidd.ksurestore.model.InstalledAppCandidate
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

data class NativeHandle(
    val nativesClassName: String,
    val nativesClass: Class<*>,
    val nativesInstance: Any?,
    val profileClass: Class<*>,
    val profileNoArgCtor: Constructor<*>?,
    val getVersionMethod: Method?,
    val isManagerMethod: Method?,
    val becomeManagerMethod: Method?,
    val getAllowListMethod: Method?,
    val getSuperuserCountMethod: Method?,
    val getAppProfileMethod: Method,
    val setAppProfileMethod: Method,
    val nameField: Field,
    val currentUidField: Field,
    val allowSuField: Field,
    val rootUseDefaultField: Field?,
    val nonRootUseDefaultField: Field?,
    val umountModulesField: Field?,
    val flagsField: Field?,
    val optionalWarnings: List<String>
) {
    fun describeCapabilities(): String {
        val parts = mutableListOf<String>()
        parts.add("class=$nativesClassName")
        parts.add("getVersion=${getVersionMethod != null}")
        parts.add("isManager=${isManagerMethod != null}")
        parts.add("becomeManager=${becomeManagerMethod != null}")
        parts.add("getAllowList=${getAllowListMethod != null}")
        parts.add("getSuperuserCount=${getSuperuserCountMethod != null}")
        parts.add("profile.flags=${flagsField != null}")
        return parts.joinToString(", ")
    }
}

sealed class ProbeResult {
    data class Ready(val handle: NativeHandle) : ProbeResult()
    data class Failed(
        val missingSymbols: List<String>,
        val detail: String
    ) : ProbeResult()
}

sealed class KernelReadyState {
    data class Ready(
        val kernelVersion: Int,
        val managerAuthMethod: String
    ) : KernelReadyState()

    data class NotActive(
        val kernelVersion: Int,
        val reason: String
    ) : KernelReadyState()

    data class NotManager(
        val kernelVersion: Int,
        val reason: String
    ) : KernelReadyState()
}

sealed class GrantOutcome {
    data object Granted : GrantOutcome()
    data object AlreadyGranted : GrantOutcome()
    data class Failed(val reason: String) : GrantOutcome()
}

data class ReadAllowlistResult(
    val apps: List<BackedUpApp>,
    val reportedSuperuserCount: Int?,
    val strategy: String,
    val notes: List<String>
)

fun interface UidToPackagesResolver {
    fun resolvePackagesForUid(uid: Int): List<String>
}

class KsuReflectionBridge(
    private val logger: (String) -> Unit = {}
) {
    fun candidateClassesFor(packageName: String): List<String> {
        val ordered = LinkedHashSet<String>()
        ordered.add("me.weishu.kernelsu.Natives")
        if (packageName.isNotBlank()) {
            ordered.add("$packageName.Natives")
        }
        ordered.addAll(Constants.CANDIDATE_NATIVES_CLASSES)
        return ordered.toList()
    }

    /**
     * Checks whether any candidate KernelSU Natives class exists without triggering <clinit>
     * (and therefore without loading native libraries prematurely).
     */
    fun hasCandidateNativesClass(classLoader: ClassLoader, packageName: String): String? {
        for (className in candidateClassesFor(packageName)) {
            try {
                Class.forName(className, false, classLoader)
                return className
            } catch (_: ClassNotFoundException) {
                // try next candidate
            } catch (t: Throwable) {
                logger("预探测类 $className 异常: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        return null
    }

    fun probe(classLoader: ClassLoader, packageName: String): ProbeResult {
        val candidates = candidateClassesFor(packageName)
        var nativesClass: Class<*>? = null
        var nativesClassName = ""
        val initErrors = mutableListOf<String>()

        for (name in candidates) {
            try {
                nativesClass = Class.forName(name, true, classLoader)
                nativesClassName = name
                break
            } catch (_: ClassNotFoundException) {
                // try next candidate
            } catch (t: Throwable) {
                val msg = "加载类 $name 失败: ${t.javaClass.simpleName}: ${t.message}"
                logger(msg)
                initErrors.add(msg)
            }
        }

        if (nativesClass == null) {
            val detail = if (initErrors.isNotEmpty()) {
                "候选 Natives 类均未能成功初始化: ${initErrors.joinToString("; ")}"
            } else {
                "未找到 KernelSU Natives 类，已尝试: ${candidates.joinToString(", ")}"
            }
            logger(detail)
            return ProbeResult.Failed(candidates, detail)
        }

        val missing = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        val instance = resolveSingletonInstance(nativesClass)
        val getAppProfileMethod = findMethod(
            nativesClass,
            "getAppProfile",
            String::class.java,
            Int::class.javaPrimitiveType!!
        )
        if (getAppProfileMethod == null) {
            missing.add("$nativesClassName.getAppProfile(String, int)")
        }

        // Resolve Profile class from getAppProfile return type when possible, else nested class name.
        val profileClass: Class<*>? = try {
            val ret = getAppProfileMethod?.returnType
            if (ret != null && ret != Void.TYPE && ret.name.contains("Profile")) {
                ret
            } else {
                Class.forName("$nativesClassName\$Profile", false, classLoader)
            }
        } catch (t: Throwable) {
            logger("未找到 Profile 类 $nativesClassName\$Profile: ${t.javaClass.simpleName}: ${t.message}")
            null
        }

        if (profileClass == null) {
            missing.add("$nativesClassName\$Profile")
        }

        val setAppProfileMethod = if (profileClass != null) {
            findMethod(nativesClass, "setAppProfile", profileClass)
                ?: run {
                    missing.add("$nativesClassName.setAppProfile(${profileClass.name})")
                    null
                }
        } else {
            missing.add("$nativesClassName.setAppProfile(Profile)")
            null
        }

        val nameField = profileClass?.let { findField(it, "name") }
        val currentUidField = profileClass?.let { findField(it, "currentUid") }
        val allowSuField = profileClass?.let { findField(it, "allowSu") }

        if (profileClass != null) {
            if (nameField == null) missing.add("${profileClass.name}.name")
            if (currentUidField == null) missing.add("${profileClass.name}.currentUid")
            if (allowSuField == null) missing.add("${profileClass.name}.allowSu")
        }

        if (missing.isNotEmpty()) {
            val detail = "KernelSU 反射接口不匹配，缺少以下符号: ${missing.joinToString(", ")}"
            logger(detail)
            return ProbeResult.Failed(missing, detail)
        }

        // Check static/instance calling requirement
        val needsInstance = !Modifier.isStatic(getAppProfileMethod!!.modifiers) ||
            !Modifier.isStatic(setAppProfileMethod!!.modifiers)
        if (needsInstance && instance == null) {
            val symbol = "$nativesClassName.INSTANCE"
            val detail = "未找到 Kotlin object 单例字段 ($symbol)，无法调用实例方法"
            logger(detail)
            return ProbeResult.Failed(listOf(symbol), detail)
        }

        val profileNoArgCtor = try {
            profileClass!!.getDeclaredConstructor().apply { isAccessible = true }
        } catch (_: Throwable) {
            warnings.add("未找到 ${profileClass!!.name}() 无参构造器（将仅复用 getAppProfile 返回对象）")
            null
        }

        val getVersionMethod = findMethod(nativesClass, "getVersion").also {
            if (it == null) warnings.add("未找到 $nativesClassName.getVersion()")
        }
        val isManagerMethod = findMethod(nativesClass, "isManager")
        val becomeManagerMethod = findMethod(nativesClass, "becomeManager", String::class.java)
        if (isManagerMethod == null && becomeManagerMethod == null) {
            warnings.add("未找到 isManager() 或 becomeManager(String)")
        }
        val getAllowListMethod = findMethod(nativesClass, "getAllowList").also {
            if (it == null) {
                warnings.add("未找到 $nativesClassName.getAllowList()（KernelSU v3.2.0+ 已移除，将走全量包扫描模式）")
            }
        }
        val getSuperuserCountMethod = findMethod(nativesClass, "getSuperuserCount")

        val rootUseDefaultField = findField(profileClass!!, "rootUseDefault")
        val nonRootUseDefaultField = findField(profileClass, "nonRootUseDefault")
        val umountModulesField = findField(profileClass, "umountModules")
        val flagsField = findField(profileClass, "flags")

        val handle = NativeHandle(
            nativesClassName = nativesClassName,
            nativesClass = nativesClass,
            nativesInstance = instance,
            profileClass = profileClass,
            profileNoArgCtor = profileNoArgCtor,
            getVersionMethod = getVersionMethod,
            isManagerMethod = isManagerMethod,
            becomeManagerMethod = becomeManagerMethod,
            getAllowListMethod = getAllowListMethod,
            getSuperuserCountMethod = getSuperuserCountMethod,
            getAppProfileMethod = getAppProfileMethod,
            setAppProfileMethod = setAppProfileMethod!!,
            nameField = nameField!!,
            currentUidField = currentUidField!!,
            allowSuField = allowSuField!!,
            rootUseDefaultField = rootUseDefaultField,
            nonRootUseDefaultField = nonRootUseDefaultField,
            umountModulesField = umountModulesField,
            flagsField = flagsField,
            optionalWarnings = warnings
        )

        logger("KernelSU 反射探测成功: ${handle.describeCapabilities()}")
        warnings.forEach { logger("探测提示: $it") }
        return ProbeResult.Ready(handle)
    }

    fun checkKernelAndManagerReady(handle: NativeHandle, managerPackage: String): KernelReadyState {
        var kernelVersion = -1
        if (handle.getVersionMethod != null) {
            try {
                val ver = invokeMethod(handle.getVersionMethod, handle.nativesInstance)
                if (ver is Int) {
                    kernelVersion = ver
                }
            } catch (t: Throwable) {
                logger("调用 getVersion() 失败: ${t.javaClass.simpleName}: ${t.message}")
                return KernelReadyState.NotActive(-1, "调用 getVersion() 异常: ${t.message}")
            }
            if (kernelVersion <= 0) {
                return KernelReadyState.NotActive(
                    kernelVersion,
                    "KernelSU 内核驱动未激活（version=$kernelVersion），请先完成临时提权加载"
                )
            }
        }

        if (handle.isManagerMethod != null) {
            return try {
                val ok = invokeMethod(handle.isManagerMethod, handle.nativesInstance) as? Boolean ?: false
                if (ok) {
                    KernelReadyState.Ready(kernelVersion, "isManager()")
                } else {
                    KernelReadyState.NotManager(
                        kernelVersion,
                        "Natives.isManager() 返回 false（当前管理器未被内核识别）"
                    )
                }
            } catch (t: Throwable) {
                logger("调用 isManager() 失败: ${t.javaClass.simpleName}: ${t.message}")
                KernelReadyState.NotManager(kernelVersion, "调用 isManager() 异常: ${t.message}")
            }
        }

        if (handle.becomeManagerMethod != null) {
            return try {
                val ok = invokeMethod(handle.becomeManagerMethod, handle.nativesInstance, managerPackage) as? Boolean ?: false
                if (ok) {
                    KernelReadyState.Ready(kernelVersion, "becomeManager($managerPackage)")
                } else {
                    KernelReadyState.NotManager(
                        kernelVersion,
                        "Natives.becomeManager($managerPackage) 返回 false"
                    )
                }
            } catch (t: Throwable) {
                logger("调用 becomeManager() 失败: ${t.javaClass.simpleName}: ${t.message}")
                KernelReadyState.NotManager(kernelVersion, "调用 becomeManager() 异常: ${t.message}")
            }
        }

        // Neither isManager nor becomeManager exists: proceed cautiously if kernelVersion > 0 or unknown.
        return KernelReadyState.Ready(kernelVersion, "none(version-only)")
    }

    fun getSuperuserCount(handle: NativeHandle): Int? {
        val m = handle.getSuperuserCountMethod ?: return null
        return try {
            invokeMethod(m, handle.nativesInstance) as? Int
        } catch (t: Throwable) {
            logger("调用 getSuperuserCount() 失败: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    fun isPackageAuthorized(handle: NativeHandle, packageName: String, uid: Int): Boolean? {
        return try {
            val profile = invokeMethod(handle.getAppProfileMethod, handle.nativesInstance, packageName, uid)
                ?: return false
            handle.allowSuField.getBoolean(profile)
        } catch (t: Throwable) {
            logger("读取 $packageName (uid=$uid) Profile 失败: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    fun readAuthorizedApps(
        handle: NativeHandle,
        candidates: List<InstalledAppCandidate>,
        managerPackage: String,
        uidToPackagesResolver: UidToPackagesResolver? = null
    ): ReadAllowlistResult {
        val notes = mutableListOf<String>()
        val candidateByPkg = LinkedHashMap<String, InstalledAppCandidate>()
        val candidatesByUid = HashMap<Int, MutableList<InstalledAppCandidate>>()

        for (c in candidates) {
            if (c.packageName.isBlank() || c.packageName == managerPackage) continue
            candidateByPkg.putIfAbsent(c.packageName, c)
            candidatesByUid.getOrPut(c.uid) { mutableListOf() }.add(c)
        }

        val superuserCount = getSuperuserCount(handle)
        val authorizedMap = LinkedHashMap<String, BackedUpApp>()
        var strategy = "full-scan"

        // Fast path: KernelSU <= v3.1.0 & KernelSU-Next expose getAllowList(): IntArray
        val allowListMethod = handle.getAllowListMethod
        if (allowListMethod != null) {
            try {
                val uids = invokeMethod(allowListMethod, handle.nativesInstance) as? IntArray
                if (uids != null) {
                    strategy = "getAllowList(${uids.size} uids)"
                    for (uid in uids) {
                        if (uid < 0) continue
                        val pkgCandidates = LinkedHashSet<String>()
                        uidToPackagesResolver?.resolvePackagesForUid(uid)?.forEach { pkg ->
                            if (pkg.isNotBlank() && pkg != managerPackage) pkgCandidates.add(pkg)
                        }
                        candidatesByUid[uid]?.forEach { pkgCandidates.add(it.packageName) }
                        if (uid == Constants.SHELL_UID) {
                            pkgCandidates.add(Constants.SHELL_PACKAGE_NAME)
                        }
                        for (pkg in pkgCandidates) {
                            val profile = invokeGetAppProfileSafe(handle, pkg, uid) ?: continue
                            val allowSu = readBooleanFieldSafe(handle.allowSuField, profile, "allowSu") ?: false
                            if (!allowSu) continue
                            val label = candidateByPkg[pkg]?.appLabel ?: if (pkg == Constants.SHELL_PACKAGE_NAME) "Shell" else pkg
                            authorizedMap[pkg] = BackedUpApp(
                                packageName = pkg,
                                uid = uid,
                                appLabel = label,
                                rootUseDefault = readBooleanFieldSafe(handle.rootUseDefaultField, profile, "rootUseDefault") ?: true,
                                umountModules = readBooleanFieldSafe(handle.umountModulesField, profile, "umountModules") ?: false
                            )
                        }
                    }
                    if (uids.isEmpty()) {
                        notes.add("getAllowList() 返回空数组")
                    } else if (authorizedMap.isEmpty()) {
                        notes.add("getAllowList() 返回 ${uids.size} 个 UID 但未解析到已授权包名，回退全量扫描")
                    }
                }
            } catch (t: Throwable) {
                notes.add("调用 getAllowList() 失败 (${t.javaClass.simpleName}: ${t.message})，回退全量扫描")
                logger(notes.last())
            }
        }

        // Universal scan path (required on official KernelSU v3.2.0+, or fallback when fast path found nothing despite non-zero count)
        val shouldFullScan = allowListMethod == null ||
            (authorizedMap.isEmpty() && (superuserCount == null || superuserCount > 0))
        if (shouldFullScan) {
            strategy = if (allowListMethod == null) "full-scan(no-getAllowList)" else "full-scan(fallback)"
            val scanTargets = LinkedHashMap<String, InstalledAppCandidate>(candidateByPkg)
            scanTargets.putIfAbsent(
                Constants.SHELL_PACKAGE_NAME,
                InstalledAppCandidate(Constants.SHELL_PACKAGE_NAME, Constants.SHELL_UID, "Shell")
            )
            for (c in scanTargets.values) {
                val profile = invokeGetAppProfileSafe(handle, c.packageName, c.uid) ?: continue
                val allowSu = readBooleanFieldSafe(handle.allowSuField, profile, "allowSu") ?: false
                if (!allowSu) continue
                authorizedMap[c.packageName] = BackedUpApp(
                    packageName = c.packageName,
                    uid = c.uid,
                    appLabel = c.appLabel,
                    rootUseDefault = readBooleanFieldSafe(handle.rootUseDefaultField, profile, "rootUseDefault") ?: true,
                    umountModules = readBooleanFieldSafe(handle.umountModulesField, profile, "umountModules") ?: false
                )
            }
        }

        if (superuserCount != null && superuserCount > authorizedMap.size) {
            notes.add("提示: 内核报告已授权数量=$superuserCount，当前扫描识别到=${authorizedMap.size}（可能缺少部分包可见性或含多用户应用）")
        }

        val sorted = authorizedMap.values.sortedBy { it.appLabel.lowercase() }
        return ReadAllowlistResult(
            apps = sorted,
            reportedSuperuserCount = superuserCount,
            strategy = strategy,
            notes = notes
        )
    }

    fun grantAllowSu(
        handle: NativeHandle,
        app: BackedUpApp,
        resolvedUid: Int
    ): GrantOutcome {
        if (resolvedUid < Constants.SHELL_UID && resolvedUid != Constants.SYSTEM_UID) {
            return GrantOutcome.Failed("拒绝授予低权限系统 UID=$resolvedUid（KernelSU 安全限制）")
        }
        return try {
            val existing = invokeGetAppProfileSafe(handle, app.packageName, resolvedUid)
            if (existing != null) {
                val alreadyAllowed = readBooleanFieldSafe(handle.allowSuField, existing, "allowSu") ?: false
                if (alreadyAllowed) {
                    return GrantOutcome.AlreadyGranted
                }
            }

            // Always reuse the Profile returned by getAppProfile so version-specific defaults (context, flags) stay valid.
            val profile = existing ?: handle.profileNoArgCtor?.newInstance()
                ?: return GrantOutcome.Failed("getAppProfile 返回 null 且缺少 Profile() 无参构造器")

            handle.nameField.set(profile, app.packageName)
            handle.currentUidField.setInt(profile, resolvedUid)
            handle.allowSuField.setBoolean(profile, true)
            handle.rootUseDefaultField?.setBoolean(profile, app.rootUseDefault)

            val ok = invokeMethod(handle.setAppProfileMethod, handle.nativesInstance, profile) as? Boolean ?: false
            if (ok) {
                GrantOutcome.Granted
            } else {
                GrantOutcome.Failed("Natives.setAppProfile 返回 false (pkg=${app.packageName}, uid=$resolvedUid)")
            }
        } catch (t: Throwable) {
            val reason = "反射调用 setAppProfile 失败 (pkg=${app.packageName}, uid=$resolvedUid): ${t.javaClass.simpleName}: ${t.message}"
            logger(reason)
            GrantOutcome.Failed(reason)
        }
    }

    private fun invokeGetAppProfileSafe(handle: NativeHandle, pkg: String, uid: Int): Any? {
        return try {
            invokeMethod(handle.getAppProfileMethod, handle.nativesInstance, pkg, uid)
        } catch (t: Throwable) {
            logger("调用 getAppProfile($pkg, $uid) 失败: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    private fun readBooleanFieldSafe(field: Field?, target: Any, fieldName: String): Boolean? {
        if (field == null) return null
        return try {
            field.getBoolean(target)
        } catch (t: Throwable) {
            logger("读取 Profile.$fieldName 失败: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    private fun resolveSingletonInstance(nativesClass: Class<*>): Any? {
        try {
            val instanceField = nativesClass.getDeclaredField("INSTANCE")
            if (Modifier.isStatic(instanceField.modifiers)) {
                instanceField.isAccessible = true
                return instanceField.get(null)
            }
        } catch (_: NoSuchFieldException) {
            // Fall through to self-typed static field scan
        } catch (t: Throwable) {
            logger("读取 INSTANCE 字段失败: ${t.javaClass.simpleName}: ${t.message}")
        }

        return try {
            nativesClass.declaredFields.firstOrNull { field ->
                Modifier.isStatic(field.modifiers) && field.type == nativesClass
            }?.apply {
                isAccessible = true
            }?.get(null)
        } catch (t: Throwable) {
            logger("扫描静态单例字段失败: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    private fun findMethod(clazz: Class<*>, name: String, vararg paramTypes: Class<*>): Method? {
        return try {
            clazz.getDeclaredMethod(name, *paramTypes).apply { isAccessible = true }
        } catch (_: NoSuchMethodException) {
            null
        } catch (t: Throwable) {
            logger("查找方法 ${clazz.name}.$name 异常: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    private fun findField(clazz: Class<*>, name: String): Field? {
        return try {
            clazz.getDeclaredField(name).apply { isAccessible = true }
        } catch (_: NoSuchFieldException) {
            null
        } catch (t: Throwable) {
            logger("查找字段 ${clazz.name}.$name 异常: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    private fun invokeMethod(method: Method, instance: Any?, vararg args: Any?): Any? {
        val receiver = if (Modifier.isStatic(method.modifiers)) null else instance
        return method.invoke(receiver, *args)
    }
}
