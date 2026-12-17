package com.byd.ls.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.byd.ls.service.A11yHealer
import com.byd.ls.service.ClusterCardKeeper
import com.byd.ls.service.LsAccessibilityService
import com.byd.ls.util.LsLog

/**
 * App 内部动作入口：通知自愈。
 *
 * 必须保持 android:exported="false"：这里的 action 来自本应用的通知/内部调用，
 * 不能给车机上其它 App 直接触达。外部拉起只走 [RestartReceiver] 的 ACTION_RESTART。
 */
class LocalActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            ACTION_HEAL_GESTURE -> {
                runCatching { A11yHealer.healAsync(context, "notif-heal") }
                return
            }
            ACTION_HEAL_CARD -> {
                Thread { runCatching { ClusterCardKeeper.heal(context, "notif-card") } }
                    .apply { isDaemon = true }.start()
                return
            }
        }

        if (intent?.action == ACTION_A11Y_SOFT_RESET) {
            val ok = LsAccessibilityService.instance?.softReset() ?: false
            LsLog.e(TAG, "A11Y_SOFT_RESET disableSelf=" + ok)
            return
        }
    }

    companion object {
        private const val TAG = "LocalActionRx"
        const val ACTION_HEAL_GESTURE = "com.byd.ls.action.HEAL_GESTURE"
        const val ACTION_HEAL_CARD = "com.byd.ls.action.HEAL_CARD"
        const val ACTION_A11Y_SOFT_RESET = "com.byd.ls.action.A11Y_SOFT_RESET"
    }
}
