package com.byd.ls.shell

import android.os.Process
import com.byd.ls.util.LsLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

/**
 * 分片写文件公共核心（base64 分片 → cat 拼接 → 校验 → 原子替换）。
 *
 * 只负责文件写入与校验，不决定通道/重试语义：调用方注入 `exec`，
 * ShellManager 走自己的通道与全局串行锁，行为互不污染。
 *
 * 可靠性要点：
 *  - 临时文件名带 pid：主进程与 :guard 跨进程隔离；进程内整次写入再加 Mutex 串行。
 *  - 只清理本 pid 的分片/临时文件，绝不按目标前缀跨 pid 删除。
 *  - 每片独立文件 + `cat '$part'.* > '$tmp'`（零填充序号保证字典序），重复执行也幂等。
 *  - 拼接后先校验字节数，chmod / mv 拆成简单命令，最后用 sha256 校验目标内容：
 *    既能拦截“同长度旧文件 + mv 静默未执行”，也能容忍 mv 已执行但回包丢失。
 */
internal object ChunkedFileWriter {

    const val DEFAULT_CHUNK = 2000

    /** 分片序号宽度：5 位可容纳 99999 片（约 150 MB），避免超过 9999 片时字典序错乱。 */
    private const val PART_INDEX_WIDTH = 5

    data class Timeouts(
        val rmMs: Long = 6_000L,
        val chunkMs: Long = 10_000L,
        val catMs: Long = 15_000L,
        val checkMs: Long = 5_000L,
        val finalizeMs: Long = 5_000L,
        val cleanupMs: Long = 4_000L
    )

    private val writeLock = Mutex()

    suspend fun writeBytes(
        bytes: ByteArray,
        targetPath: String,
        mode: String,
        tag: String,
        chunkSize: Int = DEFAULT_CHUNK,
        timeouts: Timeouts = Timeouts(),
        logChunks: Boolean = false,
        pid: Int = Process.myPid(),
        exec: suspend (cmd: String, timeoutMs: Long) -> ShellOutput
    ): ShellOutput {
        if (chunkSize <= 0 || chunkSize % 4 != 0) {
            return ShellOutput("分片大小非法：$chunkSize（必须为正数且为 4 的倍数）", -1)
        }
        return writeLock.withLock {
            writeLocked(bytes, targetPath, mode, tag, chunkSize, timeouts, logChunks, pid, exec)
        }
    }

    private suspend fun writeLocked(
        bytes: ByteArray,
        targetPath: String,
        mode: String,
        tag: String,
        chunkSize: Int,
        timeouts: Timeouts,
        logChunks: Boolean,
        pid: Int,
        exec: suspend (cmd: String, timeoutMs: Long) -> ShellOutput
    ): ShellOutput {
        val b64 = Base64.getEncoder().encodeToString(bytes)
        val tmp = "$targetPath.tmp.$pid"
        val part = "$tmp.part"

        suspend fun cleanup() {
            withContext(NonCancellable) {
                try {
                    exec("rm -f '$part'.* '$tmp'", timeouts.cleanupMs)
                } catch (_: Throwable) {
                    // 清理尽力而为；同 pid 下次写入开头还会再清一次
                }
            }
        }

        try {
            val rm = exec("rm -f '$part'.* '$tmp'", timeouts.rmMs)
            if (!rm.success) {
                return ShellOutput("清理临时文件失败：${errText(rm)}", nonZero(rm.exitCode))
            }

            if (b64.isEmpty()) {
                val empty = exec("printf '%s' '' > '$tmp'", timeouts.chunkMs)
                if (!empty.success) {
                    cleanup()
                    return ShellOutput("创建空临时文件失败：${errText(empty)}", nonZero(empty.exitCode))
                }
            } else {
                var off = 0
                var idx = 0
                while (off < b64.length) {
                    val end = minOf(off + chunkSize, b64.length)
                    val name = part + "." + idx.toString().padStart(PART_INDEX_WIDTH, '0')
                    val cmd = "printf '%s' '" + b64.substring(off, end) + "' | base64 -d > '$name'"
                    val r = exec(cmd, timeouts.chunkMs)
                    if (logChunks) {
                        LsLog.i(tag, "分片 $idx -> exit=${r.exitCode} out=${r.stdout.take(80).replace("\n", "⏎")}")
                    }
                    if (!r.success) {
                        cleanup()
                        return ShellOutput("分片 $idx 写入失败：${errText(r)}", nonZero(r.exitCode))
                    }
                    off = end
                    idx++
                }

                val cat = exec("cat '$part'.* > '$tmp'", timeouts.catMs)
                if (!cat.success) {
                    cleanup()
                    return ShellOutput("分片拼接失败：${errText(cat)}", nonZero(cat.exitCode))
                }
            }

            val sizeOut = exec("wc -c < '$tmp'", timeouts.checkMs)
            val gotSize = sizeOut.stdout.trim().toIntOrNull()
            if (gotSize != bytes.size) {
                cleanup()
                val detail = gotSize?.toString() ?: sizeOut.stdout.trim().ifBlank { "读取失败" }
                return ShellOutput("大小校验失败：期望 ${bytes.size} 字节，实际 $detail", -1)
            }

            val chmod = exec("chmod $mode '$tmp'", timeouts.finalizeMs)
            if (!chmod.success) {
                cleanup()
                return ShellOutput("chmod 失败：${errText(chmod)}", nonZero(chmod.exitCode))
            }

            val mv = exec("mv -f '$tmp' '$targetPath'", timeouts.finalizeMs)
            val wantSha = sha256Hex(bytes)
            val shaOut = exec("sha256sum '$targetPath'", timeouts.checkMs)
            val gotSha = shaOut.stdout.trim().substringBefore(' ').lowercase(Locale.ROOT)
            if (gotSha == wantSha) {
                cleanup()
                return ShellOutput("", 0)
            }

            cleanup()
            val reason = if (!mv.success) {
                "落盘失败：${errText(mv)}"
            } else {
                "落地校验失败：期望 sha=$wantSha 实际=${gotSha.ifBlank { shaOut.stdout.take(80).ifBlank { "读取失败" } }}"
            }
            return ShellOutput(reason, -1)
        } catch (e: CancellationException) {
            cleanup()
            throw e
        } catch (t: Throwable) {
            cleanup()
            return ShellOutput("写入异常：${t.message ?: t.javaClass.simpleName}", -1)
        }
    }

    private fun errText(r: ShellOutput): String =
        r.stdout.take(120).replace("\n", "⏎").ifBlank { "exit=${r.exitCode}" }

    private fun nonZero(code: Int): Int = if (code != 0) code else -1

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format(Locale.ROOT, "%02x", b.toInt() and 0xFF))
        }
        return sb.toString()
    }
}