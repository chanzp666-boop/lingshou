package com.byd.ls.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PowerManager
import android.os.SystemClock
import com.byd.ls.shell.BydDirect
import com.byd.ls.shell.ShellManager
import com.byd.ls.shell.ShellOutput
import com.byd.ls.util.LsLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.lang.reflect.Method

/**
 * 熄火保活（1.5.6beta7.16 新增；7.18 起特权调用改走 adblib/uid2000）。
 *
 * ACC OFF（`sys.acc_status=OFF`）期间在灵手主进程内做三件事，ACC ON 时什么都不做：
 *  1. 持 PARTIAL_WAKE_LOCK；
 *  2. 经 [ShellManager.execPrivileged]（adblib，uid2000）调
 *     `service call power 9 i64 <uptimeMillis> i32 9 s16 ACC_ON s16 com.android.shell`
 *     （IPowerManager.wakeUp，WAKE_REASON_ACCON=9，交付包 09 BootKeeper 同款节奏）；
 *     周期自适应 20s → 60s → 120s（网络/唤醒异常回落 20s）；
 *     唤醒成功后确认网络恢复；若车机装了 Tailscale 且 tun0 不在线，再按 BootKeeper
 *     流程拉一次（失败 60s 后才重试）。没装 Tailscale 的机器完全跳过这段。
 *  3. 每 20s 读背光，> 0 时 `service call power 37 null`（TurnBacklightOffWithLock）压回 0。
 *
 * 不再强制开 Wi-Fi / 定位：本车网络走蜂窝物联网，定位也无业务依赖；网络是否恢复
 * 由 ConnectivityManager 判断，不再靠 `svc wifi enable` / `location_mode 3` 硬拉。
 *
 * 为什么必须走 uid2000：app uid(10218) 没有 DEVICE_POWER 权限，7.17 的反射调用被拒
 * （Neither user 10218 nor current process has android.permission.DEVICE_POWER）。
 * 特权命令走不通时只打日志、下一轮重试，**不降级 LocalChannel**。
 *
 * 只跑在主进程；需要特权的命令全走现有 ShellManager（adblib），不新建服务/通道。
 */
object AccKeepAlive {

    private const val TAG = "AccKeepAlive"
    private const val WAKE_LOCK_TAG = "ls:accKeepAlive"
    private const val BACKLIGHT_PATH = "/sys/class/backlight/panel0-backlight/brightness"
    private const val TICK_OFF_MS = 1_000L
    private const val TICK_ON_MS = 2_000L
    private const val WAKE_PERIOD_MIN_MS = 20_000L
    private const val WAKE_PERIOD_MID_MS = 60_000L
    private const val WAKE_PERIOD_MAX_MS = 120_000L
    private const val BACKLIGHT_PERIOD_MS = 20_000L
    private const val POLL_STEP_MS = 500L
    private const val NET_WAIT_MS = 4_000L
    private const val TAILSCALE_RETRY_MS = 60_000L
    private const val TUN_WAIT_BROADCAST_MS = 5_000L
    private const val TUN_WAIT_AMSTART_MS = 8_000L
    private const val TAILSCALE_PKG = "com.tailscale.ipn"

    /** 保活路径的单条命令都要短：adblib 遇超时会把整条通道重建（2~3s 足够 service call） */
    private const val PRIV_TIMEOUT_MS = 2_500L

    /** IPowerManager.TurnBacklightOffWithLock(IBinder)，事务码 37；null binder 与 BootKeeper 一致 */
    private const val CMD_BACKLIGHT_OFF = "service call power 37 null"
    private const val CMD_TAILSCALE_BROADCAST =
        "am broadcast -f 0x20 -a com.tailscale.ipn.CONNECT_VPN -n com.tailscale.ipn/.IPNReceiver"
    private const val CMD_TAILSCALE_START = "am start -n com.tailscale.ipn/.MainActivity"
    private const val CMD_HOME = "am start -a android.intent.action.MAIN -c android.intent.category.HOME"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var appCtx: Context? = null
    private var job: Job? = null
    private var wakeJob: Job? = null
    private var darkJob: Job? = null
    private var tailscaleJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var keepAliveActive = false
    private var runToken: Any? = null
    private var lastAccOff = false

    // sys.acc_status 反射句柄
    private var sysPropGet: Method? = null
    private var sysPropFailed = false

