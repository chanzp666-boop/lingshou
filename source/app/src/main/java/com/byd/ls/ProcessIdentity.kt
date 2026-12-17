package com.byd.ls

/**
 * 包名与主进程名分离：包名保持 com.byd.ls，主进程名伪装成比亚迪白名单进程。
 *
 * 只用于身份判断；组件、广播、权限、安装升级仍走 [PACKAGE]。
 */
object ProcessIdentity {
    const val PACKAGE = "com.byd.ls"
    const val MAIN_PROC = "com.byd.autovideo"

    fun isMain(procName: String?): Boolean = procName == MAIN_PROC
}
