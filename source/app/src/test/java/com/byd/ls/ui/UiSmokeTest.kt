package com.byd.ls.ui

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.byd.ls.LsApp
import com.byd.ls.R
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * UI 冒烟测试：真实 inflate 布局并跑完 onCreate/onResume。
 *
 * 目的不是替代车机实测，而是把「安装后打开就闪退 / 点授权页就闪退」这类
 * 布局、主题、ViewBinding、主线程异常挡在构建阶段。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = LsApp::class)
class UiSmokeTest {

    @Test
    fun mainActivity_opens_without_crash() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity: AppCompatActivity = controller.get()
        assertNotNull(activity)
        assertTrue(!activity.isFinishing)
        // 1.5.5：三标签必须装出来，设置页的打开 ADB 卡片必须在 View 树里
        assertTrue(
            "缺少「设置」标签",
            hasText(activity.findViewById(android.R.id.content), "设置")
        )
        assertNotNull(activity.findViewById<View>(R.id.btn_adb_entry))
        controller.pause().stop().destroy()
    }

    private fun hasText(root: View, text: String): Boolean {
        if (root is TextView && root.text?.toString() == text) return true
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                if (hasText(root.getChildAt(i), text)) return true
            }
        }
        return false
    }
}
