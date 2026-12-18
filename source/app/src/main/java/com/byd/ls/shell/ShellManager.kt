package com.byd.ls.shell

import android.content.Context
import com.byd.ls.util.LsLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * shell 通道选择与缓存（1.2.22 起只剩两路）。
 *
 *   1. [AdbLibChannel]  内置 ADB 客户端 → 127.0.0.1:5555（唯一特权通道）
 *   2. [LocalChannel]   App 自身 UID，只能查询，**不是**特权通道
 *
 * 1.2.22 按现场要求做了收敛：
 *  · Shizuku 通道与 ShizukuCompat 反射层整体删除，编译期依赖 dev.rikka.shizuku:aidl 一并移除；
 *  · 自研 AdbTcpChannel（裸协议客户端）整体删除，ADB 只保留 adblib 一路；
 *  · Helper（UID 2000 常驻进程）不再是独立选择项：它现在只是 adblib 通道上的一个加速壳，
 *    adblib 连不上时不再拿它兜底（现场要的是"一路"，不是"多路兜底"）。
 *
 * 为什么只留一路更稳：多路并存时每一路都要探活，adb 端点被多路各自建连还会互相把
 * adbd 的待授权槽位占满（同机迪加/迪友就授权不上了）。收敛后只有 adblib 建连，
 * 且 AdbKeepAlive 统一节流 + 空闲回收。
 */
object ShellManager {

    private const val TAG = "ShellManager"

    /** [execPrivileged] 在无特权通道时返回的 stdout 标记（调用方不会拿到任何命令输出） */
    const val NO_PRIVILEGED = "__NO_PRIVILEGED__"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private var adbLibChannel: AdbLibChannel? = null
    private val local = LocalChannel()

    @Volatile private var cached: ShellChannel? = null
    /** local 兜底通道最多缓存 5s；之后重新探测 adblib */
    @Volatile private var lastLocalProbeAt = 0L

    /** App 启动时异步预热，让第一次手势不必等探测 */
    fun warmup(ctx: Context) {
        scope.launch {
            runCatching { channel(ctx) }
                .onSuccess { LsLog.i(TAG, "预热完成，当前通道=${it.displayName} privileged=${it.isPrivileged()}") }
                .onFailure { LsLog.w(TAG, "预热失败: ${it.message}") }
        }
    }

    /** 唯一特权通道：adblib */
    fun adbLibChannel(): AdbLibChannel =
        adbLibChannel ?: AdbLibChannel().also { adbLibChannel = it }

    /** 取当前最优通道；已缓存且仍可用则直接返回 */
    @Suppress("UNUSED_PARAMETER")
    suspend fun channel(ctx: Context): ShellChannel = mutex.withLock {
        cached?.let { c ->
            if (c is LocalChannel) {
                if (System.currentTimeMillis() - lastLocalProbeAt < 5_000L) return@withLock c
                LsLog.i(TAG, "local 兜底缓存超过 5s，重新探测")
                cached = null
            } else if (c.isReady()) {
                return@withLock c
            } else {
                LsLog.i(TAG, "缓存通道 ${c.displayName} 已失效，重新探测")
                safeClose(c)
                cached = null
            }
        }
        probeLocked(ctx)
    }

    /** 强制重新探测（用户点了"一键启动"或通道出错时调用） */
    @Suppress("UNUSED_PARAMETER")
    suspend fun reprobe(ctx: Context): ShellChannel = mutex.withLock {
        cached?.let { safeClose(it) }
        cached = null
        lastLocalProbeAt = 0L
        probeLocked(ctx, userInitiated = true)
    }

    @Suppress("UNUSED_PARAMETER")
    private suspend fun probeLocked(ctx: Context, userInitiated: Boolean = false): ShellChannel {
        // 唯一特权通道：adblib → 127.0.0.1:5555。
        val lib = adbLibChannel()
        // 退避只管**自动**重连（探活/热路径），不能管用户主动触发的探测：
        // 现场「一键启动」点下去先 reprobe，若正撞在 5/10/20s 退避窗口里就直接降级 local，
        // 按钮停在「连接权限通道…」直到 25s 超时 —— 用户看到的就是"点了没反应"。
        // 所以 userInitiated=true 时清掉退避，立刻真连一次。
        if (userInitiated) AdbKeepAlive.resetBackoffForRetry()
        if ((userInitiated || AdbKeepAlive.mayConnect()) &&
            withContext(Dispatchers.IO) { lib.connect() }
        ) {
            AdbKeepAlive.mark(true)
            LsLog.i(TAG, "选用内置 ADB（adblib）通道 ${lib.endpoint()}")
            return lib.also { cached = it }
        }
        LsLog.w(TAG, "adblib 不可用：${lib.lastDetail}（退避 ${AdbKeepAlive.backoffMs}ms）")
        // 1.4.119：端口关了就顺手自愈一次（写 adb_wifi_enabled=1），结论进日志；冷却 2 分钟。
        // 以前这里直接降级 local，端口一关就永久没有特权通道，只能人工上车开开发者选项。
        runCatching { AdbNetRestore.ensure(ctx) }.onFailure { LsLog.w(TAG, "adb 自愈异常：" + it.message) }

        // 兜底：本机 exec（无 input/settings 特权）
        LsLog.w(TAG, "无特权通道可用，降级到本机 exec（无法注入按键）")
        lastLocalProbeAt = System.currentTimeMillis()
        return local.also { cached = it }
    }