    private var brightnessReadFailedLogged = false
    /** 上一次拉起 Tailscale 的时间（elapsedRealtime）；0 表示进入保活后还没试过 */
    private var lastTailscaleAttemptAt = 0L
    /** 只查一次包名：没装 Tailscale 的机器不走拉活分支 */
    private var tailscalePresent: Boolean? = null
    /** 上一轮 wakeUp 失败已经打过日志（避免 20s 一次刷屏） */
    private var wakeFailLogged = false

    /** 开关打开 / 进程启动时调用；幂等。 */
    @Synchronized
    fun start(ctx: Context) {
        appCtx = ctx.applicationContext
        if (job?.isActive == true) return
        lastAccOff = false
        val token = Any()
        runToken = token
        job = scope.launch { loop(token) }
        LsLog.i(TAG, "已启动（等待 ACC OFF）")
    }

    /** 开关关闭时调用：取消循环并立刻释放 wake lock。 */
    @Synchronized
    fun stop() {
        runToken = null
        job?.cancel()
        job = null
        exitKeepAliveLocked("stop")
        LsLog.i(TAG, "已停止")
    }

    private suspend fun loop(token: Any) {
        val ctx = appCtx ?: return
        try {
            while (currentCoroutineContext().isActive) {
                if (isAccOff(ctx)) {
                    enterKeepAlive(ctx, token)
                    delay(TICK_OFF_MS)
                } else {
                    exitKeepAliveForToken(token, "ACC ON")
                    delay(TICK_ON_MS)
                }
            }
        } finally {
            exitKeepAliveForToken(token, "loop end")
        }
    }

    // =====================================================================
    //  ACC 判定：优先 sys.acc_status（进程内反射，零开销）；失败退 dumpsys
    // =====================================================================
    private suspend fun isAccOff(ctx: Context): Boolean {
        val prop = accStatusProp()
        if (prop != null) {
            if (prop.equals("OFF", ignoreCase = true)) {
                lastAccOff = true
                return true
            }
            if (prop.equals("ON", ignoreCase = true)) {
                lastAccOff = false
                return false
            }
        }
        // 看门狗脚本同款判据：mDirty 的 bit0 是 ACC（1=on，0=off）
        // 不发管道命令（adblib 对带管道的复合语句有静默不执行风险），整段拿回来在进程内匹配
        val out = runCatching {
            ShellManager.execPrivileged(ctx, "dumpsys accmodemanager", PRIV_TIMEOUT_MS)
        }.getOrNull()
        if (out != null && out.exitCode == 0) {
            val m = Regex("mDirty=(\\d+)").find(out.stdout)
            if (m != null) {
                lastAccOff = m.groupValues[1] == "0"
                return lastAccOff
            }
        }
        return lastAccOff
    }

    private fun accStatusProp(): String? {
        if (sysPropFailed) return null
        return try {
            runCatching { BydDirect.bypassHiddenApi() }
            val m = sysPropGet ?: Class.forName("android.os.SystemProperties")
                .getMethod("get", String::class.java)
                .also {
                    it.isAccessible = true
                    sysPropGet = it
                }
            (m.invoke(null, "sys.acc_status") as? String)?.trim()?.takeIf { it.isNotEmpty() }
        } catch (t: Throwable) {
            sysPropFailed = true
            LsLog.w(TAG, "读 sys.acc_status 失败，改走 dumpsys 判据: ${t.cause?.message ?: t.message}")
            null
        }
    }

