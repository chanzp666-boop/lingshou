package com.byd.ls.cluster.service

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 1.5.4.46：TICK 节拍选择。
 *
 * 纯函数测试，不碰 AlarmManager；重点钉住三个边界：
 * 卡片丢失必须 10s、快速窗口内 15s、窗口结束后 30s。
 */
class AlarmKeeperTest {

    @Test
    fun cardLost_alwaysUsesLostPeriod() {
        assertEquals(AlarmKeeper.PERIOD_LOST, AlarmKeeper.periodFor(false, 1_000L, 9_999_999L))
    }

    @Test
    fun insideFastWindow_usesFastPeriod() {
        assertEquals(AlarmKeeper.PERIOD_FAST, AlarmKeeper.periodFor(true, 1_000L, 2_000L))
    }

    @Test
    fun afterFastWindow_usesSteadyPeriod() {
        assertEquals(AlarmKeeper.PERIOD_STEADY, AlarmKeeper.periodFor(true, 2_000L, 1_000L))
    }
}
