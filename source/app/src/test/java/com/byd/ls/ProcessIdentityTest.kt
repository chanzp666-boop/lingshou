package com.byd.ls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 主进程伪装成 com.byd.autovideo 的身份常量回归。包名必须保持 com.byd.ls。 */
class ProcessIdentityTest {

    @Test
    fun `package and main process are pinned`() {
        assertEquals("com.byd.ls", ProcessIdentity.PACKAGE)
        assertEquals("com.byd.autovideo", ProcessIdentity.MAIN_PROC)
    }

    @Test
    fun `isMain only accepts exact process name`() {
        assertTrue(ProcessIdentity.isMain("com.byd.autovideo"))
        assertFalse("comm 截断后的 15 字符不能算主进程", ProcessIdentity.isMain("com.byd.autovid"))
        assertFalse(":guard 不是主进程", ProcessIdentity.isMain("com.byd.ls:guard"))
        assertFalse(ProcessIdentity.isMain(null))
    }
}
