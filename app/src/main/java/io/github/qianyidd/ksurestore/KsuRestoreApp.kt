package io.github.qianyidd.ksurestore

import android.app.Application
import android.content.Context
import android.util.Log
import io.github.qianyidd.ksurestore.common.Constants
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.CopyOnWriteArraySet

class KsuRestoreApp : Application(), XposedServiceHelper.OnServiceListener {

    interface ServiceStateListener {
        fun onServiceStateChanged(service: XposedService?)
    }

    override fun onCreate() {
        super.onCreate()
        // Direct Boot safe: XposedProvider is directBootAware, so only register listener here.
        try {
            XposedServiceHelper.registerListener(this)
        } catch (t: Throwable) {
            Log.w(Constants.TAG, "注册 XposedServiceHelper 监听器失败: ${t.message}")
        }
    }

    override fun onServiceBind(service: XposedService) {
        xposedService = service
        val apiVer = runCatching { service.apiVersion }.getOrDefault(-1)
        val fwName = runCatching { service.frameworkName }.getOrDefault("unknown")
        Log.i(Constants.TAG, "已连接 XposedService: $fwName (API $apiVer)")
        listeners.forEach { listener ->
            runCatching { listener.onServiceStateChanged(service) }
        }
    }

    override fun onServiceDied(service: XposedService) {
        Log.w(Constants.TAG, "XposedService 连接断开")
        xposedService = null
        listeners.forEach { listener ->
            runCatching { listener.onServiceStateChanged(null) }
        }
    }

    companion object {
        @Volatile
        var xposedService: XposedService? = null
            private set

        private val listeners = CopyOnWriteArraySet<ServiceStateListener>()

        fun addServiceStateListener(listener: ServiceStateListener, notifyImmediately: Boolean = true) {
            listeners.add(listener)
            if (notifyImmediately) {
                listener.onServiceStateChanged(xposedService)
            }
        }

        fun removeServiceStateListener(listener: ServiceStateListener) {
            listeners.remove(listener)
        }

        fun detectInstalledManagerPackage(context: Context): String? {
            val pm = context.packageManager
            for (pkg in Constants.KNOWN_MANAGER_PACKAGES) {
                val installed = runCatching { pm.getPackageInfo(pkg, 0) }.isSuccess
                if (installed) return pkg
            }
            return null
        }
    }
}