    private fun safeClose(c: ShellChannel) { runCatching { c.close() } }

    fun currentAdbEndpoint(): String = adbLibChannel().endpoint()

    /**
     * 分块写文件：base64 分片 → cat 拼接 → 字节数/sha256 校验 → 原子替换。
     * 公共实现见 [ChunkedFileWriter]，这里绑定 ShellManager 通道与全局串行锁。
     */
    suspend fun writeFileChunked(
        ctx: Context,
        content: String,
        targetPath: String,
        chunk: Int = CHUNK_SIZE,
        mode: String = "755"
    ): ShellOutput = ChunkedFileWriter.writeBytes(
        bytes = content.toByteArray(),
        targetPath = targetPath,
        mode = mode,
        tag = TAG,
        chunkSize = chunk,
        logChunks = true,
        exec = { cmd, timeoutMs -> exec(ctx, cmd, timeoutMs) }
    )

    /** 二进制版本的分块写（dex / 图片 / 任何非文本内容），避免 String 的 UTF-8 重编码。 */
    suspend fun writeBinaryChunked(
        ctx: Context,
        bytes: ByteArray,
        targetPath: String,
        chunk: Int = CHUNK_SIZE,
        mode: String = "644"
    ): ShellOutput = ChunkedFileWriter.writeBytes(
        bytes = bytes,
        targetPath = targetPath,
        mode = mode,
        tag = TAG,
        chunkSize = chunk,
        logChunks = true,
        exec = { cmd, timeoutMs -> exec(ctx, cmd, timeoutMs) }
    )

    /**
     * 分块大小。
     *
     * 从 2048 降到 512：adblib 的 open() 在 service 串偏长时（>2KB 起）会在真车上丢字节/重复字节，
     * 实测 2048 分片会写出 8436 或 756 字节这种完全对不上的长度，而同样的命令走 pc 端 adb 是对的。
     * 512 分片后 service 串约 600 字节，远低于 adbd maxdata，稳定。
     * 代价只是分片数变多（一个 5KB dex 约 14 次 exec），这是一次性安装，可以接受。
     */
    // 1.4.120：512 → 2000。512 时 6.5 KB 的 base64 要 13 条 printf 才写完，每条都新开一个
    // adbd shell stream —— 现场 `Stream open actively rejected by remote peer` 的流量大头就是这里。
    // adblib 握手 maxdata=4096，单条命令 2000+60 字节仍安全；分片数降到 4。
    private const val CHUNK_SIZE = 2000

    /** 失败路径重探的最小间隔（1.4.9：防止采样失败触发建连风暴，见 docs/03 §7） */
    private const val AUTO_REPROBE_MIN_GAP_MS = 5_000L
    @Volatile private var lastAutoReprobeAt = 0L

    /**
     * 1.4.126：全局串行化。实车 19:56 的证据 —— fid 轮询、看门狗、nav 采集拉起、dex 校验
     * 同时各开一条 adbd shell stream，adbd 直接回 "Stream open actively rejected by remote peer"，
     * 一次失败又触发退避闸门，把后面所有命令（包括 lswatch.sh 写入）一起跳过，
     * 表现成 "navwatch 拉起 = false (空)"。adbd 的 shell 槽位本来就只有几条，
     * 串行排队比并发抢更划算：一条命令几十毫秒，排队代价远小于重连+退避的代价。
     */
    private val execLock = kotlinx.coroutines.sync.Mutex()

    /** 执行一条命令。失败会自动重探一次，容忍 adbd 重启的窗口期 */
    suspend fun exec(ctx: Context, cmd: String, timeoutMs: Long = 8_000L, bestEffort: Boolean = false,
                     bypassCooldown: Boolean = false): ShellOutput =
        execLock.withLock { execSerial(ctx, cmd, timeoutMs, bestEffort, bypassCooldown) }