    // =====================================================================
    //  保活态进入 / 退出
    // =====================================================================
    @Synchronized
    private fun enterKeepAlive(ctx: Context, token: Any) {
        if (runToken !== token || keepAliveActive) return
        keepAliveActive = true
        try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
            wl.setReferenceCounted(false)
            wl.acquire()
            wakeLock = wl
        } catch (t: Throwable) {
            LsLog.w(TAG, "获取 PARTIAL_WAKE_LOCK 失败: ${t.message}")
        }
        lastTailscaleAttemptAt = 0L
        wakeFailLogged = false
        wakeJob = scope.launch { wakeLoop(ctx) }
        darkJob = scope.launch { backlightLoop(ctx) }
        LsLog.i(TAG, "ACC OFF：进入保活（持锁 + 20→120s 自适应唤醒 + 20s 压背光）")
    }

    @Synchronized
    private fun exitKeepAliveForToken(token: Any, reason: String) {
        if (runToken !== token) return
        exitKeepAliveLocked(reason)
    }

    /** 调用方需持有本对象锁（stop / exitKeepAliveForToken 已同步）。 */
    private fun exitKeepAliveLocked(reason: String) {
        if (!keepAliveActive) return
        keepAliveActive = false
        wakeJob?.cancel()
        wakeJob = null
        darkJob?.cancel()
        darkJob = null
        tailscaleJob?.cancel()
        tailscaleJob = null
        runCatching { wakeLock?.release() }
        wakeLock = null
        LsLog.i(TAG, "退出保活（$reason）")
    }

    // =====================================================================
    //  特权执行（不降级）
    // =====================================================================
    /**
     * 走 ShellManager.execPrivileged（adblib，uid2000）。无特权通道 / 超时返回 null。
     * 注意 exitCode 只反映 adbd shell，`service call` 被拒时异常栈在 stdout 里 ——
     * 要再经 [parcelOk] 确认。
     */
    private suspend fun privExec(ctx: Context, cmd: String, tag: String): ShellOutput? {
        val r = runCatching { ShellManager.execPrivileged(ctx, cmd, PRIV_TIMEOUT_MS) }.getOrElse { t ->
            LsLog.w(TAG, "$tag：特权执行异常 ${t.message}")
            return null
        }
        if (r.exitCode != 0) {
            LsLog.w(TAG, "$tag：特权通道不可用（exit=${r.exitCode} ${r.stdout.take(60)}）")
            return null
        }
        return r
    }

    /** service call 成功输出 `Result: Parcel(00000000 ...)`；被拒时是异常 Parcel（含 Exception） */
    private fun parcelOk(r: ShellOutput): Boolean =
        r.stdout.contains("Result: Parcel(00000000") && !r.stdout.contains("Exception")

    // =====================================================================
    //  自适应周期：uid2000 wakeUp(ACC_ON) → 确认网络恢复 → 有 Tailscale 才拉
    // =====================================================================
    private suspend fun wakeLoop(ctx: Context) {
        var periodMs = WAKE_PERIOD_MIN_MS
        while (currentCoroutineContext().isActive) {
            var healthy = false
            try {
                // IPowerManager.wakeUp(time, reason=9(ACC_ON), details, opPackageName)，事务码 9。
                // time 必须 ≤ SystemClock.uptimeMillis()（不能用 /proc/uptime：含深睡时间，会被判 future）
                val cmd = "service call power 9 i64 ${SystemClock.uptimeMillis()} i32 9 s16 ACC_ON s16 com.android.shell"
                val r = privExec(ctx, cmd, "wakeUp")
                if (r != null) {
                    if (parcelOk(r)) {
                        if (wakeFailLogged) {
                            wakeFailLogged = false
                            LsLog.i(TAG, "wakeUp 恢复正常")
                        }
                        val tun = tunUp()
                        val hasTs = hasTailscale(ctx)
                        if (!tun && hasTs && tailscaleJob?.isActive != true) {
                            tailscaleJob = scope.launch { wakeFollowUp(ctx) }
                        }
                        // 没装 Tailscale：网络恢复即可放宽周期；装了：tun0 也要在线才放宽，
                        // 否则保持 20s，给 Tailscale 重试留机会。
                        healthy = networkUp(ctx) && (!hasTs || tun)
                    } else {
                        if (!wakeFailLogged) {
                            wakeFailLogged = true
                            LsLog.w(TAG, "wakeUp 被拒: " + r.stdout.replace('\n', ' ').take(160))
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                LsLog.w(TAG, "wakeUp 循环异常: ${t.message}")
            }
            if (healthy) {
                if (periodMs < WAKE_PERIOD_MAX_MS) {
                    periodMs = if (periodMs < WAKE_PERIOD_MID_MS) WAKE_PERIOD_MID_MS else WAKE_PERIOD_MAX_MS
                    LsLog.i(TAG, "wakeUp 周期提升到 ${periodMs / 1000}s")
                }
            } else if (periodMs != WAKE_PERIOD_MIN_MS) {
                periodMs = WAKE_PERIOD_MIN_MS
                LsLog.i(TAG, "wakeUp 周期回落到 20s")
            }
            delay(periodMs)
        }
    }

    /** wakeUp 之后：tun0 已在就免了；否则轮询确认网络恢复，再拉 Tailscale（60s 重试节流） */
    private suspend fun wakeFollowUp(ctx: Context) {
        if (tunUp()) return
        if (!waitNetworkUp(ctx)) {
            LsLog.i(TAG, "wakeUp 后 ${NET_WAIT_MS}ms 内网络未恢复，本轮不拉 Tailscale")
            return
        }
        ensureTailscale(ctx)
    }

    /** 系统 ConnectivityService 口径：有 activeNetwork 且具备 INTERNET 能力 */
    private fun networkUp(ctx: Context): Boolean = runCatching {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return@runCatching false
        val net = cm.activeNetwork ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(net) ?: return@runCatching false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(false)

    private suspend fun waitNetworkUp(ctx: Context): Boolean {
        val start = SystemClock.elapsedRealtime()
        while (true) {
            if (networkUp(ctx)) return true
            if (SystemClock.elapsedRealtime() - start >= NET_WAIT_MS) return false
            delay(POLL_STEP_MS)
        }
    }

    /** 没装 Tailscale 的机器直接跳过；装了才按 BootKeeper 流程拉活。 */
    private fun hasTailscale(ctx: Context): Boolean {
        tailscalePresent?.let { return it }
        val yes = runCatching { ctx.packageManager.getPackageInfo(TAILSCALE_PKG, 0) }.isSuccess
        tailscalePresent = yes
        return yes
    }

    private suspend fun ensureTailscale(ctx: Context) {
        if (!hasTailscale(ctx)) return
        val now = SystemClock.elapsedRealtime()
        if (lastTailscaleAttemptAt != 0L && now - lastTailscaleAttemptAt < TAILSCALE_RETRY_MS) return
        lastTailscaleAttemptAt = now
        LsLog.i(TAG, "网络已恢复、tun0 不在线，按 BootKeeper 流程拉起 Tailscale")
        val b = privExec(ctx, CMD_TAILSCALE_BROADCAST, "tailscale broadcast")
        if (b != null && waitTunUp(TUN_WAIT_BROADCAST_MS)) {
            LsLog.i(TAG, "Tailscale 广播拉起成功")
            return
        }
        val a = privExec(ctx, CMD_TAILSCALE_START, "tailscale start")
        if (a == null) {
            LsLog.w(TAG, "Tailscale 拉活失败（特权通道不可用），60s 后重试")
            return
        }
        val up = waitTunUp(TUN_WAIT_AMSTART_MS)
        privExec(ctx, CMD_HOME, "home")
        LsLog.i(TAG, "Tailscale 拉活结束，tun0=" + if (up) "UP" else "DOWN（60s 后重试）")
    }

    private suspend fun waitTunUp(timeoutMs: Long): Boolean {
        val start = SystemClock.elapsedRealtime()
        while (true) {
            if (tunUp()) return true
            if (SystemClock.elapsedRealtime() - start >= timeoutMs) return false
            delay(POLL_STEP_MS)
        }
    }

    /** 进程内直接读 sysfs，免掉每 20s 一次特权 shell。 */
    private fun tunUp(): Boolean = runCatching {
        File("/sys/class/net/tun0/carrier").readText().trim() == "1"
    }.getOrDefault(false)

    // =====================================================================
    //  20s 周期：背光守护（uid2000 service call power 37 null）
    // =====================================================================
    private suspend fun backlightLoop(ctx: Context) {
        while (currentCoroutineContext().isActive) {
            try {
                val brightness = brightnessNow(ctx)
                if (brightness != null && brightness > 0) backlightOff(ctx)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                LsLog.w(TAG, "背光守护异常: ${t.message}")
            }
            delay(BACKLIGHT_PERIOD_MS)
        }
    }

    private suspend fun brightnessNow(ctx: Context): Int? {
        try {
            val text = File(BACKLIGHT_PATH).readText().trim()
            text.toIntOrNull()?.let { return it }
        } catch (t: Throwable) {
            if (!brightnessReadFailedLogged) {
                brightnessReadFailedLogged = true
                LsLog.w(TAG, "直接读背光失败，改走特权 shell 轮询: ${t.message}")
            }
        }
        val r = privExec(ctx, "cat $BACKLIGHT_PATH", "读背光") ?: return null
        return r.trimmed.toIntOrNull()
    }

    private suspend fun backlightOff(ctx: Context) {
        val r = privExec(ctx, CMD_BACKLIGHT_OFF, "压背光") ?: return
        if (!parcelOk(r)) {
            LsLog.w(TAG, "压背光被拒: " + r.stdout.replace('\n', ' ').take(160))
        }
    }
}