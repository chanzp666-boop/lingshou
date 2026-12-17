package com.byd.ls.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 多媒体版本号 → ADB 页面选择：2024-06 之前直达设置页，之后走测试工具页。 */
class DevToolsEntryTest {

    private val oldVersion = "21.1.2.2310060.1"
    private val newVersion = "21.1.2.2601220.1"

    @Test
    fun oldFirmware_goesToAdbSettings() {
        val t = DevToolsEntry.pick(oldVersion, null, null)
        assertEquals("com.byd.byddevelopmenttools.ADBSettingsActivity", t.activity)
        assertFalse(t.newFirmware)
    }

    @Test
    fun newFirmware_goesToTestTools() {
        val t = DevToolsEntry.pick(newVersion, null, null)
        assertEquals("com.byd.byddevelopmenttools.LogControlAndTestToolsActivity", t.activity)
        assertTrue(t.newFirmware)
    }

    @Test
    fun unknownVersion_defaultsToOldFirmware() {
        val t = DevToolsEntry.pick(null, "unknown", "")
        assertEquals("com.byd.byddevelopmenttools.ADBSettingsActivity", t.activity)
        assertFalse(t.newFirmware)
    }

    @Test
    fun versionMissing_fallsBackToIncrementalOld() {
        val t = DevToolsEntry.pick(
            null,
            "QKQ1.210218.001 release-keys",
            "eng.build.20231006.011303"
        )
        assertEquals("com.byd.byddevelopmenttools.ADBSettingsActivity", t.activity)
        assertFalse(t.newFirmware)
    }

    @Test
    fun versionMissing_fallsBackToIncrementalNew() {
        val t = DevToolsEntry.pick(
            null,
            "QKQ1.210218.001 release-keys",
            "eng.build.20260122.123456"
        )
        assertEquals("com.byd.byddevelopmenttools.LogControlAndTestToolsActivity", t.activity)
        assertTrue(t.newFirmware)
    }
}
