# KSU 授权名单恢复模块（KSU Allowlist Restore v1.1.0）

专为 **KernelSU 临时 Root（冷启动后 `/data/adb/ksu/.allowlist` 丢失）** 场景设计的 LSPosed 模块（如华为 nova 6 临时提权方案）。

**v1.1.0 已彻底改为寄生集成在 KernelSU 管理器进程内**：
- 取消外部主界面、桌面图标、导出 `BridgeProvider` 以及跨进程心跳通信（彻底解决“收不到来自 KSU 的心跳”问题）。
- 在 KernelSU 管理器内直接注入悬浮入口 **`🛡 授权恢复`**，点击打开集成控制面板（支持暗色/亮色自适应、边缘吸附拖拽）。
- 授权读写仍**严格通过反射调用管理器内部的 `Natives` 接口**（**不直接调用内核 ioctl**）。

---

## 一、v1.1.0 修复的“无心跳”根因

在 v1.0.0 中，模块依赖外部独立 App 的导出 `BridgeProvider` + 心跳 ack 与管理器通信，在以下场景会失联：
1. **华为 EMUI / HarmonyOS 后台限制** 或 **Android 11+ 包可见性限制**，会拦截管理器进程跨进程调用模块 `ContentProvider`。
2. **`HookBuilder.setId(...)`** 是 API 102 新增方法，当框架仅实现 API 101 时可能抛异常导致 Hook 安装中断。
3. **ART 内联空 `Application.onCreate()`** 导致部分管理器版本里 `Application.onCreate` Hook 不触发。

**v1.1.0 改进**：
- 移除 `BridgeProvider`、`BroadcastReceiver` 与心跳机制，全部状态与 UI 直接运行在 KernelSU 管理器进程内。
- 移除 `.setId(...)`，兼容 API 101 与 API 102 框架。
- 改为 Hook **`Instrumentation.callApplicationOnCreate(Application)`**、`Instrumentation.callActivityOnCreate(...)`、`Activity.onResume()` 与 `Activity.onDestroy()`（`ExceptionMode.PROTECTIVE` 异常隔离）。
- 即使 `Natives` 类名探测失败，也会在管理器内挂载悬浮按钮，点击即可直接看到缺失的类/方法/字段诊断。

---

## 二、Xposed API 选型理由

本项目采用 **Modern Xposed API（`io.github.libxposed:api:102.0.0` + `io.github.libxposed:service:102.0.0`）**，而非传统 Legacy XposedBridge API 82：
1. **类型安全与异常隔离**：`hook(Executable).intercept { chain -> ... }` + `ExceptionMode.PROTECTIVE` 确保反射或 UI 异常不会崩溃宿主 KernelSU 管理器。
2. **标准元数据**：通过 `META-INF/xposed/module.prop`、`java_init.list`、`scope.list` 配置（`minApiVersion=101`、`targetApiVersion=102`、`staticScope=false`），兼容支持 API 101/102 的 LSPosed v2.x / Vector v2.2+。
3. **轻量设置辅助页**：模块本身**无桌面图标**，仅保留 LSPosed 管理器里的齿轮设置入口（利用 `XposedService` 检查作用域并一键打开 KernelSU 管理器）。

> **编译 SDK 说明**：`io.github.libxposed:api:102.0.0` 与 `service:102.0.0` 的 AAR 元数据声明 `minCompileSdk=37`，工程配置为 `compileSdk = 37`、`minSdk = 26`、`targetSdk = 34`（AGP `9.2.1` + Gradle `9.5.1`）。

---

## 三、管理器内 UI 与三层存储机制

### 1. 零资源依赖的管理器内 UI（`InManagerPanelController.kt`）
为避免模块 `R.*` 或 Material3 主题属性与 KernelSU 管理器的 Compose/Miuix/Material 界面冲突，悬浮入口与控制面板**完全使用原生 Android Framework 控件代码动态构建**（自动适配浅色/深色模式）：
- **悬浮入口 pill**：`🛡 授权恢复 (N)`，可上下拖动并自动吸附左右边缘（位置持久化保存在管理器私有缓存中），圆点颜色表示实时状态：
  - 绿色：`Natives` 接口就绪且内核已激活
  - 橙色：内核驱动尚未激活（等待临时提权完成）
  - 红色：反射接口不匹配或管理器身份校验失败
