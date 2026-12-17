package com.byd.ls.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自动点击弹窗的纯判定单测（不依赖车机）：
 * 白名单识别只认这两个弹窗的文本/几何特征，常驻系统窗口和别的文案必须全部拒绝。
 */
class PopupAutoConfirmTest {

    // 2026-12-17 09:41 车机取证原文（BydDialog 三节点拼起来的样子）
    private val bootText =
        "提示 智能领航设置成功，开启自适应巡航功能您的爱车将进入全速段道路居中领航功能，请确保双手未离开方向盘； 注意行车安全！ 确定"

    @Test
    fun `boot popup text is recognized only by its key phrase`() {
        assertTrue(PopupAutoConfirm.isBootPopupText(bootText))
        assertTrue(PopupAutoConfirm.isBootPopupText("智能领航设置成功"))
        assertFalse(PopupAutoConfirm.isBootPopupText(null))
        assertFalse(PopupAutoConfirm.isBootPopupText(""))
        assertFalse(PopupAutoConfirm.isBootPopupText("导航推送：前方拥堵，是否切换路线"))
        assertFalse(PopupAutoConfirm.isBootPopupText("请打开智能领航开关"))
    }

    @Test
    fun `nav dialog text is recognized only by its key phrase`() {
        // 7.24 实车事件原文（event.text 拼接）
        assertTrue(PopupAutoConfirm.isNavDialogText("收到路线“上海市” 是否导航 确定 取消"))
        assertTrue(PopupAutoConfirm.isNavDialogText("是否导航"))
        assertFalse(PopupAutoConfirm.isNavDialogText(null))
        assertFalse(PopupAutoConfirm.isNavDialogText(""))
        assertFalse(PopupAutoConfirm.isNavDialogText("已为你打开导航"))
    }

    @Test
    fun `confirm text matches only the confirm button label`() {
        assertTrue(PopupAutoConfirm.isConfirmText("确定"))
        assertTrue(PopupAutoConfirm.isConfirmText(" 确定 "))
        assertFalse(PopupAutoConfirm.isConfirmText("取消"))
        assertFalse(PopupAutoConfirm.isConfirmText("确定要退出吗"))
        assertFalse(PopupAutoConfirm.isConfirmText(null))
    }

    @Test
    fun `nav card sample bounds accepted`() {
        // 实车两种尺寸：Rect(96,147-673,390) 和 Rect(96,147-630,347)
        assertTrue(PopupAutoConfirm.isNavCardBounds(96, 147, 673, 390))
        assertTrue(PopupAutoConfirm.isNavCardBounds(96, 147, 630, 347))
        assertTrue(PopupAutoConfirm.isNavCardBounds(96, 147, 694, 390))
    }

    @Test
    fun `nav card tolerance accepts smaller and larger cards in top-left area`() {
        assertTrue(PopupAutoConfirm.isNavCardBounds(80, 120, 420, 260))   // 340×140 小卡片
        assertTrue(PopupAutoConfirm.isNavCardBounds(100, 150, 950, 600))  // 850×450 大卡片
        assertTrue(PopupAutoConfirm.isNavCardBounds(0, 60, 300, 160))     // 边界值刚好命中
    }

    @Test
    fun `persistent system windows never match nav card geometry`() {
        // 状态栏 / 导航栏 / ScreenDecorOverlay / AssistPreviewPanel / DockDivider / 1×1 overlay
        assertFalse(PopupAutoConfirm.isNavCardBounds(0, 0, 1920, 48))
        assertFalse(PopupAutoConfirm.isNavCardBounds(0, 990, 1920, 1080))
        assertFalse(PopupAutoConfirm.isNavCardBounds(0, 0, 1920, 1080))
        assertFalse(PopupAutoConfirm.isNavCardBounds(0, 705, 1920, 1080))
        assertFalse(PopupAutoConfirm.isNavCardBounds(960, 500, 961, 501))
        assertFalse(PopupAutoConfirm.isNavCardBounds(0, 0, 0, 1080))
        // 太靠下 / 太宽 / 太窄的都不算
        assertFalse(PopupAutoConfirm.isNavCardBounds(96, 500, 673, 800))
        assertFalse(PopupAutoConfirm.isNavCardBounds(96, 147, 1400, 390))
        assertFalse(PopupAutoConfirm.isNavCardBounds(96, 147, 200, 390))
    }
}