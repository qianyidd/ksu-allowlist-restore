package io.github.qianyidd.ksurestore.xposed

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.os.Bundle
import android.os.PersistableBundle
import android.util.Log
import io.github.qianyidd.ksurestore.common.Constants
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.util.concurrent.atomic.AtomicBoolean

class KsuRestoreModule : XposedModule() {
    @Volatile
    private var currentProcessName: String = ""

    @Volatile
    private var controller: ManagerHostController? = null

    private val hooksInstalled = AtomicBoolean(false)

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        currentProcessName = param.processName
        logMsg(
            Log.INFO,
            "模块已加载: process=${param.processName}, framework=$frameworkName($frameworkVersionCode), api=$apiVersion"
        )
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (!param.isFirstPackage) return

        val pkgName = param.packageName
        val proc = currentProcessName
        if (proc.contains(":") || (proc.isNotEmpty() && proc != pkgName)) {
            logMsg(Log.DEBUG, "跳过非主进程: process=$proc, pkg=$pkgName")
            return
        }

        if (!hooksInstalled.compareAndSet(false, true)) {
            return
        }

        logMsg(Log.INFO, "准备注入 KernelSU 管理器进程: $pkgName（不再提前跳过，异常将在管理器内面板直接显示）")

        fun ensureController(app: Application): ManagerHostController? {
            controller?.let { return it }
            return synchronized(this) {
                controller ?: runCatching {
                    ManagerHostController(
                        app = app,
                        targetClassLoader = param.classLoader,
                        managerPackage = pkgName,
                        logger = { level, msg -> logMsg(level, msg) }
                    ).also {
                        controller = it
                        it.onApplicationCreated()
                    }
                }.onFailure { t ->
                    logMsg(Log.ERROR, "初始化 ManagerHostController 失败: ${t.javaClass.simpleName}: ${t.message}")
                }.getOrNull()
            }
        }

        // Hook Instrumentation.callApplicationOnCreate(Application) instead of empty Application.onCreate()
        // to avoid ART inlining issues across Android versions.
        try {
            val callAppOnCreate = Instrumentation::class.java.getDeclaredMethod(
                "callApplicationOnCreate",
                Application::class.java
            )
            hook(callAppOnCreate)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val result = chain.proceed()
                    val app = chain.args.firstOrNull() as? Application
                    if (app != null) {
                        ensureController(app)
                    }
                    result
                }
        } catch (t: Throwable) {
            logMsg(Log.ERROR, "Hook Instrumentation.callApplicationOnCreate 失败: ${t.javaClass.simpleName}: ${t.message}")
        }

        // Hook Instrumentation.callActivityOnCreate(Activity, Bundle)
        try {
            val callActOnCreate = Instrumentation::class.java.getDeclaredMethod(
                "callActivityOnCreate",
                Activity::class.java,
                Bundle::class.java
            )
            hook(callActOnCreate)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val result = chain.proceed()
                    val activity = chain.args.firstOrNull() as? Activity
                    if (activity != null) {
                        ensureController(activity.application)?.onActivityCreated(activity)
                    }
                    result
                }
        } catch (t: Throwable) {
            logMsg(Log.ERROR, "Hook Instrumentation.callActivityOnCreate(Activity, Bundle) 失败: ${t.javaClass.simpleName}: ${t.message}")
        }

        // Hook Instrumentation.callActivityOnCreate(Activity, Bundle, PersistableBundle)
        try {
            val callActOnCreatePersistable = Instrumentation::class.java.getDeclaredMethod(
                "callActivityOnCreate",
                Activity::class.java,
                Bundle::class.java,
                PersistableBundle::class.java
            )
            hook(callActOnCreatePersistable)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val result = chain.proceed()
                    val activity = chain.args.firstOrNull() as? Activity
                    if (activity != null) {
                        ensureController(activity.application)?.onActivityCreated(activity)
                    }
                    result
                }
        } catch (t: Throwable) {
            logMsg(Log.WARN, "Hook Instrumentation.callActivityOnCreate(..., PersistableBundle) 失败: ${t.javaClass.simpleName}: ${t.message}")
        }

        // Hook Activity.onResume() so floating pill stays attached and auto-restore retries after temp-root finishes.
        try {
            val actOnResume = Activity::class.java.getDeclaredMethod("onResume")
            hook(actOnResume)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val result = chain.proceed()
                    val activity = chain.thisObject as? Activity
                    if (activity != null) {
                        ensureController(activity.application)?.onActivityResumed(activity)
                    }
                    result
                }
        } catch (t: Throwable) {
            logMsg(Log.ERROR, "Hook Activity.onResume() 失败: ${t.javaClass.simpleName}: ${t.message}")
        }

        // Hook Activity.onDestroy() to dismiss any open dialog cleanly and avoid window leaks.
        try {
            val actOnDestroy = Activity::class.java.getDeclaredMethod("onDestroy")
            hook(actOnDestroy)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val activity = chain.thisObject as? Activity
                    if (activity != null) {
                        controller?.onActivityDestroyed(activity)
                    }
                    chain.proceed()
                }
        } catch (t: Throwable) {
            logMsg(Log.ERROR, "Hook Activity.onDestroy() 失败: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun logMsg(level: Int, message: String) {
        try {
            Log.println(level, Constants.TAG, message)
        } catch (_: Throwable) {
        }
        try {
            log(level, Constants.TAG, message)
        } catch (_: Throwable) {
        }
    }
}