    /**
     * 特权执行（保活路径专用）：只走 adblib（uid2000）；当前通道是 LocalChannel 时
     * 直接返回 `NO_PRIVILEGED` 失败，**绝不降级**执行 —— app uid 调 wakeUp/压背光只会被
     * DEVICE_POWER 拒，静默降级等于白跑。
     * 注意：exitCode 只反映 adbd shell 的退出码，`service call` 的异常栈也写在 stdout 里，
     * 调用方要自己检查 stdout。
     */
    suspend fun execPrivileged(ctx: Context, cmd: String, timeoutMs: Long = 3_000L): ShellOutput =
        execLock.withLock { execSerial(ctx, cmd, timeoutMs, bestEffort = true, requirePrivileged = true) }

    private suspend fun execSerial(ctx: Context, cmd: String, timeoutMs: Long, bestEffort: Boolean,
                                   bypassCooldown: Boolean = false, requirePrivileged: Boolean = false): ShellOutput {
        // adblib 挂起后 isReady() 仍为 true，不探活会拿一条已死的 socket 去跑命令，白等一个超时
        keepAliveIfNeeded()
        val ch = channel(ctx)
        if (requirePrivileged && !ch.isPrivileged()) {
            LsLog.w(TAG, "特权执行被拒绝：当前通道 ${ch.displayName} 非特权，不降级")
            return ShellOutput(NO_PRIVILEGED, -1)
        }
        // 硬超时：adblib 的 exec 在 adbd 槽位被占死时会永久阻塞，
        // 而它一卡住就同时持有通道与互斥，RPC（连 ping）都进不来（真车 17:3x 实测）。
        val first = kotlinx.coroutines.withTimeoutOrNull(timeoutMs + 3_000L) {
            ch.exec(cmd, timeoutMs, bestEffort)
        } ?: run {
            LsLog.w(TAG, "exec 硬超时（" + timeoutMs + "ms），关闭通道: " + cmd.take(60))
            runCatching { safeClose(ch) }
            cached = null
            // 1.4.120：bestEffort 退出时不占「5s 重探闸门」—— 一次慢截屏不该让接下来
            // 5 秒内的所有命令直接返回失败（实车 129 次/70s 的主因）。
            return ShellOutput("", -1)
        }
        if (first.exitCode != -1) return first
        // bestEffort：慢命令失败就失败，不重探、不占闸门（1.4.120）。
        if (bestEffort) return ShellOutput("", -1)
        // 超时/异常：必须先把这条通道**关掉**再重探。
        // adblib 的 socket 一旦被不退出子进程占住（例如 `logcat -d -s TAG:*` 在真机上不返回），
        // isReady() 仍为 true，重探会拿到同一条死连接 —— 1.2.29 就是这样把整条特权通道拖死的
        // （之后连 echo 都超时，手势注入与卡片判据一起瘫）。
        // 【1.4.9】失败路径限频：旧实现在每次 exitCode=-1 时都 safeClose+reprobe，
        // 而卡片采样每 2s 一次 sustains 偶发失败 → 变成 2.2s 一轮的「建连+握手」风暴
        // （ls.log 实测，见 docs/03 §7 遗留问题）。5s 内只允许一次重探，其余直接失败返回，
        // 交给采样自己的 5s 退避；下一次 exec 若缓存已清会自然重建。
        val now = System.currentTimeMillis()
        if (!bypassCooldown && now - lastAutoReprobeAt < AUTO_REPROBE_MIN_GAP_MS) {
            // 1.4.120：这条是「重探冷却」而不是通道真的坏了，改成 I 级并换措辞 ——
            // 原来用 W「通道执行失败」把它和真实故障混在一起，复验断言也跟着误判（1 次真实失败刷出几十条）。
            LsLog.i(TAG, "重探冷却中（跳过本次）: " + cmd.take(50))
            return ShellOutput("", -1)
        }
        lastAutoReprobeAt = now
        runCatching { safeClose(ch) }
        cached = null
        LsLog.w(TAG, "通道 ${ch.displayName} 执行失败，已关闭并重探后重试一次: " + cmd.take(60))
        val ch2 = reprobe(ctx)
        return ch2.exec(cmd, timeoutMs, bestEffort)
    }


