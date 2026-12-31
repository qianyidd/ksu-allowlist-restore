package io.github.qianyidd.ksurestore.ui

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import io.github.qianyidd.ksurestore.BuildConfig
import io.github.qianyidd.ksurestore.KsuRestoreApp
import io.github.qianyidd.ksurestore.R
import io.github.qianyidd.ksurestore.common.Constants
import io.github.qianyidd.ksurestore.databinding.ActivityMainBinding
import io.github.libxposed.service.XposedService

/**
 * Minimal settings helper accessible only via LSPosed Manager's gear icon (no launcher icon).
 * All actual backup/restore controls and logs live directly inside KernelSU Manager.
 */
class MainActivity : AppCompatActivity(), KsuRestoreApp.ServiceStateListener {

    private lateinit var binding: ActivityMainBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.tvVersion.text = "版本 v${BuildConfig.VERSION_NAME} · 寄生集成版"

        binding.btnRequestScope.setOnClickListener {
            val service = KsuRestoreApp.xposedService
            if (service == null) {
                Toast.makeText(this, "尚未连接 LSPosed 框架服务，请先在 LSPosed 中启用模块", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            val targetPkg = KsuRestoreApp.detectInstalledManagerPackage(this)
                ?: Constants.DEFAULT_MANAGER_PACKAGE
            try {
                service.requestScope(listOf(targetPkg), object : XposedService.OnScopeEventListener {
                    override fun onScopeRequestApproved(approved: MutableList<String>) {
                        runOnUiThread {
                            Toast.makeText(this@MainActivity, "已获批作用域: ${approved.joinToString()}", Toast.LENGTH_SHORT).show()
                            refreshStatus(KsuRestoreApp.xposedService)
                        }
                    }

                    override fun onScopeRequestFailed(message: String) {
                        runOnUiThread {
                            Toast.makeText(this@MainActivity, "作用域申请失败: $message", Toast.LENGTH_LONG).show()
                        }
                    }
                })
            } catch (t: Throwable) {
                Toast.makeText(this, "申请作用域异常: ${t.message}", Toast.LENGTH_LONG).show()
            }
        }

        binding.btnOpenManager.setOnClickListener {
            val pkg = resolveTargetManagerPackage()
            val launch = packageManager.getLaunchIntentForPackage(pkg)
            if (launch != null) {
                runCatching { startActivity(launch) }.onFailure {
                    Toast.makeText(this, "打开 $pkg 失败: ${it.message}", Toast.LENGTH_LONG).show()
                }
            } else {
                Toast.makeText(this, "未找到已安装的 KernelSU 管理器 ($pkg)", Toast.LENGTH_LONG).show()
            }
        }

        KsuRestoreApp.addServiceStateListener(this, notifyImmediately = false)
        refreshStatus(KsuRestoreApp.xposedService)
    }

    override fun onResume() {
        super.onResume()
        refreshStatus(KsuRestoreApp.xposedService)
    }

    override fun onDestroy() {
        KsuRestoreApp.removeServiceStateListener(this)
        super.onDestroy()
    }

    override fun onServiceStateChanged(service: XposedService?) {
        runOnUiThread { refreshStatus(service) }
    }

    private fun resolveTargetManagerPackage(): String {
        val scope = runCatching { KsuRestoreApp.xposedService?.scope }.getOrNull().orEmpty()
        val fromScope = scope.firstOrNull { it.isNotBlank() }
        return fromScope
            ?: KsuRestoreApp.detectInstalledManagerPackage(this)
            ?: Constants.DEFAULT_MANAGER_PACKAGE
    }

    private fun refreshStatus(service: XposedService?) {
        val targetPkg = resolveTargetManagerPackage()
        if (service == null) {
            binding.tvFrameworkStatus.text = "框架状态：未连接（请在 LSPosed 中启用本模块并勾选管理器）"
            binding.tvFrameworkStatus.setTextColor(getColor(R.color.status_warn))
            binding.tvScopeStatus.text = "作用域：待连接后检测（目标: $targetPkg）"
            binding.tvScopeStatus.setTextColor(getColor(R.color.md_text_secondary))
            binding.btnRequestScope.visibility = View.GONE
        } else {
            val fwName = runCatching { service.frameworkName }.getOrDefault("LSPosed")
            val fwVer = runCatching { service.frameworkVersion }.getOrDefault("?")
            val apiVer = runCatching { service.apiVersion }.getOrDefault(-1)
            binding.tvFrameworkStatus.text = "框架状态：已连接 $fwName $fwVer (API $apiVer)"
            binding.tvFrameworkStatus.setTextColor(getColor(R.color.status_ok))

            val scope = runCatching { service.scope }.getOrDefault(emptyList())
            if (targetPkg in scope) {
                binding.tvScopeStatus.text = "作用域：已包含 $targetPkg"
                binding.tvScopeStatus.setTextColor(getColor(R.color.status_ok))
                binding.btnRequestScope.visibility = View.GONE
            } else {
                binding.tvScopeStatus.text = "作用域：未勾选 $targetPkg（当前: ${if (scope.isEmpty()) "空" else scope.joinToString()}）"
                binding.tvScopeStatus.setTextColor(getColor(R.color.status_warn))
                binding.btnRequestScope.visibility = View.VISIBLE
            }
        }

        binding.btnOpenManager.text = "打开 KernelSU 管理器 ($targetPkg)"
    }
}
