package com.byd.ls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 运行主进程名回到包名 com.byd.ls；applicationInfo.processName 保留 com.byd.autovideo 走白名单。 */
class ProcessIdentityTest {

    @Test
    fun `package and main process are pinned`() {
        assertEquals("com.byd.ls", ProcessIdentity.PACKAGE)
        assertEquals("com.byd.ls", ProcessIdentity.MAIN_PROC)
        assertEquals("com.byd.autovideo", ProcessIdentity.WHITELIST_APP_PROC)
    }

    @Test
    fun `isMain only accepts exact process name`() {
        assertTrue(ProcessIdentity.isMain("com.byd.ls"))
        assertFalse("白名单伪装名不是运行时主进程", ProcessIdentity.isMain("com.byd.autovideo"))
        assertFalse(":guard 不是主进程", ProcessIdentity.isMain("com.byd.ls:guard"))
        assertFalse(ProcessIdentity.isMain(null))
    }
}