    /**
     * 探活 + 自愈。仅在当前通道是 adblib 且已到 14s 门限时真正发一次 echo。
     *
     * 返回 true 表示通道可用。任何异常都不抛出——调用方是手势热路径，
     * 所以故意不收 Context 参数（探活路径上不需要它，也不该在这里碰 SharedPreferences）。
     */
    suspend fun keepAliveIfNeeded(): Boolean {
        val lib = adbLibChannel
        if (lib == null || cached !== lib || !lib.isReady()) return cached?.isReady() == true
        return runCatching { AdbKeepAlive.probeAndHeal(lib) { lib.connect() } }
            .getOrElse { e ->
                LsLog.w(TAG, "adblib 探活异常: " + (e.message ?: e.javaClass.simpleName))
                false
            }
    }

    /** 界面/流程用的「当前通道」快照：不触发探测，拿不到就返回 local（只读，无特权） */
    fun localChannelForDisplay(): ShellChannel = cached ?: local

    fun currentChannelName(): String = when {
        cached != null -> cached!!.displayName
        adbLibChannel?.isReady() == true -> adbLibChannel!!.displayName
        else -> "未探测"
    }
    fun currentChannelId(): String = when {
        cached != null -> cached!!.id
        adbLibChannel?.isReady() == true -> adbLibChannel!!.id
        else -> "none"
    }
    /**
     * 是否有特权通道。
     *
     * 1.2.22 修正：以前只看 [cached]，而 cached 只在 [channel]/[reprobe] 里赋值。
     * 界面 onResume 刷新状态时如果预热还没跑完，就会显示「已授权 / 特权=否」
     * 这种自相矛盾的状态 —— 现场截图里正是它。这里在 cached 为空时直接问
     * [AdbLibChannel.isReady]（它就是通道的真实健康口径），口径与 [adbAuthState] 一致。
     */
    fun isPrivileged(): Boolean = cached?.isPrivileged() == true ||
        adbLibChannel?.isReady() == true

    /** 内置 ADB 握手状态（未授权时界面据此给真实引导，不误导用户等弹窗） */
    fun adbAuthState(): AdbAuthState {
        val lib = adbLibChannel
        if (lib != null && lib.isReady()) return AdbAuthState.AUTHORIZED
        return if (AdbEndpoint.probe()) AdbAuthState.TCP_CONNECTED else AdbAuthState.PORT_CLOSED
    }

    /** 界面显示用的完整状态 */
    fun statusLines(): LinkedHashMap<String, String> {
        val m = LinkedHashMap<String, String>()
        m["内置 ADB 端点"] = currentAdbEndpoint()
        val state = when (adbAuthState()) {
            AdbAuthState.AUTHORIZED -> "已授权"
            AdbAuthState.WAITING_USER -> "等待车机屏幕点「允许」"
            AdbAuthState.UNAUTHORIZED -> "未授权（密钥未被信任）"
            AdbAuthState.PORT_CLOSED -> "端口未监听（5555 未开启）"
            AdbAuthState.CONNECT_TIMEOUT -> "连接/握手超时（端口是否监听未知）"
            AdbAuthState.TCP_CONNECTED -> "已连接，握手未完成"
        }
        val detail = adbLibChannel?.lastDetail?.takeIf { it.isNotBlank() }
        val tail = when {
            detail != null && adbLibChannel?.isReady() == true -> " · $detail"
            !AdbKeepAlive.healthy -> " · 探活失败（自动重建中）"
            else -> ""
        }
        m["ADB 授权"] = state + tail
        // 看门狗状态读缓存，不在刷新路径上发起 shell 调用
        m["shell 看门狗"] = WatchdogInstaller.stateText
        return m
    }

    /** 界面提示语：告诉用户下一步该做什么 */
    fun hint(): String {
        return when {
            isPrivileged() -> "shell 通道就绪，可以执行一键激活。"
            adbAuthState() == AdbAuthState.WAITING_USER ->
                "公钥已发到车机，请立刻看车机屏幕点「允许」；点完回「设置」页按「一键获取ADB」确认。"
            adbAuthState() == AdbAuthState.UNAUTHORIZED ->
                "端口已连通，但车机没有信任内置密钥。请点「一键获取ADB」并留意车机屏幕弹窗。"
            adbAuthState() == AdbAuthState.CONNECT_TIMEOUT ->
                "内置 ADB 探测超时（${currentAdbEndpoint()} 没回包），端口是否监听未知。" +
                    "仍不行再确认开发者选项里的 USB 调试已开启。"
            adbAuthState() == AdbAuthState.PORT_CLOSED ->
                "127.0.0.1:5555 端口未监听。请点右侧「打开 ADB 调试」进入车机页面开无线 ADB；" +
                    "或到车机开发者选项开启 USB 调试。"
            else ->
                "正在探测本地 ADB（127.0.0.1:5555）。采用内置 adblib 通道，不需要安装任何外部 App。"
        }
    }
}
