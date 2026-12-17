package com.byd.ls.service

import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.byd.ls.config.GesturePrefs
import com.byd.ls.shell.ShellManager
import com.byd.ls.util.LsLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 自动点击弹窗「确定」——只针对两个白名单弹窗，其余弹窗零动作：
 *
 *  1. 开机/唤醒提示（com.byd.customserver / android.app.BydDialog）
 *     2026-12-17 车机取证：事件文本含「智能领航设置成功」；「确定」按钮（android:id/button2）
 *     中心 (960,666)。7.19 实车：节点 ACTION_CLICK 返回 true 但弹窗没关 → 7.21 起统一坐标；
 *     7.23 起第一次尝试重新先走「确定」节点（GKD clickNode 同思路，不受窗口遮挡/焦点影响），
 *     校验没关就退坐标手势，之后一直坐标手势。
 *  2. 远程导航推送弹窗（com.byd.autovoice）
 *     卡片窗口 type=SYSTEM，实车样本 Rect(96,147-673,390) / Rect(96,147-630,347)（有大有小，
 *     几何判定留容差）；getRoot 大多为 null → 坐标单点 (330,308) 覆盖大小弹窗（用户实测）。
 *
 * 状态机（7.23，按时间窗而不是次数）：
 *   检测到 → 等 100ms → 点击#1 → 100ms 校验 → 已消失 → IDLE（立即可接下一次推送）
 *                                          └→ 还在 → 点击#2 → …（每 100ms 一次，弹窗还在就继续）
 *   满 15s 还在 → 复位（下一轮 1s 轮询会重新检测到、重新开始）
 *   每次点击走无障碍 dispatchGesture（不依赖 adblib）；只有 dispatchGesture 返回 false 才退回
 *   `input tap`（adblib 特权通道，带 bypassCooldown）。
 *
 * 7.23 无障碍稳定性约束：
 *  · 1s 轮询的窗口/节点查询（rootInActiveWindow、windows）全部放 IO 线程，主线程零跨进程查询；
 *  · 轮询只在 开关打开 && 无障碍已连 && 当前没有在处理弹窗 && 屏幕亮 时跑；
 *  · 每秒的窗口签名诊断日志已删（那是每秒多次 w.root 跨进程查询 + 主线程 116ms 卡顿的来源）。
 * 开关关闭时：无定时器、无窗口轮询；无障碍事件入口只做一次 boolean 判断就返回。
 */
object PopupAutoConfirm {
    private const val TAG = "PopupAuto"

    // —— 白名单 ——
    internal const val PKG_BOOT = "com.byd.customserver"
    internal const val PKG_NAV = "com.byd.autovoice"
    internal const val BOOT_TEXT_KEY = "智能领航设置成功"
    internal const val NAV_TEXT_KEY = "是否导航"
    internal const val CONFIRM_TEXT = "确定"

    // —— 点击点（车机 1920×1080 实测）——
    internal const val BOOT_CLICK_X = 960f
    internal const val BOOT_CLICK_Y = 666f
    internal const val NAV_CLICK_X = 330f
    internal const val NAV_CLICK_Y = 308f

    // —— 节奏 ——
    private const val FIRST_CLICK_DELAY_MS = 100L   // 事件刚到就点容易点空（弹窗还没就绪），首击稍等
    private const val VERIFY_DELAY_MS = 100L
    private const val RETRY_WINDOW_MS = 15_000L      // 弹窗还在就每 VERIFY_DELAY_MS 重试一次，满 15s 复位等下一轮探测
    private const val POLL_MS = 1_000L

    internal const val KIND_NONE = 0
    internal const val KIND_BOOT = 1
    internal const val KIND_NAV = 2

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var enabled = false

    // 以下状态只在主线程读写（无障碍事件、Handler 回调、开关回调都在主线程）
    private var kind = KIND_NONE
    private var attempts = 0
    private var winId = -1
    private var pollPosted = false
    private var detectAt = 0L
    private var bootNodeTried = false
    private var pollInFlight = false
    private var blindNav = false // 导航检测来自事件文案（窗口列表不可用），点击后无法校验可见性

    fun isEnabled(): Boolean = enabled

    // =====================================================================
    //  开关 / 生命周期
    // =====================================================================

    /** 进程启动时读一次偏好（LsApp.onCreate）。 */
    fun init(ctx: Context) {
        enabled = GesturePrefs.popupAutoConfirm
        if (enabled) ensurePoll()
    }

