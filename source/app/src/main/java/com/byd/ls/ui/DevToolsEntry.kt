package com.byd.ls.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import com.byd.ls.util.LsLog
import java.io.File

/**
 * 打开比亚迪开发工具里的 ADB 页面，跳过新固件的密码 / 扫码验证。
 *
 * 主路径按多媒体版本号选：`/system/etc/system.prop` 里的
 * `apps.setting.product.outswver`（如 21.1.2.2310060.1），第 4 段前 6 位是
 * 固件日期；2024-06 之前进 `ADBSettingsActivity`，2024-06 及之后进
 * `LogControlAndTestToolsActivity` 的「测试工具 → 无线ADB」。
 * 读不到版本时回退 Build.DISPLAY / Build.VERSION.INCREMENTAL。
 *
 * 只做 startActivity，不点任何开关，也不依赖无障碍。
 */
object DevToolsEntry {

    private const val PKG = "com.byd.byddevelopmenttools"
    private const val ADB_SETTINGS = "$PKG.ADBSettingsActivity"
    private const val TEST_TOOLS = "$PKG.LogControlAndTestToolsActivity"

    private const val SYSTEM_PROP = "/system/etc/system.prop"
    private const val OUTSWVER = "apps.setting.product.outswver"
    private const val NEW_FIRMWARE_DATE = 20240601

    /** 21.1.2.2310060.1 → 231006（YYMMDD）。 */
    private val MULTIMEDIA_DATE = Regex("""\d+\.\d+\.\d+\.(\d{6})""")

    /** eng.build.20231006.011303 / ..._202310060001_... → 20231006。 */
    private val BUILD_DATE = Regex("(20\\d{2})(\\d{2})(\\d{2})")

    data class Target(val activity: String, val label: String, val newFirmware: Boolean)

    data class Result(val ok: Boolean, val target: Target, val error: String?)

    @Volatile
    private var lastError: String? = null

    /** 按本机多媒体版本号选主路径；解析不到时按老固件处理。 */
    fun pick(): Target = pick(readMultimediaVersion(), Build.DISPLAY, Build.VERSION.INCREMENTAL)

    internal fun pick(version: String?, display: String?, incremental: String?): Target {
        val date = multimediaDate(version) ?: buildDate(display) ?: buildDate(incremental)
        val new = date != null && date >= NEW_FIRMWARE_DATE
        return if (new) {
            Target(TEST_TOOLS, "测试工具页", true)
        } else {
            Target(ADB_SETTINGS, "ADB 设置页", false)
        }
    }

    fun open(ctx: Context): Result {
        val primary = pick()
        val other = if (primary.newFirmware) {
            Target(ADB_SETTINGS, "ADB 设置页", false)
        } else {
            Target(TEST_TOOLS, "测试工具页", true)
        }
        for (t in listOf(primary, other)) {
            try {
                val ai = ctx.packageManager.getActivityInfo(ComponentName(PKG, t.activity), 0)
                if (!ai.exported) {
                    lastError = "${t.activity} 未导出"
                    continue
                }
                val intent = Intent()
                    .setComponent(ComponentName(PKG, t.activity))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(intent)
                return Result(true, t, null)
            } catch (t2: Throwable) {
                lastError = t2.message ?: t2.javaClass.simpleName
                LsLog.w("DevToolsEntry", "open ${t.activity} failed: $lastError")
            }
        }
        return Result(false, primary, lastError)
    }

    /** 读 /system/etc/system.prop 的 apps.setting.product.outswver；读不到返回 null。 */
    private fun readMultimediaVersion(): String? = try {
        File(SYSTEM_PROP).useLines { lines ->
            lines.firstOrNull { it.substringBefore('=').trim() == OUTSWVER }
                ?.substringAfter('=', "")
                ?.trim()
        }
    } catch (_: Throwable) {
        null
    }

    private fun multimediaDate(version: String?): Int? {
        val m = MULTIMEDIA_DATE.find(version ?: return null) ?: return null
        return yymmdd(m.groupValues[1])
    }

    private fun buildDate(s: String?): Int? {
        val m = BUILD_DATE.find(s ?: return null) ?: return null
        val y = m.groupValues[1].toIntOrNull() ?: return null
        val mo = m.groupValues[2].toIntOrNull() ?: return null
        val d = m.groupValues[3].toIntOrNull() ?: return null
        if (mo !in 1..12 || d !in 1..31) return null
        return y * 10000 + mo * 100 + d
    }

    private fun yymmdd(s: String): Int? {
        val yy = s.substring(0, 2).toIntOrNull() ?: return null
        val mo = s.substring(2, 4).toIntOrNull() ?: return null
        val d = s.substring(4, 6).toIntOrNull() ?: return null
        if (mo !in 1..12 || d !in 1..31) return null
        return (2000 + yy) * 10000 + mo * 100 + d
    }
}