- **单击**：打开集成控制面板（实时状态与反射诊断、自动恢复开关、手动备份、手动恢复、刷新、已备份名单及每项**已授权/未授权/未安装**实时标签与移除、最近一次恢复日志与复制）。
- **长按**：一键快速手动备份。
- 自动跳过 `WebUIActivity`，并在 `Activity.onDestroy()` 安全关闭对话框防止窗口泄漏。

### 2. 三层备份持久化与包发现（`HostBackupStore.kt` + `HostShellHelper.kt`）
因 `me.weishu.kernelsu` 官方清单未声明存储权限与 `QUERY_ALL_PACKAGES`，读写备份文件采用三级策略（**授权修改仍 100% 走 `Natives` 反射**）：
1. **直接读写 `/sdcard/ksu-allowlist-backup/`**（若当前进程可直接访问）。
2. **Root Shell 回退通道**（仅用于文件读写与包枚举，带 5 秒超时保护）：优先复用管理器自带的 `libksud.so debug su -g` / `libksud.so debug su`，再回退 `su -mm` / `su`，通过 stdin + `.tmp` 原子重命名写入 `/storage/emulated/0/ksu-allowlist-backup/`（回退 `/data/media/0/ksu-allowlist-backup/`）。
3. **管理器私有缓存镜像**（`ksu_allowlist_restore_host`）：临时提权尚未完成时，面板也能秒开显示备份名单与日志。

已安装包枚举先读取 `PackageManager.getInstalledPackages(0)`（Android 8–10 全量可见），若 Root Shell 可用则额外通过 `pm list packages -U`（回退 `/data/system/packages.list`）补齐 Android 11+ 全量 `{packageName, uid}`。

---

## 四、已核对的 KernelSU 内部接口（来自官方 `tiann/KernelSU` 源码）

反射入口类按顺序自动探测：
- `me.weishu.kernelsu.Natives`（官方主包及 `.pr`/自定义 `applicationId` 默认代码命名空间）
- `<当前管理器包名>.Natives`
- `com.rifsxd.ksunext.Natives`（KernelSU-Next）
- `com.sukisu.ultra.Natives`（SukiSU Ultra）
- `org.bakasu.bakasu.Natives`（ReSukiSU / BakaSU）

| 接口 / 字段 | v0.9.5 / v1.0.x | v2.x – v3.1.0 | v3.2.0 – v3.3.2+ | 模块用法 |
| --- | :---: | :---: | :---: | --- |
| `getVersion(): Int` | ✓ | ✓ | ✓ | 判断内核驱动是否已激活（`> 0`） |
| `becomeManager(String): Boolean` | ✓ | ✗ | ✗ | 旧版管理器身份确认 |
| `isManager(): Boolean` | ✗ | ✓ | ✓ | 新版管理器身份确认 |
| `getAllowList(): IntArray` | ✓ | ✓ | ✗（已移除） | 存在时走 UID 快速路径，否则全量包扫描 |
| `getSuperuserCount(): Int` | ✗ | ✗ | ✓（v3.2.0+） | 核对扫描完整性 |
| `getAppProfile(String, Int): Profile` | ✓ | ✓ | ✓ | 读取现有 `Profile`（复用版本默认字段） |
| `setAppProfile(Profile): Boolean` | ✓ | ✓ | ✓ | 修改 `allowSu = true` 后回写授权 |
| `Profile.name / currentUid / allowSu` | ✓ | ✓ | ✓ | 必选字段 |
| `Profile.rootUseDefault / umountModules` | ✓ | ✓ | ✓ | 可选字段 |
| `Profile.flags` (`Long`) | ✗ | ✗ | ✓（v3.2.5+） | 复用返回对象，**不覆盖** |