    /** 设置页开关拨动（主线程）。 */
    fun setEnabled(ctx: Context, on: Boolean) {
        if (enabled == on) {
            if (on) ensurePoll()
            return
        }
        enabled = on
        resetState()
        if (on) {
            LsLog.i(TAG, "自动点击弹窗：开启")
            ensurePoll()
        } else {
            stopPoll()
            LsLog.i(TAG, "自动点击弹窗：关闭（停止轮询与点击）")
        }
    }

    /** 无障碍服务绑定：按偏好对齐，重新开始轮询。 */
    fun onServiceConnected() {
        enabled = GesturePrefs.popupAutoConfirm
        resetState()
        stopPoll()
        if (enabled) ensurePoll()
    }

    /** 无障碍服务解绑/销毁：撤掉全部回调（开关状态保留）。 */
    fun onServiceDisconnected() {
        resetState()
        stopPoll()
    }

    // =====================================================================
    //  入口：无障碍事件（LsAccessibilityService.onAccessibilityEvent 第一站）
    // =====================================================================

    fun onAccessibilityEvent(svc: LsAccessibilityService, event: AccessibilityEvent) {
        if (!enabled) return
        val pkg = runCatching { event.packageName?.toString() }.getOrNull() ?: return
        val type = event.eventType
        when (pkg) {
            PKG_BOOT -> {
                val text = runCatching {
                    event.text?.joinToString(" ") { it?.toString() ?: "" }
                }.getOrNull()
                LsLog.i(TAG, "事件 boot type=$type win=${event.windowId} text=${text?.replace("\n", " ")?.take(90)}")
                if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                    type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return
                if (!isBootPopupText(text)) return
                detect(KIND_BOOT, event.windowId)
            }
            PKG_NAV -> {
                LsLog.i(TAG, "事件 nav type=$type win=${event.windowId} cls=${runCatching { event.className?.toString() }.getOrNull()}")
                if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
                // 防误点：autovoice 的其它窗口（语音面板等）不能碰 —— 窗口形状命中卡片区域，或事件文案含「是否导航」才算
                val byCard = navCardWindowPresent(svc)
                if (!byCard && !isNavDialogText(eventNavText(event))) return
                detect(KIND_NAV, event.windowId, blind = !byCard)
            }
        }
    }

    // =====================================================================
    //  状态机
    // =====================================================================

    private fun detect(k: Int, evWinId: Int, blind: Boolean = false) {
        if (kind != KIND_NONE) return // 已在处理某个弹窗，不打断当前验证节奏
        kind = k
        attempts = 0
        winId = evWinId
        detectAt = SystemClock.uptimeMillis()
        bootNodeTried = false
        blindNav = blind
        LsLog.i(TAG, "检测到白名单弹窗 ${kindName(k)} win=$evWinId")
        // 弹窗刚出现时窗口可能还没布局完，立刻 dispatchGesture 容易点空；稍等再点第一下
        handler.removeCallbacks(firstClickRunnable)
        handler.postDelayed(firstClickRunnable, FIRST_CLICK_DELAY_MS)
    }

    private val firstClickRunnable = object : Runnable {
        override fun run() {
            if (!enabled || kind == KIND_NONE) return
            val svc = LsAccessibilityService.instance ?: return
            if (!LsAccessibilityService.isBinderConnected()) return
            clickOnce(svc)
        }
    }

    private fun clickOnce(svc: LsAccessibilityService) {
        attempts++
        val ok = when (kind) {
            KIND_BOOT -> {
                if (!bootNodeTried) {
                    bootNodeTried = true
                    val nodeOk = clickBootNode(svc)
                    if (nodeOk) true else tapAt(svc, BOOT_CLICK_X, BOOT_CLICK_Y)
                } else {
                    tapAt(svc, BOOT_CLICK_X, BOOT_CLICK_Y)
                }
            }
            KIND_NAV -> tapAt(svc, NAV_CLICK_X, NAV_CLICK_Y)
            else -> false
        }
        LsLog.i(TAG, "点击 ${kindName(kind)} 第 $attempts 次 -> $ok")
        handler.removeCallbacks(verifyRunnable)
        handler.postDelayed(verifyRunnable, VERIFY_DELAY_MS)
    }

