package io.github.qianyidd.ksurestore.xposed

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import io.github.qianyidd.ksurestore.BuildConfig
import io.github.qianyidd.ksurestore.common.Constants
import io.github.qianyidd.ksurestore.storage.HostBackupStore
import java.lang.ref.WeakReference
import kotlin.math.abs

/**
 * Zero-resource-dependency programmatic UI injected directly inside KernelSU Manager.
 * Uses only standard android.widget.* / android.app.Dialog / GradientDrawable so it never conflicts
 * with KernelSU Manager's Compose/Miuix/Material resources or theme attributes.
 */
class InManagerPanelController(
    private val controller: ManagerHostController,
    private val store: HostBackupStore,
    private val logger: (Int, String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var currentActivityRef: WeakReference<Activity>? = null
    private var currentDialog: Dialog? = null
    private var pillViewRef: WeakReference<LinearLayout>? = null
    private var dotViewRef: WeakReference<View>? = null
    private var pillTextRef: WeakReference<TextView>? = null

    @Volatile
    private var lastHealth: PillHealth = PillHealth.UNKNOWN

    @Volatile
    private var lastCount: Int = 0

    @SuppressLint("ClickableViewAccessibility")
    fun attachToActivity(activity: Activity) {
        mainHandler.post {
            try {
                if (activity.isFinishing || activity.isDestroyed) return@post
                val decor = activity.window?.decorView as? FrameLayout ?: return@post
                currentActivityRef = WeakReference(activity)

                val existing = decor.findViewWithTag<View>(PILL_TAG)
                if (existing != null) {
                    pillViewRef = WeakReference(existing as LinearLayout)
                    dotViewRef = WeakReference(existing.findViewWithTag(DOT_TAG))
                    pillTextRef = WeakReference(existing.findViewWithTag(LABEL_TAG))
                    applyBadgeUi(lastHealth, lastCount)
                    existing.bringToFront()
                    return@post
                }

                val palette = Palette.forContext(activity)
                val pill = LinearLayout(activity).apply {
                    tag = PILL_TAG
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 8))
                    background = roundedBg(palette.pillBg, dp(activity, 22).toFloat(), palette.stroke, dp(activity, 1))
                    elevation = dp(activity, 8).toFloat()
                    isClickable = true
                    isFocusable = true
                }

                val dot = View(activity).apply {
                    tag = DOT_TAG
                    layoutParams = LinearLayout.LayoutParams(dp(activity, 8), dp(activity, 8)).apply {
                        marginEnd = dp(activity, 6)
                    }
                    background = circleBg(healthColor(lastHealth, palette))
                }
                val label = TextView(activity).apply {
                    tag = LABEL_TAG
                    text = formatPillLabel(lastCount)
                    setTextColor(palette.textPrimary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.DEFAULT_BOLD
                }
                pill.addView(dot)
                pill.addView(label)

                val lp = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                decor.addView(pill, lp)

                pillViewRef = WeakReference(pill)
                dotViewRef = WeakReference(dot)
                pillTextRef = WeakReference(label)

                decor.post {
                    positionPill(activity, decor, pill)
                }

                setupDragAndClick(activity, decor, pill)
            } catch (t: Throwable) {
                logger(Log.WARN, "挂载悬浮入口失败: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    fun onActivityDestroyed(activity: Activity) {
        if (currentActivityRef?.get() === activity) {
            runCatching { currentDialog?.dismiss() }
            currentDialog = null
            currentActivityRef = null
            pillViewRef = null
            dotViewRef = null
            pillTextRef = null
        }
    }

    fun updateBadge(health: PillHealth, backupCount: Int) {
        lastHealth = health
        lastCount = backupCount
        mainHandler.post { applyBadgeUi(health, backupCount) }
    }

    private fun applyBadgeUi(health: PillHealth, backupCount: Int) {
        val activity = currentActivityRef?.get() ?: return
        val palette = Palette.forContext(activity)
        dotViewRef?.get()?.background = circleBg(healthColor(health, palette))
        pillTextRef?.get()?.text = formatPillLabel(backupCount)
    }

    private fun formatPillLabel(count: Int): String {
        return if (count > 0) "🛡 授权恢复 ($count)" else "🛡 授权恢复"
    }

    private fun positionPill(activity: Activity, decor: FrameLayout, pill: View) {
        val w = decor.width
        val h = decor.height
        if (w <= 0 || h <= 0) return

        val (topInset, bottomInset) = safeVerticalInsets(decor, activity)
        val margin = dp(activity, 10)
        val onRight = store.isFabOnRight()
        val yFraction = store.getFabYFraction()

        val targetX = if (onRight) {
            (w - pill.width - margin).coerceAtLeast(margin).toFloat()
        } else {
            margin.toFloat()
        }
        val minY = (topInset + margin).toFloat()
        val maxY = (h - bottomInset - pill.height - margin).coerceAtLeast(topInset + margin).toFloat()
        val targetY = (h * yFraction).coerceIn(minY, maxY)

        pill.x = targetX
        pill.y = targetY
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDragAndClick(activity: Activity, decor: FrameLayout, pill: LinearLayout) {
        val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0f
        var startY = 0f
        var dragging = false
        var longPressed = false

        val longPressRunnable = Runnable {
            if (!dragging) {
                longPressed = true
                Toast.makeText(activity, "正在快速备份 KernelSU 授权名单...", Toast.LENGTH_SHORT).show()
                controller.performManualBackup { }
            }
        }

        pill.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = v.x
                    startY = v.y
                    dragging = false
                    longPressed = false
                    mainHandler.postDelayed(longPressRunnable, 600L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    if (dragging) {
                        val (topInset, bottomInset) = safeVerticalInsets(decor, activity)
                        val margin = dp(activity, 8).toFloat()
                        val maxX = (decor.width - v.width - margin).coerceAtLeast(margin)
                        val maxY = (decor.height - bottomInset - v.height - margin).coerceAtLeast(topInset + margin)
                        v.x = (startX + dx).coerceIn(margin, maxX)
                        v.y = (startY + dy).coerceIn(topInset + margin, maxY)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (dragging) {
                        val onRight = (v.x + v.width / 2f) >= (decor.width / 2f)
                        val margin = dp(activity, 10).toFloat()
                        val targetX = if (onRight) {
                            (decor.width - v.width - margin).coerceAtLeast(margin)
                        } else {
                            margin
                        }
                        v.animate().x(targetX).setDuration(140L).start()
                        val yFraction = if (decor.height > 0) (v.y / decor.height) else 0.72f
                        store.saveFabPosition(yFraction, onRight)
                    } else if (!longPressed) {
                        openPanelDialog(activity)
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    true
                }
                else -> false
            }
        }
    }

    private fun openPanelDialog(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        runCatching { currentDialog?.dismiss() }

        val palette = Palette.forContext(activity)
        val themeRes = if (palette.isDark) {
            android.R.style.Theme_DeviceDefault_Dialog_NoActionBar
        } else {
            android.R.style.Theme_DeviceDefault_Light_Dialog_NoActionBar
        }
        val dialog = Dialog(activity, themeRes)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        currentDialog = dialog

        val rootCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(palette.surface, dp(activity, 20).toFloat(), palette.stroke, dp(activity, 1))
            setPadding(dp(activity, 16), dp(activity, 14), dp(activity, 16), dp(activity, 14))
        }

        // Header
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(activity, 10))
        }
        val title = TextView(activity).apply {
            text = "KernelSU 授权恢复 v${BuildConfig.VERSION_NAME}"
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnClose = TextView(activity).apply {
            text = "✕"
            gravity = Gravity.CENTER
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(dp(activity, 10), dp(activity, 4), dp(activity, 6), dp(activity, 4))
            setOnClickListener { dialog.dismiss() }
        }
        header.addView(title)
        header.addView(btnClose)
        rootCard.addView(header)

        // Scrollable content area
        val scrollView = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            isVerticalScrollBarEnabled = true
        }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        scrollView.addView(body)
        rootCard.addView(scrollView)

        val busyBanner = TextView(activity).apply {
            text = "正在加载实时状态..."
            setTextColor(palette.accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, 0, 0, dp(activity, 8))
            visibility = View.VISIBLE
        }
        body.addView(busyBanner)

        val dynamicContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        body.addView(dynamicContainer)

        dialog.setContentView(rootCard)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val dm = activity.resources.displayMetrics
            setLayout((dm.widthPixels * 0.92f).toInt(), (dm.heightPixels * 0.84f).toInt())
        }
        dialog.setOnDismissListener {
            if (currentDialog === dialog) {
                currentDialog = null
            }
        }
        dialog.show()

        lateinit var renderSnapshot: (PanelSnapshot) -> Unit
        renderSnapshot = { snapshot ->
            if (dialog.isShowing && !activity.isFinishing && !activity.isDestroyed) {
                busyBanner.visibility = View.GONE
                populatePanelBody(
                    activity = activity,
                    container = dynamicContainer,
                    palette = palette,
                    snapshot = snapshot,
                    onBusy = { message ->
                        busyBanner.text = message
                        busyBanner.visibility = View.VISIBLE
                    },
                    onSnapshot = renderSnapshot
                )
            }
        }

        controller.loadPanelSnapshot(renderSnapshot)
    }

    private fun populatePanelBody(
        activity: Activity,
        container: LinearLayout,
        palette: Palette,
        snapshot: PanelSnapshot,
        onBusy: (String) -> Unit,
        onSnapshot: (PanelSnapshot) -> Unit
    ) {
        container.removeAllViews()

        // Card 1: Status
        val statusCard = makeCard(activity, palette)
        statusCard.addView(makeCardTitle(activity, "实时状态", palette))
        statusCard.addView(
            makeBodyLine(
                activity,
                "管理器：${snapshot.managerPackage} v${snapshot.managerVersionName} (${snapshot.managerVersionCode})",
                palette.textSecondary
            )
        )
        statusCard.addView(
            makeBodyLine(
                activity,
                "内核状态：${snapshot.kernelStatusText}",
                when (snapshot.pillHealth) {
                    PillHealth.READY -> palette.statusOk
                    PillHealth.KERNEL_INACTIVE -> palette.statusWarn
                    PillHealth.ERROR -> palette.statusError
                    PillHealth.UNKNOWN -> palette.textSecondary
                }
            )
        )
        statusCard.addView(
            makeBodyLine(
                activity,
                "反射探测：${if (snapshot.probeReady) "正常" else "异常"}\n${snapshot.probeDetail}",
                if (snapshot.probeReady) palette.statusOk else palette.statusError,
                sizeSp = 11.5f
            )
        )
        statusCard.addView(
            makeBodyLine(
                activity,
                "备份通道：${snapshot.storageChannel}\n文件：${snapshot.backupFilePath}",
                palette.textSecondary,
                sizeSp = 11.5f
            )
        )
        container.addView(statusCard)

        // Card 2: Controls
        val ctrlCard = makeCard(activity, palette)
        ctrlCard.addView(makeCardTitle(activity, "操作与开关", palette))

        val switchRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(activity, 6), 0, dp(activity, 10))
        }
        val switchLabelBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        switchLabelBox.addView(
            TextView(activity).apply {
                text = "启动自动恢复"
                setTextColor(palette.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            }
        )
        switchLabelBox.addView(
            TextView(activity).apply {
                text = "打开管理器时若授权为空或少于备份则自动恢复"
                setTextColor(palette.textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            }
        )
        val autoSwitch = Switch(activity).apply {
            isChecked = snapshot.autoRestoreEnabled
            setOnCheckedChangeListener { _, isChecked ->
                controller.setAutoRestoreEnabled(isChecked) { sdOk ->
                    val suffix = if (sdOk) "" else "（仅私有缓存）"
                    Toast.makeText(
                        activity,
                        if (isChecked) "已开启自动恢复$suffix" else "已关闭自动恢复$suffix",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
        switchRow.addView(switchLabelBox)
        switchRow.addView(autoSwitch)
        ctrlCard.addView(switchRow)

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        btnRow.addView(
            makeButton(activity, "手动备份", palette.accent, Color.WHITE, weight = 1f) {
                onBusy("正在通过 Natives 接口读取并备份...")
                controller.performManualBackup(onSnapshot)
            }
        )
        btnRow.addView(makeSpacer(activity, 8))
        btnRow.addView(
            makeButton(activity, "手动恢复", palette.btnTonalBg, palette.accent, weight = 1f) {
                onBusy("正在通过 Natives 接口恢复授权...")
                controller.performManualRestore(onSnapshot)
            }
        )
        btnRow.addView(makeSpacer(activity, 8))
        btnRow.addView(
            makeButton(activity, "刷新", palette.btnOutlineBg, palette.textPrimary, strokeColor = palette.stroke) {
                onBusy("正在刷新实时状态...")
                controller.loadPanelSnapshot(onSnapshot)
            }
        )
        ctrlCard.addView(btnRow)
        container.addView(ctrlCard)

        // Card 3: Backed up apps
        val listCard = makeCard(activity, palette)
        listCard.addView(makeCardTitle(activity, "已备份授权名单（${snapshot.entries.size}）", palette))
        val backup = snapshot.backup
        if (backup == null || snapshot.entries.isEmpty()) {
            listCard.addView(
                makeBodyLine(
                    activity,
                    "暂无备份数据。请先在 KernelSU 中授予所需 App root 权限，再点击「手动备份」。",
                    palette.textSecondary
                )
            )
        } else {
            listCard.addView(
                makeBodyLine(
                    activity,
                    "更新时间：${backup.updatedAtFormatted} | 内核版本：${backup.kernelSuVersion}",
                    palette.textSecondary,
                    sizeSp = 11.5f
                )
            )
            snapshot.entries.forEachIndexed { idx, entry ->
                if (idx > 0) {
                    listCard.addView(
                        View(activity).apply {
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                dp(activity, 1)
                            ).apply {
                                topMargin = dp(activity, 4)
                                bottomMargin = dp(activity, 4)
                            }
                            setBackgroundColor(palette.stroke)
                        }
                    )
                }
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(activity, 6), 0, dp(activity, 6))
                }
                val info = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                info.addView(
                    TextView(activity).apply {
                        text = entry.app.appLabel
                        setTextColor(palette.textPrimary)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        typeface = Typeface.DEFAULT_BOLD
                        maxLines = 1
                    }
                )
                info.addView(
                    TextView(activity).apply {
                        text = "${entry.app.packageName} (UID ${entry.app.uid})"
                        setTextColor(palette.textSecondary)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        maxLines = 1
                    }
                )

                val (statusText, statusColor) = when (entry.status) {
                    AppGrantStatus.GRANTED -> "已授权" to palette.statusOk
                    AppGrantStatus.REVOKED -> "未授权" to palette.statusWarn
                    AppGrantStatus.NOT_INSTALLED -> "未安装" to palette.statusError
                    AppGrantStatus.UNKNOWN -> "待检测" to palette.textSecondary
                }
                val badge = TextView(activity).apply {
                    text = statusText
                    setTextColor(statusColor)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(dp(activity, 6), dp(activity, 2), dp(activity, 6), dp(activity, 2))
                    background = roundedBg(Color.TRANSPARENT, dp(activity, 6).toFloat(), statusColor, dp(activity, 1))
                }

                val removeBtn = TextView(activity).apply {
                    text = "移除"
                    setTextColor(palette.statusError)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(dp(activity, 10), dp(activity, 4), dp(activity, 4), dp(activity, 4))
                    setOnClickListener {
                        AlertDialog.Builder(activity)
                            .setTitle("从备份中移除")
                            .setMessage("确定移除「${entry.app.appLabel}」(${entry.app.packageName}) 吗？")
                            .setNegativeButton("取消", null)
                            .setPositiveButton("移除") { _, _ ->
                                onBusy("正在更新备份...")
                                controller.removeBackedUpApp(entry.app.packageName, onSnapshot)
                            }
                            .show()
                    }
                }

                row.addView(info)
                row.addView(makeSpacer(activity, 6))
                row.addView(badge)
                row.addView(removeBtn)
                listCard.addView(row)
            }
        }
        container.addView(listCard)

        // Card 4: Last restore log
        val logCard = makeCard(activity, palette)
        val logHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        logHeader.addView(
            makeCardTitle(activity, "最近一次恢复日志", palette).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        val copyBtn = TextView(activity).apply {
            text = "复制日志"
            setTextColor(palette.accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(activity, 8), dp(activity, 2), dp(activity, 4), dp(activity, 2))
            setOnClickListener {
                val cm = activity.getSystemService(ClipboardManager::class.java)
                val text = buildCopyText(snapshot)
                cm?.setPrimaryClip(ClipData.newPlainText("KsuRestoreLog", text))
                Toast.makeText(activity, "日志已复制到剪贴板", Toast.LENGTH_SHORT).show()
            }
        }
        logHeader.addView(copyBtn)
        logCard.addView(logHeader)

        val log = snapshot.lastLog
        if (log == null) {
            logCard.addView(makeBodyLine(activity, "暂无备份或恢复日志。", palette.textSecondary))
        } else {
            val triggerText = when (log.trigger) {
                Constants.TRIGGER_AUTO -> "自动恢复"
                Constants.TRIGGER_MANUAL -> "手动恢复"
                "BACKUP" -> "手动备份"
                else -> log.trigger
            }
            logCard.addView(
                makeBodyLine(
                    activity,
                    "[$triggerText] ${log.timestampFormatted}\n${log.summary}",
                    palette.textPrimary,
                    sizeSp = 12.5f
                )
            )
            val hScroll = HorizontalScrollView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(activity, 6) }
                background = roundedBg(palette.logBg, dp(activity, 8).toFloat(), palette.stroke, dp(activity, 1))
                setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
            }
            val detailsView = TextView(activity).apply {
                text = log.details.joinToString("\n").ifBlank { "（无详情）" }
                setTextColor(palette.textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
            }
            hScroll.addView(detailsView)
            logCard.addView(hScroll)
        }
        container.addView(logCard)
    }

    private fun buildCopyText(snapshot: PanelSnapshot): String {
        val log = snapshot.lastLog
        return buildString {
            appendLine("=== KSU Allowlist Restore v${BuildConfig.VERSION_NAME} ===")
            appendLine("管理器: ${snapshot.managerPackage} v${snapshot.managerVersionName}")
            appendLine("内核状态: ${snapshot.kernelStatusText}")
            appendLine("反射探测: ${snapshot.probeDetail}")
            appendLine("备份通道: ${snapshot.storageChannel}")
            if (log != null) {
                appendLine("时间: ${log.timestampFormatted}")
                appendLine("触发: ${log.trigger}")
                appendLine("摘要: ${log.summary}")
                appendLine("--- 详情 ---")
                log.details.forEach { appendLine(it) }
            }
        }
    }

    private fun makeCard(context: Context, palette: Palette): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(palette.cardBg, dp(context, 14).toFloat(), palette.stroke, dp(context, 1))
            setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(context, 10)
            }
        }
    }

    private fun makeCardTitle(context: Context, text: String, palette: Palette): TextView {
        return TextView(context).apply {
            this.text = text
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(context, 4))
        }
    }

    private fun makeBodyLine(
        context: Context,
        text: String,
        color: Int,
        sizeSp: Float = 12.5f
    ): TextView {
        return TextView(context).apply {
            this.text = text
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setPadding(0, dp(context, 3), 0, dp(context, 3))
        }
    }

    private fun makeButton(
        context: Context,
        label: String,
        bgColor: Int,
        textColor: Int,
        strokeColor: Int = Color.TRANSPARENT,
        weight: Float = 0f,
        onClick: () -> Unit
    ): TextView {
        return TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
            background = roundedBg(
                bgColor,
                dp(context, 10).toFloat(),
                strokeColor,
                if (strokeColor == Color.TRANSPARENT) 0 else dp(context, 1)
            )
            layoutParams = if (weight > 0f) {
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight)
            } else {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun makeSpacer(context: Context, widthDp: Int): View {
        return View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(context, widthDp), 1)
        }
    }

    private fun safeVerticalInsets(decor: View, activity: Activity): Pair<Int, Int> {
        val insets = decor.rootWindowInsets
        if (insets != null) {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars())
                sys.top to sys.bottom
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetTop to insets.systemWindowInsetBottom
            }
        }
        return dp(activity, 28) to dp(activity, 24)
    }

    private fun healthColor(health: PillHealth, palette: Palette): Int {
        return when (health) {
            PillHealth.READY -> palette.statusOk
            PillHealth.KERNEL_INACTIVE -> palette.statusWarn
            PillHealth.ERROR -> palette.statusError
            PillHealth.UNKNOWN -> palette.textSecondary
        }
    }

    private fun roundedBg(fill: Int, radius: Float, stroke: Int, strokeWidth: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(fill)
            if (strokeWidth > 0 && stroke != Color.TRANSPARENT) {
                setStroke(strokeWidth, stroke)
            }
        }
    }

    private fun circleBg(fill: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
        }
    }

    private fun dp(context: Context, value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()
    }

    private data class Palette(
        val isDark: Boolean,
        val surface: Int,
        val cardBg: Int,
        val pillBg: Int,
        val logBg: Int,
        val stroke: Int,
        val textPrimary: Int,
        val textSecondary: Int,
        val accent: Int,
        val btnTonalBg: Int,
        val btnOutlineBg: Int,
        val statusOk: Int,
        val statusWarn: Int,
        val statusError: Int
    ) {
        companion object {
            fun forContext(context: Context): Palette {
                val night = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
                return if (night) {
                    Palette(
                        isDark = true,
                        surface = Color.parseColor("#131716"),
                        cardBg = Color.parseColor("#1D2321"),
                        pillBg = Color.parseColor("#E61D2321"),
                        logBg = Color.parseColor("#111514"),
                        stroke = Color.parseColor("#333E3A"),
                        textPrimary = Color.parseColor("#E5EAE8"),
                        textSecondary = Color.parseColor("#A7B5AF"),
                        accent = Color.parseColor("#3EA67E"),
                        btnTonalBg = Color.parseColor("#243E35"),
                        btnOutlineBg = Color.parseColor("#1D2321"),
                        statusOk = Color.parseColor("#6DD58C"),
                        statusWarn = Color.parseColor("#F6B756"),
                        statusError = Color.parseColor("#FFB4AB")
                    )
                } else {
                    Palette(
                        isDark = false,
                        surface = Color.parseColor("#F4F7F5"),
                        cardBg = Color.parseColor("#FFFFFF"),
                        pillBg = Color.parseColor("#F2FFFFFF"),
                        logBg = Color.parseColor("#EFF3F1"),
                        stroke = Color.parseColor("#D8E0DC"),
                        textPrimary = Color.parseColor("#191C1B"),
                        textSecondary = Color.parseColor("#52605A"),
                        accent = Color.parseColor("#1B6B52"),
                        btnTonalBg = Color.parseColor("#D6EFE4"),
                        btnOutlineBg = Color.parseColor("#FFFFFF"),
                        statusOk = Color.parseColor("#1B7F4B"),
                        statusWarn = Color.parseColor("#B26A00"),
                        statusError = Color.parseColor("#BA1A1A")
                    )
                }
            }
        }
    }

    companion object {
        private const val PILL_TAG = "ksu_restore_floating_pill"
        private const val DOT_TAG = "ksu_restore_floating_dot"
        private const val LABEL_TAG = "ksu_restore_floating_label"
    }
}