> 安全约束：拒绝给低权限系统 UID（`uid < 2000 && uid != 1000`）授权，并排除管理器自身包名。

---

## 五、编译、安装与作用域勾选

### 编译
要求：Android Studio（支持 AGP `9.2.1` + Gradle `9.5.1`）、JDK 17/21、Android SDK `platforms;android-37.0` 与 `build-tools;37.0.0`。

```bash
cd ksu-allowlist-restore
./gradlew testDebugUnitTest assembleDebug assembleRelease --no-daemon
# Debug:   app/build/outputs/apk/debug/app-debug.apk
# Release: app/build/outputs/apk/release/app-release.apk
```

### 安装与启用
1. 安装 APK（覆盖安装 v1.0.0 即可）：
   ```bash
   adb install -r app/build/outputs/apk/release/app-release.apk
   ```
2. 打开 **LSPosed / Vector 管理器** →「模块」→ 启用「**KSU授权恢复**」。
3. 作用域**只勾选 KernelSU 管理器一个 App**（默认 `me.weishu.kernelsu`，使用分支版则勾选对应管理器）。
4. **强行停止一次 KernelSU 管理器**后重新打开：
   - 桌面不会再出现本模块的独立图标（如需检查作用域，点 LSPosed 模块页右上角齿轮图标即可）。
   - KernelSU 管理器界面边缘会出现 **`🛡 授权恢复`** 悬浮入口。

---

## 六、备份文件位置与冷启动流程

```text
/sdcard/ksu-allowlist-backup/
├── allowlist.json          # 已授权 App 备份名单
├── last_restore_log.json   # 最近一次恢复/备份详细日志
└── config.json             # 自动恢复开关配置
```

1. **首次备份**：完成临时提权 → 在 KernelSU 中授予常用 App root 权限 → 点击悬浮入口 **`🛡 授权恢复`** →「**手动备份**」。
2. **冷启动后**：重新执行临时提权 → 打开 KernelSU 管理器 → 约 0.8 秒自动检测；若当前授权为空或少于备份，则自动逐个恢复并弹 Toast：`KSU授权恢复：成功 X 个，失败 Y 个`。
   - 若打开管理器时还没执行完临时提权（内核 `version <= 0`），模块会保持橙点待命状态，等你提权完切回管理器（`onResume`）时自动重试恢复。

---

## 七、KernelSU 管理器升级后模块失效排查

1. **直接在管理器内点悬浮入口查看**：面板顶部「实时状态」与「反射探测」会直接标红提示缺失的类名、方法名或字段名（不会崩溃管理器）。
2. **抓日志排查**：
   ```bash
   adb logcat -s KsuRestore
   ```
   关注关键字：`未找到 KernelSU Natives 类`、`缺少以下符号`、`KernelSU 内核驱动未激活`、`Natives.isManager() 返回 false`、`Root Shell 执行超时`。
3. **核对上游与 APK**：
   - 使用 `jadx-gui` 搜索管理器 APK 中的 `Natives`、`getAppProfile`、`setAppProfile`、`Profile`。
   - 对照 `tiann/KernelSU` 的 `manager/app/src/main/java/me/weishu/kernelsu/Natives.kt` 与 `manager/app/src/main/cpp/jni.cc`。
4. **检查框架与作用域**：
   - 覆盖升级 KernelSU 管理器后确认 LSPosed 作用域勾选仍在，并强行停止一次管理器。
   - 若看不到悬浮入口，先确认框架版本支持 **libxposed API 101/102**，以及模块是否已开启。
5. **二次适配文件**：
   - 反射探测：[KsuReflectionBridge.kt](app/src/main/java/io/github/qianyidd/ksurestore/ksu/KsuReflectionBridge.kt)
   - 包名与候选类：[Constants.kt](app/src/main/java/io/github/qianyidd/ksurestore/common/Constants.kt)
   - 悬浮面板 UI：[InManagerPanelController.kt](app/src/main/java/io/github/qianyidd/ksurestore/xposed/InManagerPanelController.kt)
