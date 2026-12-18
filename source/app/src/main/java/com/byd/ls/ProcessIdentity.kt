package com.byd.ls

/**
 * 包名与运行进程名分离：
 * - 包名保持 com.byd.ls；
 * - <application android:process> 保留 com.byd.autovideo 作为 applicationInfo.processName，
 *   供 quickboot 的 AccOffWhite 白名单匹配；
 * - 组件显式 android:process="com.byd.ls"，实际主进程名与包名一致。
 *
 * 只用于身份判断；组件、广播、权限、安装升级仍走 [PACKAGE]。
 */
object ProcessIdentity {
    const val PACKAGE = "com.byd.ls"
    const val MAIN_PROC = PACKAGE
    /** Manifest applicationInfo.processName；仅用于白名单匹配，不是运行时进程名。 */
    const val WHITELIST_APP_PROC = "com.byd.autovideo"

    fun isMain(procName: String?): Boolean = procName == MAIN_PROC
}
