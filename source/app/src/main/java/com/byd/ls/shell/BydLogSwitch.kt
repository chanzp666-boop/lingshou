package com.byd.ls.shell

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import com.byd.ls.config.GesturePrefs
import com.byd.ls.util.LsLog
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * BYD 诊断日志开关（tag 级别，运行时 + persist 双写）。
 *
 * 旧方案 `pm disable-user com.byd.logswitch` 实测无效：logd 仍被 BYD SDK 的
 * CAN 事件 tag 打满。现方案由 `/data/local/tmp/byd-log-toggle.sh` 把
 * BYDAutoYunDevice 等 9 个 tag 的 `log.tag.*` / `persist.log.tag.*` 设为 S，
 * 恢复时置空。App 只负责确保脚本存在、调用脚本、按 stdout 回填。
 *
 * 1.5.4.53+：status 区分“已生效(off) / 仅 persist 待激活(pending) / 未启用(on) / 部分生效(mixed)”。
 * 开机、亮屏、TICK、进程启动都走 [onWake]；失败 60s 后重试，成功后 10min 内不重复。
 */
object BydLogSwitch {

    private const val TAG = "BydLogSwitch"
    private const val SCRIPT = "/data/local/tmp/byd-log-toggle.sh"
    private const val SCRIPT_ASSET = "byd-log-toggle.sh"
    private const val SUCCESS_GAP_MS = 10 * 60 * 1000L
    private const val RETRY_GAP_MS = 60 * 1000L
    private const val FORCE_DEDUP_MS = 5_000L

    enum class State { ENABLED, DISABLED, PENDING, MIXED, UNKNOWN }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = AtomicBoolean(false)
    private val applyLock = Mutex()

    @Volatile private var lastSuccessAt = 0L
    @Volatile private var lastAttemptAt = 0L
    @Volatile private var lastForceAt = 0L

    /**
     * 开机/亮屏/TICK/进程启动统一入口。不阻塞调用方。
     *
     * @param quietMs 真开机静默窗；>0 时先让出 adbd，下一次 TICK 再补。
     * @param force 亮屏/进程启动等事件强制复查，不被“成功后 10min”挡住；
     *              TICK 走 false，避免每 15s 跑脚本。
     */
    fun onWake(ctx: Context, reason: String, quietMs: Long = 0L, force: Boolean = false) {
        if (quietMs > 0) return
        val now = SystemClock.elapsedRealtime()
        if (!force) {
            if (lastSuccessAt != 0L && now - lastSuccessAt < SUCCESS_GAP_MS) return
            if (lastAttemptAt != 0L && now - lastAttemptAt < RETRY_GAP_MS) return
        } else {
            if (lastForceAt != 0L && now - lastForceAt < FORCE_DEDUP_MS) return
            lastForceAt = now
        }
        lastAttemptAt = now
        if (!running.compareAndSet(false, true)) return

        val app = ctx.applicationContext
        scope.launch {
            try {
                val wantDisabled = GesturePrefs.bydLogDisabled
                val ok = if (wantDisabled) reapplyIfNeeded(app) else cleanupIfNeeded(app)
                if (ok) lastSuccessAt = SystemClock.elapsedRealtime()
                LsLog.i(TAG, "onWake $reason wantDisabled=$wantDisabled ok=$ok")
            } catch (t: Throwable) {
                LsLog.w(TAG, "onWake $reason 异常: ${t.message ?: t.javaClass.simpleName}")
            } finally {
                running.set(false)
            }
        }
    }

    /** 真实状态：off 需 9 个 tag 的 runtime+persist 全部生效；mixed 表示部分生效。 */
    suspend fun status(ctx: Context): State {
        if (!ensureScript(ctx)) return State.UNKNOWN
        val script = run(ctx, "sh $SCRIPT status", 6_000L) ?: return State.UNKNOWN
        return parseScript(script.stdout) ?: State.UNKNOWN
    }

    /**
     * 幂等设置；返回 true 表示最终已处于目标状态。
     * 脚本不可用时直接失败，不回退 pm。
     */
    suspend fun setDisabled(ctx: Context, disabled: Boolean, attempts: Int = 2): Boolean =
        applyLock.withLock {
            if (!ensureScript(ctx)) return@withLock false
            val target = if (disabled) State.DISABLED else State.ENABLED
            var done = false
            var attempt = 0
            val max = attempts.coerceAtLeast(1)
            while (!done && attempt < max) {
                if (status(ctx) == target) {
                    done = true
                    break
                }
                val cmd = if (disabled) "sh $SCRIPT off" else "sh $SCRIPT on"
                run(ctx, cmd, 10_000L)
                if (status(ctx) == target) {
                    done = true
                    break
                }
                attempt++
                if (attempt < max) delay(1_000L)
            }
            if (!done) LsLog.w(TAG, "设置失败 target=$target")
            done
        }

    private suspend fun reapplyIfNeeded(ctx: Context): Boolean {
        if (!GesturePrefs.bydLogDisabled) return true
        return setDisabled(ctx, true, 2)
    }

    /** 用户关了开关时，顺手清掉旧版本留下的 persist 脏值。 */
    private suspend fun cleanupIfNeeded(ctx: Context): Boolean =
        when (status(ctx)) {
            State.ENABLED -> true
            State.DISABLED, State.PENDING, State.MIXED -> setDisabled(ctx, false, 2)
            State.UNKNOWN -> false
        }

    /** 脚本必须由 App 自己保证存在/内容正确；换车或清 /data/local/tmp 后仍能恢复。 */
    private suspend fun ensureScript(ctx: Context): Boolean {
        val bytes = runCatching {
            ctx.assets.open(SCRIPT_ASSET).use { it.readBytes() }
        }.getOrNull() ?: return false
        val want = sha256(bytes)
        val cur = run(ctx, "sha256sum $SCRIPT 2>/dev/null", 4_000L)
            ?.stdout?.trim()?.substringBefore(' ').orEmpty()
        if (cur == want) return true
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        val cmd = "printf %s " + b64 +
            " | base64 -d > $SCRIPT.tmp && chmod 755 $SCRIPT.tmp && mv $SCRIPT.tmp $SCRIPT"
        val r = run(ctx, cmd, 8_000L)
        return r?.success == true
    }

    private suspend fun run(ctx: Context, cmd: String, timeoutMs: Long): ShellOutput? =
        runCatching { ShellManager.exec(ctx, cmd, timeoutMs) }.getOrNull()

    private fun parseScript(out: String?): State? {
        val s = out?.lowercase() ?: return null
        return when {
            s.contains("state=off") -> State.DISABLED
            s.contains("state=pending") -> State.PENDING
            s.contains("state=mixed") -> State.MIXED
            s.contains("state=on") -> State.ENABLED
            else -> null
        }
    }

    private fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { String.format("%02x", it.toInt() and 0xff) }
    }
}
