package com.byd.ls.shell

import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChunkedFileWriterTest {

    private inner class FakeShell {
        val files = LinkedHashMap<String, ByteArray>()
        val modes = HashMap<String, String>()
        val calls = ArrayList<Pair<String, Long>>()
        var failChunkAt: Int? = null
        var failCat = false
        var failChmod = false
        var failMv = false
        var mvNoop = false
        var mvLostResponse = false
        var sizeOverride: Int? = null
        var delayMs = 0L
        var inFlight = 0
        var maxInFlight = 0
        private var chunkSeen = 0

        suspend fun exec(cmd: String, timeoutMs: Long): ShellOutput {
            inFlight++
            maxInFlight = maxOf(maxInFlight, inFlight)
            try {
                if (delayMs > 0) delay(delayMs)
                calls += cmd to timeoutMs
                return dispatch(cmd)
            } finally {
                inFlight--
            }
        }

        private fun dispatch(cmd: String): ShellOutput {
            if (cmd.startsWith("rm -f ")) {
                val re = Regex("'([^']+)'(\\.\\*)?")
                for (m in re.findAll(cmd.removePrefix("rm -f "))) {
                    val prefix = m.groupValues[1]
                    if (m.groupValues[2].isNotEmpty()) {
                        val hit = files.keys.filter { it.startsWith(prefix) }
                        hit.forEach { files.remove(it); modes.remove(it) }
                    } else {
                        files.remove(prefix)
                        modes.remove(prefix)
                    }
                }
                return ok()
            }

            Regex("^printf '%s' '' > '([^']+)'$").matchEntire(cmd)?.let {
                files[it.groupValues[1]] = ByteArray(0)
                return ok()
            }

            Regex("^printf '%s' '([^']*)' \\| base64 -d > '([^']+)'$").matchEntire(cmd)?.let {
                chunkSeen++
                if (failChunkAt == chunkSeen) return ShellOutput("chunk failed", 1)
                val raw = Base64.getDecoder().decode(it.groupValues[1])
                files[it.groupValues[2]] = raw
                return ok()
            }

            Regex("^cat '([^']+)'\\.\\* > '([^']+)'$").matchEntire(cmd)?.let {
                if (failCat) return ShellOutput("cat failed", 1)
                val prefix = it.groupValues[1]
                val keys = files.keys.filter { k -> k.startsWith(prefix) }.sorted()
                if (keys.isEmpty()) return ShellOutput("cat: no such file", 1)
                val out = java.io.ByteArrayOutputStream()
                keys.forEach { k -> out.write(files.getValue(k)) }
                files[it.groupValues[2]] = out.toByteArray()
                return ok()
            }

            Regex("^wc -c < '([^']+)'$").matchEntire(cmd)?.let {
                val data = files[it.groupValues[1]] ?: return ShellOutput("wc: no such file", 1)
                return ShellOutput((sizeOverride ?: data.size).toString() + "\n", 0)
            }

            Regex("^chmod (\\S+) '([^']+)'$").matchEntire(cmd)?.let {
                if (failChmod) return ShellOutput("chmod failed", 1)
                val path = it.groupValues[2]
                if (!files.containsKey(path)) return ShellOutput("chmod: no such file", 1)
                modes[path] = it.groupValues[1]
                return ok()
            }

            Regex("^mv -f '([^']+)' '([^']+)'$").matchEntire(cmd)?.let {
                val src = it.groupValues[1]
                val dst = it.groupValues[2]
                if (mvNoop) return ok()
                if (failMv) return ShellOutput("mv failed", 1)
                if (!files.containsKey(src)) return ShellOutput("mv: no such file", 4)
                files[dst] = files.remove(src)!!
                modes.remove(src)?.let { m -> modes[dst] = m }
                return if (mvLostResponse) ShellOutput("", -1) else ok()
            }

            Regex("^sha256sum '([^']+)'$").matchEntire(cmd)?.let {
                val path = it.groupValues[1]
                val data = files[path] ?: return ShellOutput("sha256sum: no such file", 1)
                return ShellOutput(sha256Hex(data) + "  " + path + "\n", 0)
            }

            return ShellOutput("unexpected command: $cmd", 1)
        }

        private fun ok() = ShellOutput("", 0)
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append(String.format(Locale.ROOT, "%02x", b.toInt() and 0xFF))
        return sb.toString()
    }

    private fun patternBytes(size: Int) = ByteArray(size) { i -> ((i * 31 + 7) and 0xFF).toByte() }

    private suspend fun write(
        shell: FakeShell,
        bytes: ByteArray,
        target: String = "/data/local/tmp/test.bin",
        mode: String = "644",
        chunkSize: Int = ChunkedFileWriter.DEFAULT_CHUNK,
        timeouts: ChunkedFileWriter.Timeouts = ChunkedFileWriter.Timeouts(),
        pid: Int = 4242
    ): ShellOutput = ChunkedFileWriter.writeBytes(
        bytes = bytes,
        targetPath = target,
        mode = mode,
        tag = "test",
        chunkSize = chunkSize,
        timeouts = timeouts,
        logChunks = false,
        pid = pid,
        exec = { cmd, timeoutMs -> shell.exec(cmd, timeoutMs) }
    )

    private fun assertNoOwnTemps(shell: FakeShell, target: String, pid: Int = 4242) {
        assertFalse(shell.files.keys.any { it.startsWith("$target.tmp.$pid") })
        assertFalse(shell.modes.keys.any { it.startsWith("$target.tmp.$pid") })
    }

    @Test
    fun writesChunksInOrderAndReplacesTarget() = runBlocking {
        val shell = FakeShell()
        val bytes = patternBytes(5000)
        val target = "/data/local/tmp/test.bin"
        val r = write(shell, bytes, target, mode = "755")
        assertTrue(r.success)
        assertTrue(shell.files.containsKey(target))
        assertTrue(bytes.contentEquals(shell.files[target]))
        assertEquals("755", shell.modes[target])
        assertNoOwnTemps(shell, target)

        val part = "$target.tmp.4242.part"
        val chunks = shell.calls.filter { it.first.contains("base64 -d >") }
        assertEquals(4, chunks.size) // 5000 B -> 6668 base64 chars -> 2000/2000/2000/668
        assertTrue(chunks[0].first.contains("'$part.00000'"))
        assertTrue(chunks[3].first.contains("'$part.00003'"))
        assertTrue(shell.calls.any { it.first == "cat '$part'.* > '$target.tmp.4242'" })

        val chmodIdx = shell.calls.indexOfFirst { it.first == "chmod 755 '$target.tmp.4242'" }
        val mvIdx = shell.calls.indexOfFirst { it.first == "mv -f '$target.tmp.4242' '$target'" }
        val shaIdx = shell.calls.indexOfFirst { it.first == "sha256sum '$target'" }
        assertTrue(chmodIdx > 0 && mvIdx > chmodIdx && shaIdx > mvIdx)
        assertFalse(shell.calls.any { it.first.contains("&&") })
        println("chunk commands=${shell.calls.size} bytes=${bytes.size} sha=${sha256Hex(bytes)}")
    }

    @Test
    fun binaryBytesRoundTripExactly() = runBlocking {
        val shell = FakeShell()
        val bytes = ByteArray(256) { it.toByte() } + byteArrayOf(0, 0, 0xFF.toByte(), 0x80.toByte())
        val target = "/data/local/tmp/bin"
        val r = write(shell, bytes, target, chunkSize = 100)
        assertTrue(r.success)
        assertTrue(bytes.contentEquals(shell.files[target]))
    }

    @Test
    fun emptyContentCreatesEmptyTarget() = runBlocking {
        val shell = FakeShell()
        val target = "/data/local/tmp/empty"
        val r = write(shell, ByteArray(0), target, mode = "755")
        assertTrue(r.success)
        assertEquals(0, shell.files.getValue(target).size)
        assertEquals("755", shell.modes[target])
        assertTrue(shell.calls.any { it.first == "printf '%s' '' > '$target.tmp.4242'" })
        assertFalse(shell.calls.any { it.first.startsWith("cat ") })
        assertNoOwnTemps(shell, target)
    }

    @Test
    fun invalidChunkSizeIsRejectedWithoutCommands() = runBlocking {
        val shell = FakeShell()
        shell.files["/data/local/tmp/x"] = byteArrayOf(1, 2, 3)
        val r = write(shell, byteArrayOf(4, 5, 6), "/data/local/tmp/x", chunkSize = 1800 + 1)
        assertFalse(r.success)
        assertTrue(r.stdout.contains("分片大小非法"))
        assertTrue(shell.calls.isEmpty())
        assertTrue(shell.files.getValue("/data/local/tmp/x").contentEquals(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun onlyCleansOwnPidTemps() = runBlocking {
        val shell = FakeShell()
        val target = "/data/local/tmp/t.bin"
        shell.files["$target.tmp.9999"] = byteArrayOf(9)
        shell.files["$target.tmp.9999.part.00000"] = byteArrayOf(9)
        val bytes = patternBytes(100)
        assertTrue(write(shell, bytes, target, pid = 4242).success)
        assertTrue(shell.files.containsKey("$target.tmp.9999"))
        assertTrue(shell.files.containsKey("$target.tmp.9999.part.00000"))
        assertNoOwnTemps(shell, target, 4242)
    }

    @Test
    fun chunkFailureKeepsOldTargetAndCleansUp() = runBlocking {
        val shell = FakeShell()
        val target = "/data/local/tmp/t.bin"
        val old = "old".toByteArray()
        shell.files[target] = old
        shell.failChunkAt = 2
        val r = write(shell, patternBytes(5000), target)
        assertFalse(r.success)
        assertTrue(r.stdout.contains("分片 1 写入失败"))
        assertTrue(shell.files.getValue(target).contentEquals(old))
        assertNoOwnTemps(shell, target)
    }

    @Test
    fun catFailureKeepsOldTargetAndCleansUp() = runBlocking {
        val shell = FakeShell()
        val target = "/data/local/tmp/t.bin"
        val old = "old".toByteArray()
        shell.files[target] = old
        shell.failCat = true
        val r = write(shell, patternBytes(100), target)
        assertFalse(r.success)
        assertTrue(r.stdout.contains("分片拼接失败"))
        assertTrue(shell.files.getValue(target).contentEquals(old))
        assertNoOwnTemps(shell, target)
    }

    @Test
    fun sizeMismatchKeepsOldTargetAndCleansUp() = runBlocking {
        val shell = FakeShell()
        val target = "/data/local/tmp/t.bin"
        val old = "old".toByteArray()
        shell.files[target] = old
        shell.sizeOverride = 123
        val r = write(shell, patternBytes(5000), target)
        assertFalse(r.success)
        assertTrue(r.stdout.contains("大小校验失败"))
        assertTrue(shell.files.getValue(target).contentEquals(old))
        assertNoOwnTemps(shell, target)
    }

    @Test
    fun chmodFailureKeepsOldTargetAndCleansUp() = runBlocking {
        val shell = FakeShell()
        val target = "/data/local/tmp/t.bin"
        val old = "old".toByteArray()
        shell.files[target] = old
        shell.failChmod = true
        val r = write(shell, patternBytes(100), target)
        assertFalse(r.success)
        assertTrue(r.stdout.contains("chmod 失败"))
        assertTrue(shell.files.getValue(target).contentEquals(old))
        assertNoOwnTemps(shell, target)
    }

    @Test
    fun mvFailureKeepsOldTargetAndCleansUp() = runBlocking {
        val shell = FakeShell()
        val target = "/data/local/tmp/t.bin"
        val old = "old".toByteArray()
        shell.files[target] = old
        shell.failMv = true
        val r = write(shell, patternBytes(100), target)
        assertFalse(r.success)
        assertTrue(r.stdout.contains("落盘失败"))
        assertTrue(shell.files.getValue(target).contentEquals(old))
        assertNoOwnTemps(shell, target)
    }

    @Test
    fun sameLengthMvNoopIsCaughtBySha() = runBlocking {
        val shell = FakeShell()
        val target = "/data/local/tmp/t.bin"
        val old = ByteArray(3000) { 1 }
        val newBytes = ByteArray(3000) { 2 }
        shell.files[target] = old
        shell.modes[target] = "644"
        shell.mvNoop = true
        val r = write(shell, newBytes, target, mode = "755")
        assertFalse(r.success)
        assertTrue(r.stdout.contains("落地校验失败"))
        assertTrue(shell.files.getValue(target).contentEquals(old))
        assertEquals("644", shell.modes[target])
        assertNoOwnTemps(shell, target)
    }

    @Test
    fun mvLostResponseWithCorrectTargetIsSuccess() = runBlocking {
        val shell = FakeShell()
        val target = "/data/local/tmp/t.bin"
        val bytes = patternBytes(3000)
        shell.mvLostResponse = true
        val r = write(shell, bytes, target, mode = "755")
        assertTrue(r.success)
        assertTrue(bytes.contentEquals(shell.files[target]))
        assertEquals("755", shell.modes[target])
        assertNoOwnTemps(shell, target)
    }

    @Test
    fun timeoutsArePassedThrough() = runBlocking {
        val shell = FakeShell()
        val t = ChunkedFileWriter.Timeouts(
            rmMs = 11, chunkMs = 22, catMs = 33, checkMs = 44, finalizeMs = 55, cleanupMs = 66
        )
        val target = "/data/local/tmp/t.bin"
        val r = write(shell, patternBytes(2500), target, timeouts = t)
        assertTrue(r.success)
        val rmCalls = shell.calls.filter { it.first.startsWith("rm -f ") }
        assertEquals(11L, rmCalls.first().second)
        assertEquals(66L, rmCalls.last().second)
        assertTrue(shell.calls.filter { it.first.contains("base64 -d >") }.all { it.second == 22L })
        assertEquals(33L, shell.calls.first { it.first.startsWith("cat ") }.second)
        assertEquals(44L, shell.calls.first { it.first.startsWith("wc -c") }.second)
        assertEquals(44L, shell.calls.first { it.first.startsWith("sha256sum ") }.second)
        assertEquals(55L, shell.calls.first { it.first.startsWith("chmod ") }.second)
        assertEquals(55L, shell.calls.first { it.first.startsWith("mv -f ") }.second)
    }

    @Test
    fun concurrentWritesInSameProcessAreSerialized() = runBlocking {
        val shell = FakeShell().apply { delayMs = 5L }
        val bytesA = patternBytes(4000)
        val bytesB = patternBytes(4000)
        coroutineScope {
            listOf(
                async { write(shell, bytesA, "/data/local/tmp/a.bin", pid = 4242) },
                async { write(shell, bytesB, "/data/local/tmp/b.bin", pid = 4242) }
            ).awaitAll()
        }
        assertEquals(1, shell.maxInFlight)
        assertTrue(bytesA.contentEquals(shell.files["/data/local/tmp/a.bin"]))
        assertTrue(bytesB.contentEquals(shell.files["/data/local/tmp/b.bin"]))
    }
}