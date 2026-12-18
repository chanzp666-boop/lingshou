package com.byd.ls.shell

import android.content.Context
import android.os.PowerManager
import com.byd.ls.cluster.ui.CardActivity
import com.byd.ls.LsApp
import com.byd.ls.cluster.FeatureGate
import com.byd.ls.util.LsLog
import kotlinx.coroutines.runBlocking
import java.util.Locale

/**
 * fid 直读（1.4.118）：一次 app_process 读完 FidCatalog 全部条目。
 *
 * 走 helper 的 `--fids "dev:fid,fid;dev:fid"`，即 autoservice 的 txn 9（getIntArray）；
 * 该 fid 在 txn 9 上返回无效码（-10011/-10013）时，helper 内部再按 txn 5（getInt）
 * 和 txn 7（getFloat）单条重试 —— 智驾电芯电压这类量只有 float 通道有值。
 *
 * 与 VehicleBridge 的差别：不再逐个 getter 反射，也不需要任何 BYDAuto 权限，
 * 129 条参数一次进程内读完（实机 0.37 s）。
 */
object FidDirect {

    private const val TAG = "LsFid"
    private const val OUT_FILE = "/data/local/tmp/ls-fid.txt"
    private const val TIMEOUT_MS = 20_000L
    private const val CACHE_MS = 1_000L

    /** 无效返回码（本固件族的 0xFFF 段，比 BYDAUTO_COMMAND_RESULT_* 更细）。 */
    private val INVALID_RAW = setOf("-10011", "-10013", "-2147482645")

    class Snapshot(
        @JvmField val at: Long,
        @JvmField val values: Map<String, Double>,
        @JvmField val raw: Map<String, String>,
        @JvmField val error: String,
    ) {
        fun value(name: String): Double = values[name] ?: Double.NaN
        fun has(name: String): Boolean = values.containsKey(name)
        override fun toString(): String = "fid@" + at + " n=" + values.size + (if (error.isEmpty()) "" else " err=" + error)
    }

    @Volatile
    var last: Snapshot? = null
        private set

    @Volatile
    var lastError: String = ""
        private set

    /** 成功日志限频：整表 1s 一版，没必要每秒写一行。 */
    private var lastLogAt = 0L

    /** 上一轮快照的来源：app / socket / exec（1.4.133 起 app 域直读优先）。 */
    @Volatile
    var lastVia: String = ""
        private set

    /** dev:fid 反查，用于把原始读数映射回符号名。 */
    private val byAddr: Map<String, FidCatalog.Fid> =
        FidCatalog.all.associateBy { it.dev.toString() + ":" + it.fid }

    @JvmStatic
    fun values(): Map<String, Double> = last?.values ?: emptyMap()

    @Volatile
    private var appCtx: Context? = null

    @Volatile
    private var running = false

    private var pollThread: Thread? = null

    /**
     * 轮询节拍：3 s 醒一次、缓存 1 s。
     *
     * 1.5.4.41：探针证实胎压/油耗/SOC 都拿不到可靠的被动事件（胎压事件单 id 无轮位，
     * 且正是 1.4.53 删掉的错误源），事件无法替代整表直读。把 1 s 放宽到 3 s，
     * 卡片字段仍是全量直读，只是刷新粒度变粗；CPU 从约 1.1% 降到约 0.4%。
     */
    private const val POLL_MS = 3_000L

    @JvmStatic
    fun snapshot(): Snapshot? {
        if (!FeatureGate.card() || !FeatureGate.vehicle()) return null
        start()
        return last
    }

    /**
     * 非阻塞取快照：只唤醒后台轮询线程，立刻返回当前缓存。
     *
     * 曾经的实机故障：在调用线程里 runBlocking 走 ensureDaemon + adblib exec，
     * 通道被 nav_probe 的 screencap 占住时单次阻塞 15 s 以上，把 VehicleData 的刷新线程
     * 锁死（logcat「刷新卡死 15008ms，强制解锁」，胎压还退回 -1）。改后台轮询后永不阻塞。
     */
    @JvmStatic
    fun refresh(ctx: Context?, force: Boolean = false): Snapshot? {
        val c = ctx ?: LsApp.appContext()
        if (c != null && appCtx == null) appCtx = c.applicationContext
        if (!FeatureGate.card() || !FeatureGate.vehicle()) {
            stop()
            return null
        }
        start()
        if (force) {
            val t = Thread({ runCatching { pollOnce() } }, "LsFidOnce")
            t.isDaemon = true
            t.start()
        }
        return last
    }

    /** 1.5.3beta2：油耗/胎压全关时立即停两条 while(true) 线程。 */
    @JvmStatic
    fun stop() {
        running = false
        runCatching { pollThread?.interrupt() }
        last = null
    }

