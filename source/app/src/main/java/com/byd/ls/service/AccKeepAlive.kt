package com.byd.ls.service

import android.content.Context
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
 * 熄火功能保活（1.5.6beta7.16 新增；7.18 起特权调用改走 adblib/uid2000）。
 *
 * ACC OFF（`sys.acc_status=OFF`）期间在灵手主进程内做四件事，ACC ON 时什么都不做：
 *  1. 持 PARTIAL_WAKE_LOCK；
 *  2. 每 20s 经 [ShellManager.execPrivileged]（adblib，uid2000）调
 *     `service call power 9 i64 <uptimeMillis> i32 9 s16 ACC_ON s16 com.android.shell`
 *     （IPowerManager.wakeUp，WAKE_REASON_ACCON=9，交付包 09 BootKeeper 同款节奏）；
 *  3. 每 20s 读背光，> 0 时 `service call power 37 null`（TurnBacklightOffWithLock）压回 0；
 *  4. 每 30s 补 `svc wifi enable` + `location_mode 3`。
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
    private const val WAKE_PERIOD_MS = 20_000L
    private const val BACKLIGHT_PERIOD_MS = 20_000L
    private const val NET_PERIOD_MS = 30_000L

    /** 保活路径的单条命令都要短：adblib 遇超时会把整条通道重建（2~3s 足够 service call） */
    private const val PRIV_TIMEOUT_MS = 2_500L

    /** IPowerManager.TurnBacklightOffWithLock(IBinder)，事务码 37；null binder 与 BootKeeper 一致 */
    private const val CMD_BACKLIGHT_OFF = "service call power 37 null"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var appCtx: Context? = null
    private var job: Job? = null
    private var wakeJob: Job? = null
    private var darkJob: Job? = null
    private var netJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var keepAliveActive = false
    private var runToken: Any? = null
    private var lastAccOff = false

    // sys.acc_status 反射句柄
    private var sysPropGet: Method? = null
    private var sysPropFailed = false

    private var brightnessReadFailedLogged = false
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
        wakeFailLogged = false
        wakeJob = scope.launch { wakeLoop(ctx) }
        darkJob = scope.launch { backlightLoop(ctx) }
        netJob = scope.launch { networkLoop(ctx) }
        LsLog.i(TAG, "ACC OFF：进入保活（持锁 + 20s 特权唤醒 + 20s 压背光 + 网络维持）")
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
        netJob?.cancel()
        netJob = null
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
    //  20s 周期：uid2000 wakeUp(ACC_ON)
    // =====================================================================
    private suspend fun wakeLoop(ctx: Context) {
        while (currentCoroutineContext().isActive) {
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
            delay(WAKE_PERIOD_MS)
        }
    }

    // =====================================================================
    //  10s 周期：背光守护（uid2000 service call power 37 null）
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

    // =====================================================================
    //  网络维持：Wi-Fi / 定位（30s）
    // =====================================================================
    private suspend fun networkLoop(ctx: Context) {
        while (currentCoroutineContext().isActive) {
            try {
                // 拆成两条短命令：adblib 对带 `;` 的复合语句有静默不执行风险
                privExec(ctx, "svc wifi enable", "wifi enable")
                privExec(ctx, "settings put secure location_mode 3", "location_mode")
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                LsLog.w(TAG, "网络维持异常: ${t.message}")
            }
            delay(NET_PERIOD_MS)
        }
    }
}