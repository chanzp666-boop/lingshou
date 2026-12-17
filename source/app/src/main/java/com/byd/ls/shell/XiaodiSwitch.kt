package com.byd.ls.shell

import android.content.Context
import android.os.SystemClock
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
 * 压制小迪常驻录音。
 *
 * 实测：STOP 后小迪 AsyncTask #1 / AudioRecord 线程消失，CPU 从 50% 左右降到 4% 左右；
 * 方向盘 MEDIA_VOICE 会走 VoicePresenterImpl.f(2) -> g1(0) 重新拉起录音，所以这里
 * 收到按键后给 3 分钟宽限，不在按键会话中把它压掉。
 *
 * 依赖内置 ADB 通道 + assets/readfd.dex。app_process 的 VM 会继承 stdout，
 * 必须重定向到文件再 cat，否则 adblib 等不到流关闭会超时。
 */
object XiaodiSwitch {

    enum class State { SUPPRESSED, ACTIVE, UNKNOWN }

    private const val TAG = "XiaodiSwitch"
    private const val PKG = "com.byd.autovoice"
    private const val ASSET = "readfd.dex"
    private const val DEX = "/data/local/tmp/readfd.dex"
    private const val OUT = "/data/local/tmp/xiaodi.out"
    private const val STOP = "android.media.AudioRecordControl.STOP_AUTO_VOICE_ACTION"
    private const val RESTORE_ACCOFF = "com.notifyservice.START_AUTO_VOICE_ACTION_ACCOFF"
    private const val RESTORE_PLAIN = "android.media.AudioRecordControl.START_AUTO_VOICE_ACTION"
    private const val TICK_GAP_MS = 60_000L
    private const val VOICE_GRACE_MS = 3 * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = AtomicBoolean(false)
    private val applyLock = Mutex()

    @Volatile private var lastCheckAt = 0L
    @Volatile private var voiceGraceUntil = 0L
    @Volatile private var lastError: String = ""

    /** 方向盘语音键：让按键会话期间不被巡检误杀。 */
    fun noteVoiceKey() {
        voiceGraceUntil = SystemClock.elapsedRealtime() + VOICE_GRACE_MS
        LsLog.i(TAG, "方向盘语音键，压制宽限 180s")
    }

    /**
     * 开机、亮屏、TICK 共用入口。
     *
     * @param quietMs 真开机后的 adbd 静默窗；>0 时直接跳过，下一次 TICK 再试。
     */
    fun onWake(ctx: Context, reason: String, quietMs: Long = 0L) {
        if (!GesturePrefs.xiaodiSuppressed) return
        if (quietMs > 0) return
        val now = SystemClock.elapsedRealtime()
        if (now < voiceGraceUntil) return
        if (now - lastCheckAt < TICK_GAP_MS) return
        lastCheckAt = now
        if (!running.compareAndSet(false, true)) return

        val app = ctx.applicationContext
        scope.launch {
            try {
                if (!ShellManager.isPrivileged()) {
                    lastError = "ADB 通道不可用"
                    return@launch
                }
                val state = status(app)
                if (state == State.ACTIVE && SystemClock.elapsedRealtime() >= voiceGraceUntil) {
                    val ok = setSuppressed(app, true, 1, respectGrace = true)
                    LsLog.i(TAG, "巡检 $reason active，压制=${if (ok) "ok" else "fail"}")
                }
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
                LsLog.w(TAG, "巡检 $reason 异常: $lastError")
            } finally {
                running.set(false)
            }
        }
    }