    private val verifyRunnable = object : Runnable {
        override fun run() {
            if (!enabled) { resetState(); return }
            val k = kind
            if (k == KIND_NONE) return
            val svc = LsAccessibilityService.instance
            if (svc == null || !LsAccessibilityService.isBinderConnected()) { resetState(); return }
            if (blindNav) { // 窗口列表不可用时无法校验可见性：点完即复位
                LsLog.i(TAG, "盲点完成（${kindName(k)}，点击 $attempts 次；窗口列表不可用，无法校验）")
                resetState()
                return
            }
            if (!isPopupVisible(svc, k)) {
                LsLog.i(TAG, "弹窗已被点掉（${kindName(k)}，点击 $attempts 次）")
                resetState()
                return
            }
            if (SystemClock.uptimeMillis() - detectAt < RETRY_WINDOW_MS) {
                clickOnce(svc)
            } else {
                LsLog.w(TAG, "${kindName(k)} 已重试 ${RETRY_WINDOW_MS}ms（$attempts 次）仍在，复位等下一轮探测")
                resetState()
            }
        }
    }

    /**
     * 1s 轮询（兜底探测）：只在 开关开 && 无障碍已连 && 没在处理弹窗 && 屏幕亮 时跑。
     * 窗口/节点查询是跨进程同步调用，全部放 IO 线程 —— 不在主线程里卡（11:08 曾观察到主线程
     * Slow dispatch 116ms，来源就是轮询里的窗口查询）。开关关闭时不存在这个回调。
     */
    private val pollRunnable = object : Runnable {
        override fun run() {
            pollPosted = false
            if (!enabled) return
            val svc = LsAccessibilityService.instance
            if (svc != null && LsAccessibilityService.isBinderConnected() && kind == KIND_NONE &&
                !pollInFlight && isScreenOn(svc)) {
                pollInFlight = true
                scope.launch {
                    val hit = runCatching { pollDetect(svc) }.getOrDefault(KIND_NONE)
                    handler.post {
                        pollInFlight = false
                        if (hit != KIND_NONE && enabled && kind == KIND_NONE) detect(hit, -1)
                    }
                }
            }
            ensurePoll()
        }
    }

    private fun pollDetect(svc: LsAccessibilityService): Int {
        if (rootPkg(svc) == PKG_BOOT) return KIND_BOOT
        if (navCardWindowPresent(svc)) return KIND_NAV
        return KIND_NONE
    }

    private fun isScreenOn(svc: LsAccessibilityService): Boolean {
        val pm = svc.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return runCatching { pm.isInteractive }.getOrDefault(true)
    }

    private fun ensurePoll() {
        if (!enabled || pollPosted) return
        pollPosted = true
        handler.removeCallbacks(pollRunnable)
        handler.postDelayed(pollRunnable, POLL_MS)
    }

    private fun stopPoll() {
        handler.removeCallbacks(pollRunnable)
        pollPosted = false
    }

    private fun resetState() {
        handler.removeCallbacks(firstClickRunnable)
        handler.removeCallbacks(verifyRunnable)
        kind = KIND_NONE
        attempts = 0
        winId = -1
        detectAt = 0L
        bootNodeTried = false
        blindNav = false
    }

    // =====================================================================
    //  点击实现
    // =====================================================================