    private fun start() {
        if (!FeatureGate.card() || !FeatureGate.vehicle() || running) return
        synchronized(this) {
            if (!FeatureGate.card() || !FeatureGate.vehicle() || running) return
            running = true
            val t = Thread({
                while (running && FeatureGate.card() && FeatureGate.vehicle()) {
                    runCatching { pollOnce() }.onFailure { LsLog.w(TAG, "poll: " + it.message) }
                    if (!running) break
                    try {
                        Thread.sleep(POLL_MS)
                    } catch (ignored: InterruptedException) {
                        if (!running) break
                    }
                }
                running = false
                pollThread = null
            }, "LsFidPoll")
            pollThread = t
            t.isDaemon = true
            t.start()
        }
    }

    private fun pollOnce() {
        if (!FeatureGate.card() || !FeatureGate.vehicle()) return
        val ctx = appCtx ?: return
        // 1.5.7：屏幕关闭或卡片窗口不可见（如熄火/息屏/切走仪表）时不再整表读 FID；
        // LsFidPoll 仍按 POLL_MS 低频 sleep，恢复可见后下一轮自动恢复 3s 读取。
        if (!CardActivity.hasWindow()) return
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null && !pm.isInteractive) return
        val prev = last
        if (prev != null && System.currentTimeMillis() - prev.at < CACHE_MS) return
        val text = runBlocking { fetchText(ctx) }.orEmpty()
        if (text.isEmpty() || text.startsWith("ERR")) {
            lastError = "空输出 " + text.take(80) + " / " + HelperBridge.lastError
            LsLog.w(TAG, lastError)
            return
        }
        val raw = LinkedHashMap<String, String>()
        val vals = LinkedHashMap<String, Double>()
        for (line in text.lineSequence()) {
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val addr = line.substring(0, eq).trim()
            val v = line.substring(eq + 1).trim()
            raw[addr] = v
            val fid = byAddr[addr] ?: continue
            val d = decode(fid, v) ?: continue
            vals[fid.name] = d
        }
        // SOC 兜底：1014 那条偶尔在整车未上电时无值，充电域那条（1009）可补。
        if (!vals.containsKey("soc")) vals["socCharging"]?.let { vals["soc"] = it }
        val snap = Snapshot(System.currentTimeMillis(), vals, raw, "")
        last = snap
        lastError = ""
        val now = System.currentTimeMillis()
        if (now - lastLogAt >= 30_000L) {
            lastLogAt = now
            LsLog.i(TAG, "ok n=" + vals.size + "/" + raw.size + " via=" + lastVia + " " + describe())
        }
    }

    /**
     * 1.5.7：只轮询本进程实际消费的字段。全表 140 条里大部分是历史探测项，
     * 每 3s 全读会为无效项逐个触发 txn5/7 回退，白占 LsFidPoll。
     * 新增消费字段时必须同步加入 POLL_NAMES（发版前用日志 n=xx/23 复核）。
     */
    private val POLL_NAMES = setOf(
        "soc", "socCharging", "socSaveMode",
        "evRangeKm", "fuelRangeKm", "fuelConsumption",
        "maxCellVoltage", "minCellVoltage", "maxBatTemp", "minBatTemp",
        "hvVoltage", "insulationKohm", "chargeGunState",
        "insideTemp", "exteriorTemp",
        "tirePressFL", "tirePressFR", "tirePressRL", "tirePressRR",
        "driveMode", "workMode", "suspensionMode", "recycleFb",
    )

    private val pollAddrKeys: Set<String> by lazy {
        FidCatalog.all.asSequence()
            .filter { it.name in POLL_NAMES }
            .map { it.dev.toString() + ":" + it.fid }
            .toSet()
    }

    /**
     * 与 helper allSpec() 同一拼法；FidTable 已搬到 app 源集。
     * 1.5.7：优先按 POLL_NAMES 过滤，仍保持 FidTable 的设备分组。
     */
    private val allSpecCache: String by lazy {
        val sb = StringBuilder()
        for (row in com.byd.ls.helper.FidTable.ALL) {
            val dev = row[0]
            val fids = (1 until row.size).map { row[it] }
                .filter { (dev.toString() + ":" + it) in pollAddrKeys }
            if (fids.isEmpty()) continue
            if (sb.isNotEmpty()) sb.append(';')
            sb.append(dev).append(':')
            fids.forEachIndexed { i, fid ->
                if (i > 0) sb.append(',')
                sb.append(fid)
            }
        }
        sb.toString()
    }

    /**
     * 1.4.133：app 域直读优先 → helper socket → 一次性 app_process。
     *
     * app 域这条路是第 10 条的落地：getInstance 传 BydPermissionContext 之后，
     * txn 9 在 app 进程内与 shell 域回包等价（实测 app `ints=0,3,72,126,270`
     * vs shell `ints=0,3,71,125,270`），服务端不按 uid 校验签名权限。
     * 于是整张 129 条表变成几次进程内 binder 调用，不再需要 helper dex、
     * adblib 通道、一次性 app_process，也不再需要每次改表 push ls-helper.apk。
     */
    private suspend fun fetchText(appCtx: Context): String? {
        val viaApp = try {
            BydDirect.fidsTextApp(allSpecCache)
        } catch (t: Throwable) {
            LsLog.w(TAG, "app 域直读异常: " + t.message)
            null
        }
        if (viaApp != null && viaApp.isNotEmpty() && !viaApp.startsWith("ERR")) {
            lastVia = "app"
            return viaApp
        }
        // 回退 1：常驻 helper 的 abstract socket（"fidsall" 一行命令）。
        // 不占 adblib 通道 —— nav_probe 的 screencap 一超时就会关通道并静默 30/60 s
        //（docs/13 §4.1），fid 读会被连带饿死；socket 走常驻进程内的 binder，互不相干。
        val viaSocket = try {
            HelperBridge.socketQueryMulti(appCtx, "fidsall").orEmpty()
        } catch (t: Throwable) {
            ""
        }
        if (viaSocket.isNotEmpty() && !viaSocket.startsWith("ERR")) {
            lastVia = "socket"
            return viaSocket
        }
        // 回退：一次性 app_process（要先确认 dex 在车上）。
        if (!HelperBridge.ensureDexOnly(appCtx)) {
            lastError = "dex 未就绪：" + HelperBridge.lastError
            return null
        }
        val one = execOnce(appCtx)
        if (one != null && one.isNotEmpty() && !one.startsWith("ERR")) lastVia = "exec"
        return one
    }

    /** 一次性进程读法（常驻 socket 不可用时的兜底）。 */
    private suspend fun execOnce(appCtx: Context): String? {
        val cmd = "sh -c 'env CLASSPATH=" + HelperBridge.tmpDexPath() + " app_process /system/bin " +
            "com.byd.ls.helper.HelperMain --fidsall > " + OUT_FILE + " 2>&1'; cat " + OUT_FILE
        val r = try {
            ShellManager.exec(appCtx, cmd, TIMEOUT_MS)
        } catch (t: Throwable) {
            LsLog.w(TAG, "exec: " + t.message)
            return null
        }
        val first = r.stdout.trim()
        if (first.isNotEmpty() && !first.startsWith("ERR")) return first
        // 通道偶尔把组合命令的回读丢掉；helper 已把结果落盘，单独 cat 一次即可救回。
        val again = try {
            ShellManager.exec(appCtx, "cat " + OUT_FILE, TIMEOUT_MS)
        } catch (t: Throwable) {
            null
        }
        return again?.stdout?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("ERR") }
    }

    /** 原始串 → 显示值；无效返回 null（该 fid 本车不支持或此刻无值）。 */
    private fun decode(fid: FidCatalog.Fid, v: String): Double? {
        if (v.isEmpty() || INVALID_RAW.contains(v)) return null
        if (v.endsWith("f")) {
            val f = v.dropLast(1).toDoubleOrNull() ?: return null
            // txn 7 对不支持的 fid 一律回 -1.0，与真实负值无法区分，按无值处理。
            if (f == -1.0) return null
            return if (fid.kind == FidCatalog.Kind.INT_SCALED) f * fid.scale + fid.offset else f
        }
        val i = v.toDoubleOrNull() ?: return null
        return when (fid.kind) {
            FidCatalog.Kind.INT_SCALED -> i * fid.scale + fid.offset
            FidCatalog.Kind.INT_TEMP_C_OFS40 -> i - 40.0
            FidCatalog.Kind.INT_KPA -> i
            FidCatalog.Kind.FLOAT_PERCENT, FidCatalog.Kind.FLOAT_KWH,
            FidCatalog.Kind.FLOAT_KW, FidCatalog.Kind.FLOAT_VOLT,
            FidCatalog.Kind.FLOAT_AMP, FidCatalog.Kind.FLOAT_LITERS -> i
            else -> i + fid.offset
        }
    }

    /** 调试用：一行摘要，便于 adb logcat / 卡片角落观察。 */
    @JvmStatic
    fun describe(): String {
        val s = last ?: return "fid=null " + lastError
        val sb = StringBuilder(String.format(Locale.US, "n=%d", s.values.size))
        for (k in listOf("soc", "mileage", "evRangeKm", "tirePressFL", "tirePressFR", "insideTemp")) {
            if (s.has(k)) sb.append(' ').append(k).append('=').append(String.format(Locale.US, "%.1f", s.value(k)))
        }
        // 1.4.135：云辇C 模式是枚举（1 舒适 / 2 运动），用整数打，便于复验时一眼看出当前是哪一档。
        if (s.has("suspensionMode")) sb.append(" susp=").append(String.format(Locale.US, "%.0f", s.value("suspensionMode")))
        return sb.toString()
    }
}