    /**
     * 设置压制/恢复。返回 true 表示已通过 ps -T 验证到目标状态。
     *
     * 恢复优先 ACCOFF：本车实测普通 START 只返回 result=0，不拉起录音；
     * 第二次尝试普通 START，兼容其它固件。
     */
    suspend fun setSuppressed(
        ctx: Context,
        suppress: Boolean,
        attempts: Int = 2,
        respectGrace: Boolean = false
    ): Boolean =
        applyLock.withLock {
            // 用户已经关掉开关时，巡检不要再补一发 STOP。
            if (suppress && !GesturePrefs.xiaodiSuppressed) return@withLock false
            if (suppress && respectGrace && SystemClock.elapsedRealtime() < voiceGraceUntil) {
                return@withLock false
            }
            if (!ShellManager.isPrivileged()) {
                lastError = "ADB 通道不可用"
                return@withLock false
            }
            if (!installed(ctx)) {
                lastError = "未安装小迪（$PKG）"
                return@withLock false
            }
            if (!ensureDex(ctx)) return@withLock false

            repeat(attempts.coerceAtLeast(1)) { attempt ->
                val action = if (suppress) {
                    STOP
                } else if (attempt == 0) {
                    RESTORE_ACCOFF
                } else {
                    RESTORE_PLAIN
                }
                val sent = send(ctx, action)
                // 实车 adblib 有时命令已执行、但 stream 先断，exitCode=-1 且 stdout 为空；
                // 不能拿 exitCode 当结论，等一会儿用 ps -T 的真实状态判定。
                delay(if (suppress) 4_000L else 6_000L)
                val state = status(ctx)
                if (suppress && state == State.SUPPRESSED) {
                    lastError = ""
                    return@withLock true
                }
                if (!suppress && state == State.ACTIVE) {
                    cleanup(ctx)
                    lastError = ""
                    return@withLock true
                }
                lastError = if (suppress) {
                    "已发 STOP，但录音线程仍在（exit=${sent.exitCode}）"
                } else {
                    "已发恢复，但录音线程未回来（exit=${sent.exitCode}）"
                }
                LsLog.w(TAG, lastError)
                delay(2_000L)
            }
            false
        }

    /** 读取真实状态：ps -T 只看 AudioRecord；AsyncTask #1 是常驻线程，STOP 后仍存在，不能作为录音判据。 */
    suspend fun status(ctx: Context): State {
        if (!installed(ctx)) return State.UNKNOWN
        val pidOut = ShellManager.exec(ctx, "pidof $PKG", 4_000L)
        if (!pidOut.success && pidOut.stdout.isBlank()) return State.UNKNOWN
        val pid = pidOut.stdout.trim().split(Regex("\\s+")).firstOrNull().orEmpty()
        if (pid.isEmpty()) return State.SUPPRESSED
        if (pid.toIntOrNull() == null) return State.UNKNOWN

        val ps = ShellManager.exec(ctx, "ps -T -p $pid 2>/dev/null", 6_000L)
        if (!ps.success && ps.stdout.isBlank()) return State.UNKNOWN
        return if (ps.stdout.contains("AudioRecord")) {
            State.ACTIVE
        } else {
            State.SUPPRESSED
        }
    }

    private suspend fun installed(ctx: Context): Boolean {
        val r = ShellManager.exec(ctx, "pm path $PKG", 4_000L)
        return r.stdout.contains("package:")
    }

    private suspend fun cleanup(ctx: Context) {
        runCatching { ShellManager.exec(ctx, "rm -f $DEX $OUT", 4_000L) }
    }

    /** assets 里的 dex 必须和车机上的 sha256 一致；不一致就分块重写。 */
    private suspend fun ensureDex(ctx: Context): Boolean {
        val bytes = runCatching {
            ctx.assets.open(ASSET).use { it.readBytes() }
        }.getOrNull()
        if (bytes == null || bytes.isEmpty()) {
            lastError = "assets/$ASSET 缺失"
            return false
        }
        val want = sha256(bytes)
        val cur = ShellManager.exec(ctx, "sha256sum $DEX 2>/dev/null", 4_000L)
            .stdout.trim().substringBefore(' ')
        if (cur == want) return true

        val wr = ShellManager.writeBinaryChunked(ctx, bytes, DEX, mode = "644")
        if (!wr.success) {
            lastError = "dex 写入失败: ${wr.stdout.take(120)}"
            LsLog.w(TAG, lastError)
            return false
        }
        val got = ShellManager.exec(ctx, "sha256sum $DEX 2>/dev/null", 4_000L)
            .stdout.trim().substringBefore(' ')
        if (got != want) {
            lastError = "dex 校验失败"
            LsLog.w(TAG, lastError)
            return false
        }
        return true
    }

    /**
     * app_process 的 VM 会继承 stdout；不重定向到文件，adblib 会一直等流关闭。
     * 这也是 VehicleBridge / FidDirect 已经踩过的坑。
     */
    private suspend fun send(ctx: Context, action: String): ShellOutput {
        val cmd = "sh -c 'app_process -Djava.class.path=$DEX /data/local/tmp " +
            "com.fission.shell.Main \"am broadcast -a $action\" > $OUT 2>&1'; cat $OUT"
        val r = ShellManager.exec(ctx, cmd, 20_000L)
        LsLog.i(TAG, "广播 $action exit=${r.exitCode} out=${r.stdout.take(120).replace("\n", "⏎")}")
        return r
    }

    private fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { String.format("%02x", it.toInt() and 0xff) }
    }
}