    /**
     * 开机弹窗「确定」节点点击：在活动窗口 root 里找 text=「确定」的可点节点直接 ACTION_CLICK。
     * 节点动作不经过全屏触摸分发，不受窗口遮挡/焦点影响（GKD clickNode 同思路）。
     * 7.19 实车出现过「返回 true 但弹窗没关」→ 是否生效一律由点击后的校验决定，不生效就退坐标手势。
     */
    private fun clickBootNode(svc: LsAccessibilityService): Boolean {
        val root = runCatching { svc.rootInActiveWindow }.getOrNull() ?: return false
        if (runCatching { root.packageName?.toString() }.getOrNull() != PKG_BOOT) return false
        val hits = runCatching { root.findAccessibilityNodeInfosByText(CONFIRM_TEXT) }.getOrNull().orEmpty()
        val clickable = hits.filter { runCatching { it.isClickable }.getOrDefault(false) }
        val btn = clickable.firstOrNull { isConfirmText(runCatching { it.text?.toString() }.getOrNull()) }
            ?: clickable.firstOrNull() ?: return false
        return runCatching { btn.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
    }

    /**
     * 坐标点击：每次都先走无障碍 dispatchGesture（进程内，快，实车验证可靠）；
     * 只有 dispatchGesture 返回 false（派发失败）才退回 `input tap`（adblib 特权通道，
     * 带 bypassCooldown —— 否则撞上 5 秒重探冷却会被直接跳过）。
     *
     * 实车教训（2026-12-17）：
     *  · 开机弹窗的「确定」节点 ACTION_CLICK 返回 true 但弹窗没关 → 统一坐标。
     *  · 重试若切到 adblib shell，通道断线重连+冷却期会把重试全部吞掉 → 重试一律继续 dispatchGesture。
     */
    private fun tapAt(svc: LsAccessibilityService, x: Float, y: Float): Boolean {
        val gestureOk = runCatching { dispatchTap(svc, x, y) }.getOrDefault(false)
        if (gestureOk) return true
        val ctx = svc.applicationContext
        scope.launch {
            runCatching {
                ShellManager.exec(ctx, "input tap ${x.toInt()} ${y.toInt()}", 3_000L, bypassCooldown = true)
            }.onFailure { LsLog.w(TAG, "input tap 失败: ${it.message}") }
        }
        return true
    }

    private fun dispatchTap(svc: LsAccessibilityService, x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return svc.dispatchGesture(gesture, null, null)
    }

    // =====================================================================
    //  可见性判定（点击后校验「弹窗还在不在」）
    // =====================================================================

    private fun isPopupVisible(svc: LsAccessibilityService, k: Int): Boolean = when (k) {
        KIND_BOOT -> bootVisibleByWindow(svc) || (winId > 0 && windowIdPresent(svc, winId))
        KIND_NAV -> navCardWindowPresent(svc) || (winId > 0 && windowIdPresent(svc, winId))
        else -> false
    }

    private fun rootPkg(svc: LsAccessibilityService): String? =
        runCatching { svc.rootInActiveWindow?.packageName?.toString() }.getOrNull()

    private fun windowPkg(w: AccessibilityWindowInfo): String? =
        runCatching { w.root?.packageName?.toString() }.getOrNull()

    private fun bootVisibleByWindow(svc: LsAccessibilityService): Boolean {
        if (rootPkg(svc) == PKG_BOOT) return true
        val ws = runCatching { svc.windows }.getOrNull() ?: return false
        return ws.any { windowPkg(it) == PKG_BOOT }
    }

    private fun windowIdPresent(svc: LsAccessibilityService, id: Int): Boolean {
        val ws = runCatching { svc.windows }.getOrNull() ?: return false
        return ws.any { it.id == id }
    }

    /**
     * 导航弹窗在不在：只认「形状像左上角卡片」的 SYSTEM 窗口（root 包名大多读不到，
     * 且不能用 pkg==autovoice 兜底——小迪语音自己的窗口也会带这个包名，会误点）。
     */
    private fun navCardWindowPresent(svc: LsAccessibilityService): Boolean {
        val ws = runCatching { svc.windows }.getOrNull() ?: return false
        val r = Rect()
        for (w in ws) {
            if (w.type != AccessibilityWindowInfo.TYPE_SYSTEM) continue
            val got = runCatching { w.getBoundsInScreen(r) }.isSuccess
            if (got && isNavCardBounds(r.left, r.top, r.right, r.bottom)) return true
        }
        return false
    }

    private fun eventNavText(event: AccessibilityEvent): String? =
        runCatching { event.text?.joinToString(" ") { it?.toString() ?: "" } }.getOrNull()

    // =====================================================================
    //  纯判定（单测覆盖）
    // =====================================================================

    internal fun isBootPopupText(text: String?): Boolean =
        text != null && text.contains(BOOT_TEXT_KEY)

    /** 导航推送弹窗事件文案（7.24 实车：「收到路线“上海市”\n是否导航 确定 取消」；「是否导航」恒定存在）。 */
    internal fun isNavDialogText(text: String?): Boolean =
        text != null && text.contains(NAV_TEXT_KEY)

    internal fun isConfirmText(t: String?): Boolean = t?.trim() == CONFIRM_TEXT

    /**
     * 导航弹窗卡片窗口的形状判定。实车样本 Rect(96,147-673,390)（577×243）；
     * 用户反馈弹窗「有大有小」，所以放容差：左上角在左上区域、宽高不超出卡片量级。
     * 常驻系统窗口（状态栏/导航栏/截屏遮罩等）都是全宽长条，不会命中。
     */
    internal fun isNavCardBounds(l: Int, t: Int, r: Int, b: Int): Boolean {
        val w = r - l
        val h = b - t
        return l in 0..220 && t in 60..320 && w in 300..900 && h in 100..520
    }

    private fun kindName(k: Int): String = when (k) {
        KIND_BOOT -> "开机提示"
        KIND_NAV -> "导航推送"
        else -> "无"
    }
}