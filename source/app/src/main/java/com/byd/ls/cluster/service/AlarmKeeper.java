package com.byd.ls.cluster.service;

import com.byd.ls.cluster.cfg.ClusterDebug;
import com.byd.ls.receiver.BootReceiver;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;

/**
 * 存活兜底：这台车机熄火只是休眠、不重启（实测 uptime 连续累加，BOOT_COMPLETED 永远不来），
 * 熄火后系统会把我们进程杀掉，点火时也没有任何广播叫醒我们。
 * 所以自己排单次精确闹钟，每次 TICK 起来先排下一次：
 *   开机/唤醒后 3 分钟 → 15 秒一次（尽快收敛）；
 *   常态 → 30 秒一次（降低空转唤醒）；
 *   卡片没了 → 10 秒一次（点火后尽快收敛）。
 * Android 的 setRepeating 最小周期是 60 秒且不精确，所以这里用「单次链式」。
 */
public final class AlarmKeeper {
    public static final long PERIOD_FAST = 15000L;
    public static final long PERIOD_STEADY = 30000L;
    public static final long PERIOD_LOST = 10000L;

    private static final long FAST_WINDOW_MS = 3 * 60 * 1000L;
    private static final long TICK_GAP_MS = 45 * 1000L;
    private static final int REQ = 1001;

    /** 0 = 还没排过；首次排闹钟时从当前时刻开一个快速窗口。 */
    private static volatile long fastUntil = 0L;
    private static volatile long lastTickAt = 0L;

    private AlarmKeeper() {}

    /** 开机/亮屏/唤醒：接下来 3 分钟用 15 秒节拍。 */
    public static void noteWakeOrBoot() {
        long next = SystemClock.elapsedRealtime() + FAST_WINDOW_MS;
        if (next > fastUntil) fastUntil = next;
    }

    /** TICK 间隔明显变长，说明刚经历休眠；补一个快速窗口。 */
    public static void noteTick() {
        long now = SystemClock.elapsedRealtime();
        long prev = lastTickAt;
        lastTickAt = now;
        if (prev != 0L && now - prev > TICK_GAP_MS) noteWakeOrBoot();
    }

    public static void schedule(Context ctx, boolean cardAlive) {
        long now = SystemClock.elapsedRealtime();
        if (fastUntil == 0L) fastUntil = now + FAST_WINDOW_MS;
        schedule(ctx, periodFor(cardAlive, now, fastUntil));
    }

    public static void schedule(Context ctx) {
        schedule(ctx, true);
    }

    static long periodFor(boolean cardAlive, long nowElapsed, long fastUntilElapsed) {
        if (!cardAlive) return PERIOD_LOST;
        return nowElapsed < fastUntilElapsed ? PERIOD_FAST : PERIOD_STEADY;
    }

    public static void schedule(Context ctx, long delayMs) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent it = new Intent(ctx, BootReceiver.class);
            it.setAction("com.byd.ls.cluster.TICK");
            PendingIntent pi = PendingIntent.getBroadcast(ctx, REQ, it,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            long at = SystemClock.elapsedRealtime() + delayMs;
            am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
        } catch (Throwable t) {
            ClusterDebug.e("CLUSTERLAB-BOOT", "排闹钟失败: " + t);
        }
    }
}
