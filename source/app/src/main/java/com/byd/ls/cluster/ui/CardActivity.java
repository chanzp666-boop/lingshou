package com.byd.ls.cluster.ui;

import com.byd.ls.cluster.ClusterExec;
import com.byd.ls.cluster.FeatureGate;
import com.byd.ls.cluster.data.Card;
import com.byd.ls.cluster.cfg.ClusterDebug;
import com.byd.ls.cluster.cfg.ClusterStyle;
import com.byd.ls.cluster.cfg.Ver;
import com.byd.ls.cluster.data.LyricLoader;
import com.byd.ls.cluster.data.MediaListener;
import com.byd.ls.cluster.data.NavState;
import com.byd.ls.cluster.data.VehicleData;
import com.byd.ls.cluster.data.YBPrivilege;
import com.byd.ls.cluster.service.AlarmKeeper;
import com.byd.ls.util.LsLog;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.BitmapShader;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.View;
import android.view.WindowManager;

public class CardActivity extends Activity {

    private static boolean askedAdb = false;

    /** v4.0：自建 ADB 连接，不再走 Shizuku。连上后自动补授权 + 拉起 d_service。 */
    private void requestAdb() {
        if (askedAdb) return;
        askedAdb = true;
        try { ClusterExec.connect(this); } catch (Throwable t) {
            ClusterDebug.e("CLUSTERLAB", "adb connect failed: " + t);
        }
        new Thread(new Runnable() {
            @Override public void run() {
                for (int i = 0; i < 40 && !ClusterExec.ready(); i++) {
                    try { Thread.sleep(500); } catch (Throwable ignored) {}
                }
                ClusterDebug.e("CLUSTERLAB", "adb " + ClusterExec.status());
                if (!ClusterExec.ready()) return;
                try { YBPrivilege.applyOnce(CardActivity.this); } catch (Throwable ignored) {}
            }
        }, "adb-boot").start();
    }

    private static CardActivity current;

    /** 1.4.164：设置页改油耗偏移后直接刷新卡片，不再等 700ms 的重绘节拍。 */
    private CardView cardView;

    /**
     * 卡片窗口是否真实存在（同进程判据）。
     *
     * 合并前只能靠 dumpsys window windows 跨进程查窗口，那条路每次要一条 adblib 连接；
     * 而 NavProbe 每约 1 秒截一次屏、抢同一把 execLock，于是首页经常拿到 null 而显示
     * 「卡片：未运行」（真车 1.2.26 实测）。合并后卡片与本界面同进程，View 附着到窗口
     * 就是窗口存在的直接证据——窗口被回收时系统一定会调 onDetachedFromWindow。
     */
    public static volatile boolean windowAlive;
    /**
     * 1.4.139：窗口**真正存在**的判据（View 附着/销毁），不随前后台变化。
     * 「卡片关掉又重开」的根因就是拿 onPause 当死亡：高德 MeterActivity 顶到 display 1 前台时
     * 我们必收 onPause，旧代码在那里把 windowAlive 置 false → 同进程 count() 返回 0 →
     * ClusterCardKeeper 判死 → am start -f CLEAR_TASK 重建（实车 01:53:03.632 HAS_DRAWN →
     * 01:53:03.687「卡片不在（tick），重拉」只隔 55 ms）。
     */
    public static volatile boolean windowAttached;
    /**
     * 1.4.144：窗口是否真的可见（View 的 window visibility == VISIBLE）。
     * 切仪表模式时系统会把卡片窗口设成 GONE，但 View 仍 attach、onDetached 不触发；
     * 只看 windowAttached 会把「窗口还在、画面没了」误判成活着，自愈永远不触发。
     */
    public static volatile boolean windowVisible;
    /** 本进程是否见过卡片。:guard 进程永远为 false，那边只能用心跳文件判活。 */
    public static volatile boolean windowSeen;

    /**
     * 1.4.142：用户主动停止了卡片（助理点「停止卡片」、本地抢跑落到 0 号屏自退）。
     * 只有它为 false 时，窗口脱离才触发自愈重拉——否则「点停止」会被自己拉回来。
     */
    public static volatile boolean stopping;

    /** 自愈去抖：窗口脱离到重拉之间等这么久，让配置变化/Activity 重建的中间态先自己恢复。 */
    private static final long SELF_HEAL_DELAY_MS = 800L;
    /** 1.4.144：GONE 事件可能连续来，3 秒内只排一次 am start。 */
    private static long lastSelfHealAt = 0L;
    /** 1.4.165：亮屏后窗口重新 attach 的稳定期，避免把还在恢复的窗口当成 GONE 重建。 */
    private static final long WAKE_HEAL_GRACE_MS = 5_000L;
    private static volatile long lastResumeAt = 0L;

    // 试过改用 SYSTEM_ALERT_WINDOW 悬浮窗直接压住导航，这条路在这台车机上不通：
    // 仪表屏是 com.xdja.containerservice 的私有虚拟屏，普通 App 的 DisplayManager.getDisplays()
    // 只返回 1 个（默认屏），getDisplay(1) 返回 null，拿不到 display 1 的 Context 就 addView 不了。
    // 实测日志：探针 actDisplay=0 dmCount=1。所以只能继续用 Activity + adb 换栈抬升。

    @Override protected void onResume() {
        super.onResume();
        if (!FeatureGate.card()) {
            stopping = true;
            // 外部 am start 在“全关”状态下也可能把本 Activity 叫起来；
            // 这里同步关掉导航/媒体，并停仍可能残留的车辆采样线程。
            applyFeatureState(this);
            com.byd.ls.shell.FidDirect.stop();
            com.byd.ls.shell.BydDirect.unregisterStatisticListener();
            com.byd.ls.shell.BydDirect.unregisterAdasListener();
            finish();
            return;
        }
        // 1.5.3beta2：音乐关/全屏优化开时，导航识别与 200ms 截屏必须完全停。
        applyFeatureState(this);
        // 1.5.0-beta2：全屏导航下 MCU 会被任意重绘打回 17，周期盲补 16 兜住。
        if (FeatureGate.full()) com.byd.ls.cluster.ClusterProjection.startKeepFull(this);
        else com.byd.ls.cluster.ClusterProjection.stopKeepFull();
        current = this;
        windowAlive = true;
        windowSeen = true;
        // 1.4.165：亮屏恢复时 Activity 已经 resumed，但系统不一定再补 VISIBLE 回调；
        // 旧实现这里只写 windowAlive，windowVisible 仍停留在休眠时的 false，
        // 会被 ClusterCardKeeper 判死并 CLEAR_TASK 重建。resume 即视为可见。
        windowVisible = true;
        lastResumeAt = SystemClock.elapsedRealtime();
        Card.beat();
    }
    @Override protected void onPause() {
        // 1.4.139：onPause 只代表「不在前台」，不代表窗口没了。
        // 置 windowAlive=false 仅用于让 tick 降频；判活一律看 windowAttached。
        windowAlive = false;
        super.onPause();
    }
    @Override protected void onDestroy() {
        NavState.setDemand(false);
        NavState.onChange = null;
        VehicleData.setAdasInvalidator(null);
        if (current == this) current = null;
        windowAttached = false;
        windowVisible = false;
        windowAlive = false;
        super.onDestroy();
    }

    /** 1.4.164：设置页改动油耗偏移后立即重绘卡片（同进程直调，不走广播/SP 轮询）。 */
    public static void refreshNow() {
        CardActivity a = current;
        if (a == null || a.cardView == null) return;
        a.cardView.refreshConfigNow();
    }

    /** 同进程卡片窗口是否真的存在。 */
    public static boolean hasWindow() {
        CardActivity a = current;
        return a != null && windowAttached && windowVisible;
    }

    /**
     * 1.5.3beta2：开关变化后同步导航识别/通知监听的真实启停。
     * 只做状态切换，不创建卡片窗口。
     */
    public static void applyFeatureState(Context c) {
        boolean card = FeatureGate.card();
        boolean nav = card && FeatureGate.nav();
        NavState.setDemand(nav);
        MediaListener.setFeatureEnabled(card && FeatureGate.music());
    }

    /** 助理点「停止卡片」时用：只关界面，不做 force-stop（force-stop 会让我们下次开机收不到 BOOT_COMPLETED）。 */
    public static void shutdown() {
        stopping = true;
        CardActivity a = current;
        if (a == null) return;
        try { a.finish(); } catch (Throwable ignored) {}
    }

    /**
     * 1.4.142：卡片窗口丢了，主进程自己 1.5 秒后拉回来。
     *
     * 为什么不用 :guard 的巡检：仪表从「其他信息」切回全屏导航时，卡片窗口先被销毁，
     * :guard 要等心跳过期（25s）+ 下一轮巡检（旧实现 20s）+ 两次复核（11s），
     * 现场就是「已经回到导航了，卡片一两分钟才回来」。主进程在 onDetachedFromWindow
     * 那一刻就知道窗口真没了，是最早、最准的时机。
     *
     * 三道闸门：用户主动停止（stopping）、期间窗口又自己 attach 上了、shell 通道未就绪
     * （Card.start 自带 12s 超时，失败也只记日志，不会无限重排）。
     */
    private static void scheduleSelfHeal() {
        if (stopping) return;
        if (!FeatureGate.card()) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastResumeAt < WAKE_HEAL_GRACE_MS) {
            LsLog.INSTANCE.i("CardHeal", "亮屏稳定期内，跳过自愈（attached=" + windowAttached
                    + " visible=" + windowVisible + "）");
            return;
        }
        // 休眠时的 GONE/Detach 也会排自愈；如果 0.8s 内又被亮屏唤醒，旧实现会在
        // 卡片已经回来的情况下执行一次 Card.start。熄屏时不再排这条延迟任务。
        CardActivity a = current;
        if (a != null) {
            android.os.PowerManager pm = (android.os.PowerManager)
                    a.getSystemService(android.content.Context.POWER_SERVICE);
            if (pm != null && !pm.isInteractive()) {
                LsLog.INSTANCE.i("CardHeal", "熄屏，跳过自愈排程");
                return;
            }
        }
        if (now - lastSelfHealAt < 3_000L) return;
        lastSelfHealAt = now;
        LsLog.INSTANCE.i("CardHeal", "窗口不可见，0.8s 后自愈（attached=" + windowAttached
                + " visible=" + windowVisible + "）");
        try {
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() {
                    if (stopping || windowVisible) {
                        LsLog.INSTANCE.i("CardHeal", "自愈跳过 stopping=" + stopping + " visible=" + windowVisible);
                        return;
                    }
                    if (!FeatureGate.card()) {
                        LsLog.INSTANCE.i("CardHeal", "功能全关，跳过自愈");
                        return;
                    }
                    CardActivity a = current;
                    // 熄屏销毁时 current 已置空，不能因此跳过熄屏判定；退回 app 上下文取 PowerManager
                    android.content.Context pc = a != null ? a : ClusterExec.ctx();
                    if (pc != null) {
                        android.os.PowerManager pm = (android.os.PowerManager)
                                pc.getSystemService(android.content.Context.POWER_SERVICE);
                        if (pm != null && !pm.isInteractive()) {
                            LsLog.INSTANCE.i("CardHeal", "熄屏，跳过自愈");
                            return;
                        }
                    }
                    Thread t = new Thread(new Runnable() {
                        @Override public void run() {
                            try { LsLog.INSTANCE.i("CardHeal", "自愈拉起: " + Card.start()); }
                            catch (Throwable e) { LsLog.INSTANCE.w("CardHeal", "自愈异常: " + e); }
                        }
                    }, "card-self-heal");
                    t.setDaemon(true);
                    t.start();
                }
            }, SELF_HEAL_DELAY_MS);
        } catch (Throwable t) {
            LsLog.INSTANCE.w("CardHeal", "自愈排程异常: " + t);
        }
    }

    // getDisplay() 是 API 30 的方法，本工程 minSdk=29 会触发 lint NewApi。
    // 仪表原版用 android-34 直编、无 lint，行为以此为准；这里只压 lint，不改调用方式。
    @android.annotation.SuppressLint("NewApi")
    @Override
    protected void onCreate(Bundle b) {
        stopping = false;
        // 1.4.77：卡片是常驻窗口，不要转场动画（否则每次重拉/重绘都会"右向左滑入"）
        try { getWindow().setWindowAnimations(0); } catch (Throwable ignored) {}
        // 1.4.142：撤掉「卡片重建就补发 16 档」。用户明确要稳定，不再折腾档位：
        // 这条会在用户于仪表上手动切到「其他信息」时把档位强行打回全屏导航，正是不稳定源。
        // 档位补发只保留两处：开机 boot-assist 与「开始导航」（ClusterProjection.requestOnNav）。

        super.onCreate(b);
        // 本地直拉只是「开机那一刻 adb 还没授权」的抢跑手段：
        // 万一系统没允许跨屏启动、界面落到了 0 号屏，立刻自己退出，别污染主屏。
        if (getIntent() != null && getIntent().getBooleanExtra("local_launch", false)) {
            android.view.Display d = getDisplay();
            int dId = d == null ? -1 : d.getDisplayId();
            if (dId != 1) {
                ClusterDebug.e("CLUSTERLAB-BOOT", "local_launch 落到 display " + dId + "，退出");
                stopping = true;   // 1.4.142：这不是「卡片死了」，别让自愈把它拉回来
                finish();
                return;
            }
            ClusterDebug.e("CLUSTERLAB-BOOT", "local_launch 命中 display 1");
        }
        // 1.5.3beta2：所有仪表功能都关时，不再创建窗口，也不拉起任何采样线程。
        if (!FeatureGate.card()) {
            ClusterDebug.e("CLUSTERLAB", "没有卡片功能，跳过窗口创建");
            stopping = true;
            applyFeatureState(this);
            com.byd.ls.shell.FidDirect.stop();
            com.byd.ls.shell.BydDirect.unregisterStatisticListener();
            com.byd.ls.shell.BydDirect.unregisterAdasListener();
            finish();
            return;
        }
        requestAdb();
        applyFeatureState(this);
        AlarmKeeper.schedule(this);
        // 保活并入灵手的 :guard（每 60 秒巡检卡片可见性），不再单起 :keep 进程
        // 冷启动时通知监听常常没绑上（force-stop 解绑后系统不会自动恢复）。
        // 以前只等 2.5s 试一次；开机进程/ADB 还没稳定时会直接跳过，之后靠 10 分钟巡检太晚。
        // 现在在卡片启动后的前 ~2 分钟持续检查，ADB 通道一就绪就 disallow → allow 重绑。
        if (FeatureGate.music()) {
            new Thread(new Runnable() {
                @Override public void run() {
                    for (int i = 0; i < 12; i++) {
                        try { Thread.sleep(i == 0 ? 2500L : 8000L); } catch (Throwable ignored) {}
                        if (!FeatureGate.music()) return;
                        if (MediaListener.connected) {
                            ClusterDebug.e("CLUSTERLAB-MEDIA", "rebind already connected");
                            return;
                        }
                        if (!ClusterExec.ready()) continue;
                        ClusterDebug.e("CLUSTERLAB-MEDIA", "rebind attempt " + (i + 1));
                        ClusterExec.exec("cmd notification disallow_listener com.byd.ls/com.byd.ls.cluster.data.MediaListener", 6000);
                        try { Thread.sleep(1200L); } catch (Throwable ignored) {}
                        ClusterExec.exec("cmd notification allow_listener com.byd.ls/com.byd.ls.cluster.data.MediaListener", 6000);
                        try { Thread.sleep(2500L); } catch (Throwable ignored) {}
                        if (MediaListener.connected) {
                            ClusterDebug.e("CLUSTERLAB-MEDIA", "rebind success attempt " + (i + 1));
                            return;
                        }
                    }
                    ClusterDebug.e("CLUSTERLAB-MEDIA", "rebind gave up after 12 attempts");
                }
            }).start();
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        // 卡片只是"信息层"：不接触摸，点按全部穿透给下面的全屏导航
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL);
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
        getWindow().setDimAmount(0f);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.alpha = 1.0f;
        lp.format = android.graphics.PixelFormat.TRANSLUCENT;
        getWindow().setAttributes(lp);
        cardView = new CardView(this);
        VehicleData.setAdasInvalidator(() -> {
            CardView v = cardView;
            if (v != null) v.post(new Runnable() {
                @Override public void run() { v.invalidateData(); }
            });
        });
        setContentView(cardView);

    }

    static class CardView extends View {
        static final int SL = 120, ST = 165, SR = 1800, SB = 555;
        static final long LYRIC_LEAD_MS = 80L;
        private static long lastLoggedLd = -1;

        static final int FG_DIM2 = 0xFF6C7C94;

        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final android.text.TextPaint txt = new android.text.TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bmp = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        /** 1.4.178：静态层用 SRC 覆盖脏区，透明区域才能真正清掉旧歌词；默认 SRC_OVER 会留下残影。 */
        private final Paint staticSrc = new Paint(Paint.ANTI_ALIAS_FLAG);
        {
            staticSrc.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC));
        }
        private final RectF r = new RectF();
        private final Typeface thin = Typeface.create("sans-serif-thin", Typeface.NORMAL);
        private final Typeface tfRegular = Typeface.create("sans-serif", Typeface.NORMAL);
        private final Typeface tfLight = Typeface.create("sans-serif-light", Typeface.NORMAL);
        private final Typeface tfMed = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        private final Typeface tfBold = Typeface.create("sans-serif-black", Typeface.NORMAL);

        private final Typeface light = tfLight;
        private final Typeface med = tfMed;
        private final Typeface bold = tfBold;

        /** 按元素设置取字重：0=细 1=基本 2=加粗 3=超粗 */
        /**
         * 中文字体系统里只有 NotoSansCJK-Regular 一个字重，
         * sans-serif-thin/medium 落到汉字上全部回退成同一个字形。
         * 所以：细 = light 字体族、基本 = regular、加粗/超粗 = 伪粗（fakeBoldText 才真正对中文生效）。
         */
        private Typeface tfFor(String el) {
            int w = ClusterStyle.weight(el);
            if (w == 0) return tfLight;      // 细：light 字体族
            if (w >= 2) return tfRegular;    // 加粗/超粗：基础字形 + fakeBold
            return tfRegular;                // 基本
        }

        /** 该字重是否需要伪粗（中文只有靠 fakeBoldText 才能变粗）。 */
        private boolean fakeBoldFor(String el) {
            return ClusterStyle.weight(el) >= 2;
        }

        /** 超粗的额外加粗半径（像素）：用多次偏移描字模拟，0 表示不加。 */
        private float extraBoldFor(String el) {
            int w = ClusterStyle.weight(el);
            if (w >= 3) {
                ClusterDebug.e("CLUSTERLAB-W", "extraBold " + el + " w=" + w);
                return 1.2f;
            }
            return 0f;
        }

        private boolean nightMode = true;
        private long themeStamp = 0L;

        private boolean resolveNight() {
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - themeStamp < 1500) return nightMode;
            themeStamp = now;
            try {
                java.io.File f = new java.io.File("/sdcard/clusterlab_theme.txt");
                if (f.exists()) {
                    java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader(f));
                    String line = br.readLine();
                    br.close();
                    if (line != null) {
                        String v = line.trim().toLowerCase();
                        if (v.equals("light")) { nightMode = false; return nightMode; }
                        if (v.equals("night") || v.equals("dark")) { nightMode = true; return nightMode; }
                    }
                }
            } catch (Throwable ignored) {}
            try {
                // 以系统 Configuration 为准：ui_night_mode 可能是 2（自动），
                // 但 framework 的 uiMode 一定反映真实深浅色（本车实测 cmd uimode night = yes）。
                boolean n = (getContext().getResources().getConfiguration().uiMode
                        & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                        == android.content.res.Configuration.UI_MODE_NIGHT_YES;
                int mode = android.provider.Settings.Secure.getInt(
                        getContext().getContentResolver(), "ui_night_mode", 0);
                if (n != nightMode) {
                    ClusterDebug.e("CLUSTERLAB-THEME",
                            "uiMode=" + (n ? "night" : "notnight") + " ui_night_mode=" + mode + " -> night=" + n);
                }
                nightMode = n;
                return nightMode;
            } catch (Throwable ignored) {}
            return nightMode;
        }

        /** 元素最终颜色 = 配置色 + 该元素透明度。 */
        private int el(String el) {
            return ClusterStyle.withAlpha(ClusterStyle.color(el, nightMode), ClusterStyle.alpha(el));
        }

        /** 样式版本 + 模式进缓存 key：改任一元素或切主题都重画静态层。 */
        private String colorKey() {
            return (nightMode ? "N" : "L") + "v" + ClusterStyle.version
                    + ":" + el("cap") + "," + el("num") + "," + el("unit");
        }

        private int withAlpha(int c, int a) { return (c & 0x00FFFFFF) | ((a & 0xFF) << 24); }

        /* ---------- 音乐两种形态 ---------- */
        private boolean bigMusic() {
            // 1.5.0-beta1：全屏导航优化开启时，左边整块让给地图，音乐窗恒为大窗，不再跟随导航切换。
            if (com.byd.ls.config.GesturePrefs.INSTANCE.getProjectionFullOnBoot()) return true;
            return !NavState.isNavigating();
        }
        private float artSize() { return bigMusic() ? 116f : 64f; }
        // 大窗封面：156（v2 由上版 146 右移 10px），小窗不动
        // 1.4.59：音乐整体像素级微调（界面按钮每次 ±2px）
        // 1.4.72：大窗/小窗位置**互相独立**
        private float mOffX() { 
            com.byd.ls.config.GesturePrefs gp = com.byd.ls.config.GesturePrefs.INSTANCE;
            return bigMusic() ? gp.getMusicDx() : gp.getMusicSmallDx();
        }
        private float mOffY() {
            com.byd.ls.config.GesturePrefs gp = com.byd.ls.config.GesturePrefs.INSTANCE;
            return bigMusic() ? gp.getMusicDy() : gp.getMusicSmallDy();
        }
        private boolean musicOn() { return com.byd.ls.config.GesturePrefs.INSTANCE.getShowMusic(); }
        private float artX() { return (bigMusic() ? 124f : 180f) + mOffX(); }
        /**
         * 导航模式音乐小窗固定位置：
         * 只保留大导航卡片这一档（实测 402），不再随导航卡片大小切换。
         */
        private static final float SMALL_Y_BIG_CARD = 402f;   // 1.4.164 记录当前小窗视觉位置（原偏移 0/4）

        /** 大窗歌词块：固定 6 行；封面以这个块的 6 行高度垂直居中。 */
        private static final int BIG_LYRIC_ROWS = 6;
        private static final float BIG_LYRIC_TOP = 170f;
        /** 1.4.166：歌词文字整体下移，封面仍按 BIG_LYRIC_TOP 居中，保持不动。 */
        private static final float BIG_LYRIC_TEXT_DY = 40f;
        /** 大窗歌词块左边界（封面右缘 272，留 24px 呼吸位）。 */
        private static final float BIG_LYRIC_X = 264f;
        /** 大窗歌词块的文字宽度。 */
        private static final float LYRIC_MAX_W = 316f;
        private float artY() {
            if (bigMusic()) {
                // 封面对齐歌词块中间：歌词块高 = 6 行，封面在其中垂直居中
                float blockH = lineH() * BIG_LYRIC_ROWS;
                return BIG_LYRIC_TOP + mOffY() + (blockH - artSize()) / 2f;
            }
            // 导航模式固定用大导航卡片的小窗位置，不再识别/切换大小导航卡片
            return SMALL_Y_BIG_CARD + mOffY();
        }
        // 歌词横向：封面右侧（不盖住封面）
        private float lyricX() { return (bigMusic() ? BIG_LYRIC_X : (artX() + artSize() + 8f)) + mOffX(); }

        // 行距：大窗宽松(+18)，小窗收紧(+12)
        private float lineH() {
            float extra = bigMusic() ? 18f : 12f;
            return Math.max(22f, ClusterStyle.size("lcur") + extra);
        }

        // 纵向：让"最上面那一行"的文字顶边与封面顶边平齐。
        // baseY 是当前行(k=0)的基线；上面还有 aboveLines 行，
        // 所以第一行的基线 = baseY - aboveLines*lineH，它的顶边 = 基线 - 字号。
        // 令 顶边 == artY：baseY = artY + 字号 + aboveLines*lineH
        // 大窗上面留 2 行（第 1 行播放时淡出）；小窗不留，当前行直接从封面顶边开始
        // 上方只留一行（已唱过、正在淡出的那一行）；小窗不留
        // 大窗上面留 1 行（已唱过的、正在滚出的）；小窗不留
        /** 当前歌词索引的快照（绘制时更新）。 */
        private int drawIdx = 0;

        /**
         * 上方预留几行（决定"当前行显示在第几行"）。
         * 大窗：歌词刚出现时当前行在第 1 行，往下走到第 3 行（上方 2 行）后固定并开始滚动；
         * 小窗：一直不留，当前行就在第 1 行。
         */
        private int aboveLines() {
            if (!bigMusic()) return 0;
            if (drawIdx <= 0) return 0;
            return drawIdx >= 2 ? 2 : drawIdx;
        }

        /** 上方实际能显示几行（歌曲开头时可能不足 aboveLines）。 */
        private int availAbove(int idx, int size) {
            int n = 0;
            for (int k = -aboveLines(); k <= -1; k++) {
                if (idx + k >= 0 && idx + k < size) n++;
            }
            return n;
        }

        /**
         * 两种形态布局规则不同：
         *   大窗：上面留一行给"已唱过的歌词"，当前行在封面顶部下方一行
         *   小窗：不留上方的行，当前行首行直接与封面顶部平齐
         */
        private float lyricBaseY(int aboveNow) {
            if (bigMusic()) {
                // 第一行(k=-aboveLines)顶边 = BIG_LYRIC_TOP + 40，
                // 当前行(0) 的基线 = 顶边 + aboveLines*lineH + 字号
                return BIG_LYRIC_TOP + mOffY() + BIG_LYRIC_TEXT_DY
                        + aboveLines() * lineH() + ClusterStyle.size("lcur");
            }
            // 小窗：当前行直接从封面顶部开始（-1 让视觉更居中，再往上会贴到卡片）
            return artY() + ClusterStyle.size("lcur") - 1f;
        }

        /* 油耗：一行居中，放在顶栏（P 档/车速/时间）下面 */
        private static final float FUEL_LINE_Y = 176f;   // 1.4.163 基准（含旧 -12px 调整）
        private static final float FUEL_LINE_CX = 960f;  // 屏幕水平中心

        private Bitmap staticCache;
        private final Rect clipRect = new Rect();
        private String cacheKey = "";
        private long lastKeyAt = 0L;
        /** 歌词是否处于动画中（滚动/淡入），供 tick 决定帧率。 */
        private volatile boolean lyricAnim = false;
        /** 1.4.178：旧版动画在每个 onDraw 都会推进歌词状态；不再用 lyricDirty 门控。 */
        private boolean lyricLogged = false;
        private long lyricLogAt = 0L;

        /* 歌词排版缓存：每帧都新建 StaticLayout 会拖慢绘制，按"文本+宽度+字号"缓存 */
        /* 每行歌词的 StaticLayout 缓存：4 个槽位。原来每帧建 4 个，换行时更密集，
           这是歌词动画卡的根因。key = 文本 + 宽度 + 字号档位。 */
        private final String[] slText = new String[12];
        private final String[] slEl = new String[12];
        private final int[] slWidth = new int[12];
        private final float[] slSize = new float[12];
        private int slVersion = -1;
        private final android.text.StaticLayout[] slCache = new android.text.StaticLayout[12];
        /* 歌词绘制临时数组：每帧复用，避免 30fps 下持续分配触发 GC（原每帧 6 个数组） */
        private final float[] lyY = new float[16];
        private final float[] lySz = new float[16];
        private final String[] lyEl = new String[16];
        private final int[] lyCol = new int[16];
        private final android.text.StaticLayout[] lyLay = new android.text.StaticLayout[16];
        private final boolean[] lyHas = new boolean[16];


        /**
         * 绘制节拍。
         * 唱片旋转、歌词滚动需要 60fps；其余时间没有必要一直满帧重绘
         * （车机 CPU 弱，每帧还要重算 ensureStatic 的缓存 key）。
         */
        private long beatAt = 0L;
        /** 媒体元数据版本：换歌/封面/播放态变化时整卡重绘一次，保证歌词带一定重新加载。 */
        private int lastMediaRev = -1;
        /** 已拿到的歌词行数；从 0 变成 >0 时补刷一次歌词带。 */
        private int lastLyricLines = 0;
        /** 歌词为空时的重试节拍，避免只转唱片时永远不进 drawLyrics。 */
        private long lyricKickAt = 0L;
        /** 1.5.7：VehicleData 显示版本；静止态只有版本变化才重绘。 */
        private long lastVehicleRev = VehicleData.revision();
        /** 熄屏/窗口不可见期间挂起绘制，恢复可见时强制丢一次静态层缓存。 */
        private boolean wasHidden = true;
        private PowerManager pmCached;
        private long screenCheckAt = 0L;
        private boolean screenOn = true;

        private void invalidateData() {
            lastVehicleRev = VehicleData.revision();
            lastKeyAt = 0L;
            postInvalidate();
        }

        private boolean isScreenOnCached(long now) {
            if (pmCached == null) return true;
            if (screenCheckAt != 0L && now - screenCheckAt < 500L) return screenOn;
            screenCheckAt = now;
            try { screenOn = pmCached.isInteractive(); } catch (Throwable ignored) { screenOn = true; }
            return screenOn;
        }

        private final Runnable tick = new Runnable() {
            @Override public void run() {
                if (!FeatureGate.card()) {
                    shutdown();
                    return;
                }
                // 10 秒一次心跳：守护进程据此判断界面在，不再去 adb 里查 dumpsys
                long now = SystemClock.elapsedRealtime();
                // 1.4.139：心跳跟「窗口是否存在」走，不跟前台走 —— 被顶到后台也要继续跳，
                // 否则 :guard 侧读心跳 25s 后照样判死重拉。
                if (windowAttached && windowVisible && now - beatAt > 10000L) { beatAt = now; Card.beat(); }
                // 1.5.7：卡片不可见或屏幕关闭时彻底停掉刷新/重绘（只保留心跳和 1s 慢醒），
                // 避免熄火/息屏期间空转；恢复可见后丢一次静态缓存并补一帧。
                if (!windowAttached || !windowVisible || !isScreenOnCached(now)) {
                    wasHidden = true;
                    postDelayed(this, 1000);
                    return;
                }
                if (wasHidden) {
                    wasHidden = false;
                    lastVehicleRev = VehicleData.revision();
                    lastKeyAt = 0L;
                    invalidate();
                }
                // 1.5.7：静态卡片不再重绘后 onDraw 不会刷新 lastUiAt；
                // 可见且亮屏时由 tick 保活，否则 60s 后轮询和 ls-nav 会退出，导航无法再被识别。
                if (FeatureGate.nav()) NavState.keepCardAlive();
                // 没有音乐、也没有歌词动画时，界面是静止的：完全不重绘，1 秒轮一次看状态就够。
                // 以前固定 250ms 重绘一次，白烧了一个核的 4~5%。
                // 歌词滚动刷整条歌词带；只转唱片时只刷唱片那一小块（面积差 6 倍，30fps 也不费）
                boolean music = FeatureGate.music();
                boolean playing = music && MediaListener.playing;

                // B7：开机媒体恢复后 tick 只刷唱片，drawLyrics 永远不跑，歌词也就不加载。
                // 元数据版本一变先整卡重绘；歌词从 0 变成有内容时再补刷歌词带。
                int lyricLines = 0;
                if (music) {
                    int mediaRev = MediaListener.revision;
                    if (mediaRev != lastMediaRev) {
                        lastMediaRev = mediaRev;
                        invalidate();
                    }
                    lyricLines = LyricLoader.lines.size();
                    if (lyricLines != lastLyricLines) {
                        lastLyricLines = lyricLines;
                        if (lyricLines > 0) {
                            invalidate((int) SL - 8, (int) (ST - 10),
                                    (int) (SL + 566), (int) SB);
                        }
                    }
                    // 四源失败/开机网络未就绪时，drawLyrics 收不到下一次整卡重绘；
                    // 这里每 5 秒补一次 load，成功后再靠上面的行数变化刷新歌词带。
                    if (playing && lyricLines == 0
                            && MediaListener.title.length() > 0
                            && now - lyricKickAt > 5000L) {
                        lyricKickAt = now;
                        LyricLoader.load(getContext(), MediaListener.title,
                                MediaListener.artist, MediaListener.duration);
                    }
                } else {
                    lyricAnim = false;
                    lastLyricLines = 0;
                }

                if (playing && lyricAnim) {
                    invalidate((int) SL - 8, (int) (ST - 10), (int) (SL + 566), (int) SB);
                    postDelayed(this, 33);
                } else if (music && playing && !bigMusic() && lyricLines > 0) {
                    // 1.5.4.5：小窗歌词静止时不再每 50ms 空刷整条歌词带。
                    // 只有真正进入滚动/淡入窗口才 invalidate；静止段按下一句时间调度，
                    // 并保留最多 700ms 一次的车辆数据兜底刷新。
                    updateLyricAnim();
                    if (lyricAnim) {
                        invalidate((int) SL - 8, (int) (ST - 10), (int) (SL + 566), (int) SB);
                        postDelayed(this, 33);
                    } else {
                        long next = nextLyricAnimDelay();
                        if (next >= 700L) {
                            if (FeatureGate.vehicle()) VehicleData.refresh(getContext());
                            long rev = VehicleData.revision();
                            if (rev != lastVehicleRev) {
                                lastVehicleRev = rev;
                                lastKeyAt = 0L;
                                invalidate();
                            }
                        }
                        postDelayed(this, next);
                    }
                } else if (music && playing && bigMusic() && discRect.width() > 0f) {
                    invalidate((int) discRect.left, (int) discRect.top,
                            (int) Math.ceil(discRect.right), (int) Math.ceil(discRect.bottom));
                    postDelayed(this, 50);   // 20fps：无歌词动画时唱片足够顺，省主线程
                } else {
                    // 静止（没音乐 / 没动画）也必须周期性取数并重绘：
                    // refresh() 只在 onDraw 里调用，而这里以前只 postDelayed(1000) 不重绘，
                    // 于是「没音乐 = 不重绘 = 永远不取数」，界面就冻在第一次画的 "--" 上
                    // （真机实测 Total frames rendered: 2，油耗/胎压/歌曲全是空白）。
                    // 1.5.7：静止态每秒看一次车辆数据版本；数据真变了才整屏重绘，
                    // 不再每 700ms 无条件 invalidate（1920x720 静态层每帧重建是 CPU 大头）。
                    // refresh() 仍要定时调用，否则速表/胎压/油耗永远不更新。
                    if (FeatureGate.vehicle()) VehicleData.refresh(getContext());
                    long rev = VehicleData.revision();
                    if (rev != lastVehicleRev) {
                        lastVehicleRev = rev;
                        lastKeyAt = 0L;
                        invalidate();
                    }
                    postDelayed(this, 1000);
                }
            }
        };

        CardView(Context c) {
            super(c);
            setBackgroundColor(0x00000000);
            pmCached = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            setLayerType(View.LAYER_TYPE_NONE, null);   // 用局部刷新省 CPU；硬件层会强制整层重绘，反而更贵
            line.setStyle(Paint.Style.STROKE);
            line.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(visibility);
            windowVisible = visibility == VISIBLE;
            LsLog.INSTANCE.i("CardHeal", "窗口可见性=" + visibility + " attached=" + windowAttached);
            // 1.4.144：切仪表模式时系统会把窗口设成 GONE，但 View 仍 attach、onDetached 不触发
            if (!windowVisible) scheduleSelfHeal();
        }
        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            windowAttached = true;
            windowVisible = true;
            windowAlive = true;
            windowSeen = true;
            postDelayed(tick, 16);
        }
        @Override protected void onDetachedFromWindow() {
            windowAttached = false;
            windowVisible = false;
            windowAlive = false;
            removeCallbacks(tick);
            super.onDetachedFromWindow();
            // 1.4.142：窗口在这一刻真的没了（不是被盖住），主进程比 :guard 早十几秒知道
            scheduleSelfHeal();
        }

        private void T(Canvas cv, String s, float x, float y, float size, int color, Typeface tf, Paint.Align al) {
            if (s == null || s.length() == 0) return;
            txt.setTypeface(tf); txt.setTextSize(size); txt.setColor(color); txt.setTextAlign(al);
            cv.drawText(s, x, y, txt);
        }

        /** 设置页按钮点击后强制丢弃节流，下一帧立即按新偏移重建静态层。 */
        private void refreshConfigNow() {
            lastKeyAt = 0L;
            cacheKey = "";
            postInvalidate();
        }

        private void ensureStatic() {
            // 静态层只跟数据有关，而数据最快 400ms 才更新一次；
            // 每帧（60fps）都拼接十几个字符串算 key 纯属浪费 CPU
            long nowKey = System.currentTimeMillis();
            if (staticCache != null && nowKey - lastKeyAt < 150) return;
            lastKeyAt = nowKey;
            // 1.5.4.41：封面位图要单独进 key。播放器常常先发文本、后补图，
            // 这时 artKey 不变；只按 artKey 判缓存会一直停在♪占位（实车 Apple Music 复现）。
            String key = "art:" + MediaListener.artKey
                    + "|bmp:" + (MediaListener.art == null ? 0 : System.identityHashCode(MediaListener.art))
                    + "|" + VehicleData.pressure[0] + "," + VehicleData.pressure[1]
                    + "," + VehicleData.pressure[2] + "," + VehicleData.pressure[3]
                    + "|" + getWidth() + "x" + getHeight()
                    + "|nav:" + (FeatureGate.nav() && NavState.isNavigating())
                    + "|adas:" + Math.round(VehicleData.nSocSave) + "," + Math.round(VehicleData.nSuspension)
                    // 1.5.9：状态行的回收段画在静态层，值变了必须能触发重建
                    + "|rec:" + Math.round(VehicleData.nRecycleFb)
                    + "|" + colorKey()
                    // 只保留静态层真正绘制的内容；油耗数字已在 onDraw 直接绘制
                    + "|el:" + com.byd.ls.config.GesturePrefs.INSTANCE.getShowStatusCard()
                    + "," + com.byd.ls.config.GesturePrefs.INSTANCE.getShowStatus()
                    + "," + com.byd.ls.config.GesturePrefs.INSTANCE.getShowTotal()
                    + "," + com.byd.ls.config.GesturePrefs.INSTANCE.getShowOil()
                    + "," + com.byd.ls.config.GesturePrefs.INSTANCE.getShowElec()
                    + "," + com.byd.ls.config.GesturePrefs.INSTANCE.getShowTyre()
                    + "," + com.byd.ls.config.GesturePrefs.INSTANCE.getShowMusic()
                    + "," + com.byd.ls.config.GesturePrefs.INSTANCE.getTyreDx() + "," + com.byd.ls.config.GesturePrefs.INSTANCE.getTyreDy()
                    + "," + com.byd.ls.config.GesturePrefs.INSTANCE.getMusicDx() + "," + com.byd.ls.config.GesturePrefs.INSTANCE.getMusicDy()
                    + "," + com.byd.ls.config.GesturePrefs.INSTANCE.getAdasDx() + "," + com.byd.ls.config.GesturePrefs.INSTANCE.getAdasDy();
            if (staticCache != null && key.equals(cacheKey)) return;
            cacheKey = key;
            if (staticCache == null || staticCache.getWidth() != Math.max(1, getWidth())
                    || staticCache.getHeight() != Math.max(1, getHeight())) {
                staticCache = Bitmap.createBitmap(Math.max(1, getWidth()), Math.max(1, getHeight()), Bitmap.Config.ARGB_8888);
            }
            Canvas c = new Canvas(staticCache);
            c.drawColor(0x00000000, android.graphics.PorterDuff.Mode.CLEAR);
            drawStatic(c);
            postInvalidate();   // 缓存重建后整屏重绘一次，别只刷局部区
        }

        private boolean lastNav = false;

        {
            NavState.onChange = new Runnable() {
                @Override public void run() {
                    cacheKey = "";
                    discSrc = null;
                    postInvalidate();
                }
            };
        }

        @Override protected void onDraw(Canvas cv) {
            boolean wantNav = FeatureGate.nav();
            boolean nav = wantNav && NavState.isNavigating();
            if (nav != lastNav) {
                lastNav = nav;
                cacheKey = "";          // 强制下一行 ensureStatic() 重建静态层
                discSrc = null;          // 唱片尺寸变了，重建位图
                // 1.4.128：这条只记界面重排，措辞不再和 NavState 的「布局切换」撞车 ——
                // 原来一处切换会在 logcat 里出两条「布局切换」（相隔 ~25ms），量化时被算成两次。
                ClusterDebug.w("CLUSTERLAB-NAV", "界面重排: " + (nav ? "小窗(导航中)" : "大窗(未导航)"));
            }
            if (FeatureGate.vehicle()) VehicleData.refresh(getContext());
            if (FeatureGate.adas()) VehicleData.refreshAdas();
            resolveNight();
            ensureStatic();
            boolean hasClip = cv.getClipBounds(clipRect);
            Rect cb = hasClip ? clipRect : null;
            boolean full = cb == null || (cb.left <= 0 && cb.top <= 0
                    && cb.right >= getWidth() && cb.bottom >= getHeight());
            if (staticCache != null) {
                // 1.4.178：用 SRC 覆盖脏区；staticCache 歌词区透明，
                // 这样上一帧歌词会被真正清掉，不会和新歌词叠在一起。
                if (cb != null && cb.width() < getWidth() - 1) {
                    cv.drawBitmap(staticCache, cb, cb, staticSrc);
                } else {
                    cv.drawBitmap(staticCache, 0, 0, staticSrc);
                }
            }
            // 油耗数字变化最快，单独直接画，避免每次变化都重建/上传整张 1920×720 静态层
            if (FeatureGate.fuel() && (full || cb.intersects(0, (int) (FUEL_LINE_Y - 44f),
                    getWidth(), (int) (FUEL_LINE_Y + 16f)))) {
                drawFuelLine(cv);
            }
            // 唱片单独旋转时只画唱片；歌词排版不再跟着唱片帧白跑
            int dl = (int) discRect.left, dt = (int) discRect.top;
            int dr = (int) Math.ceil(discRect.right), db = (int) Math.ceil(discRect.bottom);
            boolean discDirty = full || (discRect.width() > 0f && cb.intersects(dl, dt, dr, db));
            if (musicOn() && bigMusic() && discDirty) {
                drawDisc(cv);
            }
            // 1.4.180：歌词只在歌词带变脏时排版绘制；唱片帧只更新动画状态，
            // 不再每帧重排 6 行 StaticLayout。lyricAnim 必须每帧更新，否则会像 1.4.177
            // 那样换句后一直停在 false，歌词卡住。
            if (musicOn()) {
                boolean discOnly = cb != null && cb.width() > 0 && cb.height() > 0
                        && cb.left >= (int) discRect.left - 1
                        && cb.top >= (int) discRect.top - 1
                        && cb.right <= (int) Math.ceil(discRect.right) + 1
                        && cb.bottom <= (int) Math.ceil(discRect.bottom) + 1;
                boolean lyricDirty = full || (!discOnly && cb != null && cb.intersects(
                        (int) SL - 8, (int) (ST - 10),
                        (int) SL + 566, (int) SB));
                if (lyricDirty) drawLyrics(cv);
                else updateLyricAnim();
            }
            if (full) drawVersion(cv);
        }

        /** 右上角版本号：出问题时报这个号，一眼知道装的是哪版。 */
        private void drawVersion(Canvas cv) {
            try {
                if (verPaint == null) {
                    verPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
                    verPaint.setColor(0x99FFFFFF);
                    verPaint.setTextSize(20f);
                    verPaint.setTypeface(Typeface.DEFAULT_BOLD);
                    verPaint.setTextAlign(Paint.Align.RIGHT);
                }
                cv.drawText(Ver.TAG, getWidth() - 14, 28, verPaint);
            } catch (Throwable ignored) {}
        }

        private Paint verPaint;

        private void drawStatic(Canvas cv) {

            // 音乐卡片不要背景：保持全透明，直接叠在地图上

            float l1 = SL, r1 = SL + 560;
            float l2 = r1, r2 = r1 + 560;

            /* ---------- music ---------- */
            float ax = artX(), ay = artY(), art = artSize();
            Bitmap cover = MediaListener.art;
            r.set(ax, ay, ax + art, ay + art);
            if (!bigMusic() && musicOn()) {
            if (cover != null) {
                cv.save();
                Path clip = new Path();
                clip.addRoundRect(r, 8f, 8f, Path.Direction.CW);
                cv.clipPath(clip);
                bmp.setAlpha(255);
                cv.drawBitmap(cover, null, r, bmp);
                cv.restore();
            } else {
                fill.setShader(new LinearGradient(ax, ay, ax + art, ay + art, 0xFF3A5A88, 0xFF16223A, Shader.TileMode.CLAMP));
                cv.drawRoundRect(r, 8f, 8f, fill);
                fill.setShader(null);
                T(cv, "\u266a", ax + art / 2f, ay + art * 0.70f, 52f, 0x555C7FA8, light, Paint.Align.CENTER);
            }
            line.setColor(0x337FB4FF); line.setStrokeWidth(1.2f);
            cv.drawRoundRect(r, 8f, 8f, line);
            }

            // 曲名 / 歌手：大窗小窗都不显示（用户要求），只保留封面 + 歌词

            // 油耗行由 onDraw 直接绘制，静态层不再包含油耗数字

            // ---- tyre 2x2, value over unit, hugging the ADAS car ----
            // 1.4.59：胎压块可开关 + 四向微调（每次 ±2px）
            if (com.byd.ls.config.GesturePrefs.INSTANCE.getShowTyre()) {
                float tdx = com.byd.ls.config.GesturePrefs.INSTANCE.getTyreDx();
                float tdy = com.byd.ls.config.GesturePrefs.INSTANCE.getTyreDy();
                float ty0 = ST + 274 + tdy, ty1 = ST + 350 + tdy;
                float tx0 = 1409f + tdx, tx1 = 1664f + tdx;
                drawTyre2(cv, tx0 + 18f, ty0, live(com.byd.ls.cluster.data.VehicleData.nTyreLF), Paint.Align.RIGHT);
                drawTyre2(cv, tx1 - 18f, ty0, live(com.byd.ls.cluster.data.VehicleData.nTyreRF), Paint.Align.LEFT);
                drawTyre2(cv, tx0, ty1, live(com.byd.ls.cluster.data.VehicleData.nTyreLB), Paint.Align.RIGHT);  // 1.4.73 左下=左后
                drawTyre2(cv, tx1, ty1, live(com.byd.ls.cluster.data.VehicleData.nTyreRB), Paint.Align.LEFT);  // 1.4.73 右下=右后
            }

            // ADAS 卡片顶部：保电状态 + 云辇 C 模式；常驻，导航全屏也不隐藏
            drawAdasStatus(cv);
        }

        /**
         * 1.5.9：状态水平居中 ADAS 卡片，位于卡片上沿之外；四向微调保持。
         * 数据：1009:1186988086 保电开关、1023:938475528 云辇 C、1023:873463842 回收强度；
         * 任一读不到时自动省略，其余继续显示。
         */
        private void drawAdasStatus(Canvas cv) {
            if (!FeatureGate.adas()) return;
            String text = adasStatusLine();
            if (text.isEmpty()) return;
            float size = ClusterStyle.size("adas");
            // 1.4.163：基础锚点已含用户当前位置；偏移 0 即当前位置；字号默认 28
            styleText(cv, text, (SL + SR) / 2f + 576f + com.byd.ls.config.GesturePrefs.INSTANCE.getAdasDx(),
                    ST - 12f + 116f + com.byd.ls.config.GesturePrefs.INSTANCE.getAdasDy(), size, el("adas"),
                    Paint.Align.CENTER, tfFor("adas"), "adas");
        }

        /** 状态行（保电 / 云辇 / 回收）文案集中一处，避免绘制与开关两处分叉。 */
        private String adasStatusLine() {
            String a = VehicleData.socSaveLabel();
            String b = VehicleData.suspensionLabel();
            String c = VehicleData.recycleLabel();
            StringBuilder sb = new StringBuilder();
            for (String s : new String[]{a, b, c}) {
                if (s == null || s.isEmpty()) continue;
                if (sb.length() > 0) sb.append("  |  ");
                sb.append(s);
            }
            return sb.toString();
        }

        /**
         * 油耗一行：本次电耗 15.0 kW·h/100km，本次油耗 0.0 L/100km，综合油耗 4.3 L/100km
         * 三项与仪表「最近50公里平均能耗」同源：getLastElecConPHMValue / getLastFuelConPHMValue / getLast50KmEqualFuelConValue
         * 标签用 cap 样式、数值用 num、单位用 unit，整行按实测宽度水平居中。
         */
        // 1.4.175：这行在动画帧里会反复重画；固定数组 + 按原始数值缓存格式化结果，
        // 避免每帧 new 4 个 ArrayList / 4 个 toArray，也不改变任何显示口径。
        private final String[] fuelLab = new String[3];
        private final String[] fuelVal = new String[3];
        private final String[] fuelUnit = new String[3];
        private final String[] fuelSign = new String[3];
        private boolean fuelCacheValid = false;
        private boolean fcOilOn, fcElecOn, fcTotalOn;
        private double fcOilV, fcElecV, fcTotalV;
        private String fcOilStr, fcElecStr, fcTotalStr;

        private static boolean sameNum(double a, double b) {
            return (Double.isNaN(a) && Double.isNaN(b)) || a == b;
        }

        private void drawFuelLine(Canvas cv) {
            if (!FeatureGate.fuel()) return;
            // 1.4.59：三项各自独立开关（用户自己选显示哪几条），全部车机直读值
            com.byd.ls.config.GesturePrefs p = com.byd.ls.config.GesturePrefs.INSTANCE;
            boolean showOil = p.getShowOil();
            boolean showElec = p.getShowElec();
            boolean showTotal = p.getShowTotal();
            double oilV = VehicleData.fuelLastRate();
            double elecV = VehicleData.elecLastRate();
            double totalV = VehicleData.totalPHM;

            if (!fuelCacheValid || showOil != fcOilOn || showElec != fcElecOn || showTotal != fcTotalOn
                    || !sameNum(oilV, fcOilV) || !sameNum(elecV, fcElecV) || !sameNum(totalV, fcTotalV)) {
                fcOilOn = showOil; fcElecOn = showElec; fcTotalOn = showTotal;
                fcOilV = oilV; fcElecV = elecV; fcTotalV = totalV;
                fcOilStr = fmtRate(oilV);
                fcElecStr = fmtRate(elecV);
                fcTotalStr = fmt(totalV);
                fuelCacheValid = true;
            }

            int n = 0;
            // 1.4.152：三项全部按仪表「最近50公里平均能耗」口径，单位按用户要求缩短
            //   本次油耗 = getLastFuelConPHMValue（纯油 L/100km，显示单位 L；纯电时 0.0）
            //   本次电耗 = getLastElecConPHMValue（电耗 kW·h/100km，显示单位 kW·h）
            //   综合油耗 = getLast50KmEqualFuelConValue（油+电折算 L/100km）
            // 关掉哪一项，就自动少一段，分隔符只在段与段之间出现。
            if (showOil) { fuelLab[n] = "本次油耗:"; fuelVal[n] = fcOilStr; fuelUnit[n] = "L"; n++; }
            if (showElec) { fuelLab[n] = "本次电耗:"; fuelVal[n] = fcElecStr; fuelUnit[n] = "kW·h"; n++; }
            if (showTotal) { fuelLab[n] = "综合油耗:"; fuelVal[n] = fcTotalStr; fuelUnit[n] = "L/100km"; n++; }
            if (n == 0) return;          // 三项全关 → 整行不画
            for (int i = 0; i < n; i++) fuelSign[i] = (i + 1 < n) ? " | " : "";
            float fuelY = FUEL_LINE_Y + p.getFuelDy();
            // 全部按面板设置直出：标题/数值/单位 三个元素的字号、颜色、透明度、描边各管各的
            float lSize = ClusterStyle.size("cap");
            float vSize = ClusterStyle.size("num");
            float uSize = ClusterStyle.size("unit");
            float sSize = uSize;                       // 分隔符跟单位同一套字号/颜色/描边

            // 间距：标签后留一点空格；数值与单位紧贴，分隔符自带两侧空格
            float gapL = 6f, gapU = 0f;
            float total = 0f;
            for (int i = 0; i < n; i++) {
                txt.setTypeface(med);  txt.setTextSize(lSize); total += txt.measureText(fuelLab[i]);
                txt.setTypeface(bold); txt.setTextSize(vSize); total += txt.measureText(fuelVal[i]);
                txt.setTypeface(med);  txt.setTextSize(uSize); total += txt.measureText(fuelUnit[i]);
                txt.setTypeface(tfFor("unit")); txt.setTextSize(sSize);
                total += Math.max(txt.measureText(fuelSign[i]), sSize * 0.45f);
                total += gapL + gapU;
            }
            float x = FUEL_LINE_CX - total / 2f;
            for (int i = 0; i < n; i++) {
                styleText(cv, fuelLab[i], x, fuelY, lSize, el("cap"), Paint.Align.LEFT, tfFor("cap"), "cap");
                txt.setTypeface(med); txt.setTextSize(lSize); x += txt.measureText(fuelLab[i]) + gapL;
                styleText(cv, fuelVal[i], x, fuelY, vSize, el("num"), Paint.Align.LEFT, tfFor("num"), "num");
                txt.setTypeface(bold); txt.setTextSize(vSize); x += txt.measureText(fuelVal[i]) + gapU;
                styleText(cv, fuelUnit[i], x, fuelY, uSize, el("unit"), Paint.Align.LEFT, tfFor("unit"), "unit");
                txt.setTypeface(med); txt.setTextSize(uSize); x += txt.measureText(fuelUnit[i]);
                // 分隔符 | 跟「单位」共用样式；上移半个字号差，视觉与数字上下居中
                styleText(cv, fuelSign[i], x, fuelY - (vSize - sSize) * 0.5f,
                        sSize, el("unit"), Paint.Align.LEFT, tfFor("unit"), "unit");
                txt.setTypeface(tfFor("unit")); txt.setTextSize(sSize);
                x += Math.max(txt.measureText(fuelSign[i]), sSize * 0.45f);
            }
        }

        private void drawTyre2(Canvas cv, float x, float y, String v, Paint.Align al) {
            float num = ClusterStyle.size("tnum");
            float unit = ClusterStyle.size("tunit");
            outlined(cv, v, x, y, num, el("tnum"), al, "tnum", Math.max(3f, num * 0.12f));
            // kPa 紧贴数字下沿（原来是 unit*1.9，太远）
            outlined(cv, "kPa", x, y + unit * 1.15f, unit, el("tunit"), al,
                    "tunit", Math.max(2.5f, unit * 0.20f));
        }

        /** 描边也吃该元素的透明度，避免"文字半透、描边死黑"。 */
        /** 描边颜色：固定不透明，不再乘文字的 alpha（否则调透明度会看着像调描边）。 */
        private int strokePaint(String el) {
            return ClusterStyle.strokeColor(el, nightMode);
        }

        /** 按元素设置绘制：描边开关/粗细/颜色 + 透明度 + 字重都由面板决定。 */
        private void styleText(Canvas cv, String s, float x, float y, float size, int color,
                               Paint.Align al, Typeface tf, String el) {
            txt.setTypeface(tf);
            txt.setFakeBoldText(fakeBoldFor(el));
            txt.setTextSize(size);
            txt.setTextAlign(al);
            if (ClusterStyle.strokeOn(el)) {
                // 外部描边：Android 的 STROKE 是"居中"的（一半在内一半在外），
                // 想只往外扩，就把线宽设为 2 倍目标值，外侧自然就是目标宽度，
                // 内侧那一半随后被填充色盖住。
                txt.setStyle(Paint.Style.STROKE);
                float sw = Math.max(1.5f, ClusterStyle.strokeW(el, size * 0.11f));
                txt.setStrokeWidth(Math.min(sw, size * 0.30f) * 2f);
                txt.setColor(ClusterStyle.strokeColor(el, nightMode));
                cv.drawText(s, x, y, txt);
            }
            txt.setStyle(Paint.Style.FILL);
            txt.setColor(color);
            float eb = extraBoldFor(el);
            if (eb > 0f) {
                // 超粗：四方向偏移叠画，笔画明显加厚
                cv.drawText(s, x - eb, y, txt);
                cv.drawText(s, x + eb, y, txt);
                cv.drawText(s, x, y - eb, txt);
                cv.drawText(s, x, y + eb, txt);
            }
            cv.drawText(s, x, y, txt);
        }
        private void outlined(Canvas cv, String s, float x, float y, float size, int fillColor,
                              Paint.Align al, String el, float autoStroke) {
            txt.setTypeface(tfFor(el));
            txt.setFakeBoldText(fakeBoldFor(el));   // 中文靠伪粗区分粗细
            txt.setTextSize(size);
            txt.setTextAlign(al);
            if (ClusterStyle.strokeOn(el)) {
                float w = ClusterStyle.strokeW(el, autoStroke);
                if (w > 0f) {
                    txt.setStyle(Paint.Style.STROKE);
                    txt.setStrokeWidth(w);
                    txt.setStrokeJoin(Paint.Join.ROUND);
                    txt.setColor(strokePaint(el));
                    cv.drawText(s, x, y, txt);
                }
            }
            txt.setStyle(Paint.Style.FILL);
            txt.setColor(fillColor);
            float eb = extraBoldFor(el);
            if (eb > 0f) {
                cv.drawText(s, x - eb, y, txt);
                cv.drawText(s, x + eb, y, txt);
                cv.drawText(s, x, y - eb, txt);
                cv.drawText(s, x, y + eb, txt);
            }
            cv.drawText(s, x, y, txt);
        }


        /**
         * 歌词用的播放位置。
         *
         * 只取 MediaListener 的实时外推值。这里以前自己又对账又外推，两套基准互相打架，
         * 每两帧就重建一次基准，屏幕上的表现就是歌词一行一行地跳。
         * 外推与对账统一交给 MediaListener.positionNow()。
         */
        private long correctedPosition() {
            return MediaListener.positionNow();
        }

        /**
         * 当前曲目的歌词偏移。
         *
         * 读写统一收进 LyricTune（自带 2 秒缓存、限幅、按曲目记忆），
         * 这里原来自己读文件只认一个全局数字，换首歌就得再手改一次。
         */
        private long readTuningLead() {
            return com.byd.ls.cluster.data.LyricTune.offsetFor(
                    MediaListener.title, MediaListener.artist);
        }

        /** 只更新歌词动画状态，不排版；用于唱片/静态脏区帧。 */
        private void updateLyricAnim() {
            long effPos = correctedPosition() + LYRIC_LEAD_MS + readTuningLead();
            int idx = LyricLoader.indexAt(effPos);
            drawIdx = Math.max(idx, 0);
            java.util.List<Long> ts = LyricLoader.times;
            final long ROLL_MS = 620L;
            float progress = 0f;
            if (idx >= 0 && idx + 1 < ts.size()) {
                long t0 = ts.get(idx), t1 = ts.get(idx + 1);
                if (t1 > t0) {
                    long remain = t1 - effPos;
                    if (remain < ROLL_MS) {
                        progress = 1f - Math.max(0L, remain) / (float) ROLL_MS;
                        if (progress < 0f) progress = 0f;
                        if (progress > 1f) progress = 1f;
                    }
                }
            }
            long t0now = (idx >= 0 && idx < ts.size()) ? ts.get(idx) : 0L;
            float since = (effPos - t0now) / 200f;
            if (since < 0f) since = 0f;
            if (since > 1f) since = 1f;
            lyricAnim = (progress > 0.001f && progress < 0.999f) || since < 1f;
        }

        /**
         * 下一句歌词进入滚动窗口前还有多久。
         * 静止段用它替代 50ms 固定轮询；最多 700ms 一次，保证车辆数据不长时间不刷新。
         */
        private long nextLyricAnimDelay() {
            long effPos = correctedPosition() + LYRIC_LEAD_MS + readTuningLead();
            java.util.List<Long> ts = LyricLoader.times;
            int idx = LyricLoader.indexAt(effPos);
            int next = idx + 1;
            if (next < ts.size()) {
                long d = ts.get(next) - 620L - effPos;
                if (d > 0L) return Math.min(d, 700L);
                return 33L;
            }
            return 700L;
        }

        private void drawLyrics(Canvas cv) {
            if (!musicOn()) return;
            float l1 = SL;
            long nowPos = correctedPosition();
            if (MediaListener.title.length() > 0) {
                LyricLoader.load(getContext(), MediaListener.title, MediaListener.artist,
                        MediaListener.duration);
            }
            long autoLead = 0L;
            try {
                long ld = LyricLoader.lrcDuration;
                long md = MediaListener.duration;
                if (ld > 60000 && md > 60000) {
                    autoLead = 0; // duration 上报精度不足，停用              // 前奏差的一半
                    if (autoLead > 1500) autoLead = 1500;
                    if (autoLead < -1500) autoLead = -1500;
                }
            } catch (Throwable ignored) {}
            if (lastLoggedLd != LyricLoader.lrcDuration) {
                lastLoggedLd = LyricLoader.lrcDuration;
                ClusterDebug.e("CLUSTERLAB-SYNC", "mediaDur=" + MediaListener.duration + " lrcDur=" + LyricLoader.lrcDuration + " auto=" + autoLead);
            }
            long fileLead = readTuningLead();
            long effPos = nowPos + LYRIC_LEAD_MS + fileLead;
            int idx = LyricLoader.indexAt(effPos);
            drawIdx = Math.max(idx, 0);    // aboveLines() 要靠它算"当前行在第几行"
            java.util.List<String> ls = LyricLoader.lines;
            // 样式文件变更后清空排版缓存：lprev/lfar 各自独立，不能复用对方的 StaticLayout
            if (slVersion != ClusterStyle.version) {
                slVersion = ClusterStyle.version;
                java.util.Arrays.fill(slCache, null);
                java.util.Arrays.fill(slEl, null);
            }
            float lx = lyricX();
            if (!lyricLogged || System.currentTimeMillis() - lyricLogAt > 5000) {
                lyricLogged = true; lyricLogAt = System.currentTimeMillis();
                ClusterDebug.e("CLUSTERLAB-LYRIC", "lines=" + ls.size()
                        + " idx=" + idx + " pos=" + MediaListener.position
                        + " dur=" + MediaListener.duration);
            }
            if (ls.size() > 0) {           // 前奏阶段(idx<0)也先把歌词排出来，只是不高亮
                float curS = ClusterStyle.size("lcur");
                float prevS = ClusterStyle.size("lprev");
                float farS = ClusterStyle.size("lfar");
                float lineH = lineH();      // 统一用成员方法（大窗 +18 / 小窗 +12）

                // 行数与"末尾钳制"先行算好，后面 progress / baseY / 循环都要用
                int maxK = bigMusic() ? (BIG_LYRIC_ROWS - aboveLines() - 1) : 2;
                int minK = -aboveLines();
                final int lastIdx0 = ls.size() - 1;
                final int maxBase0 = lastIdx0 - maxK;
                int locIdx = Math.max(idx, 0);   // 定位用：前奏阶段从第 0 句起排
                int baseIdx = locIdx;
                if (maxBase0 > 0 && locIdx > maxBase0) baseIdx = maxBase0;
                final boolean atTail = baseIdx != locIdx;  // 已贴末尾，停止滚动

                java.util.List<String> lsz = LyricLoader.lines;
                float baseY = lyricBaseY(availAbove(baseIdx, lsz.size()));

                // 当前行也强制单行：行高必须与其余 5 行完全一致，
                // 换行会把下面几行整体推下去，且末尾那行不会跟着走，看起来就是"空一块"。
                float curExtra = 0f;
                // progress 用"固定时长的滚动窗口"，不能用整行时长：
                // 长句（比如 30 秒）用整行时长做分母，一分钟才滚一行 —— 每帧位移 0.01px，
                // 量化到屏幕上就是"一卡一卡往上走"。改成换行前 ROLL_MS 内匀速滚完。
                final long ROLL_MS = 620L;
                float progress = 0f;
                java.util.List<Long> ts = LyricLoader.times;
                // 贴到末尾就不滚动，6 行固定住
                if (!atTail && idx >= 0 && idx + 1 < ts.size()) {
                    long t0 = ts.get(idx), t1 = ts.get(idx + 1);
                    if (t1 > t0) {
                        long remain = t1 - effPos;
                        if (remain < ROLL_MS) {
                            progress = 1f - Math.max(0L, remain) / (float) ROLL_MS;
                            if (progress < 0f) progress = 0f;
                            if (progress > 1f) progress = 1f;
                            // smoothstep 缓动：起步和收尾都放慢，中段快，
                            // 比线性滚动自然得多（线性像"啪"地平移一格）
                            progress = progress * progress * (3f - 2f * progress);
                        }
                    }
                }
                // 只在换行瞬间做 200ms 过渡，其余时间字号颜色固定
                long t0now = (idx >= 0 && idx < ts.size()) ? ts.get(idx) : 0;
                float since = (effPos - t0now) / 200f;
                if (since < 0f) since = 0f;
                if (since > 1f) since = 1f;
                // 有滚动或淡入进行中 → 下一帧提到 32ms
                lyricAnim = (progress > 0.001f && progress < 0.999f) || since < 1f;

                // 大窗位置空，多画几行；小窗贴着导航卡片，保持紧凑
                // 当前行放第二行，第一行是正在淡出的上一行
                // 大窗保持多行；小窗固定 3 行（k = 0..2）
                float slotShift = 0f;

                // 实际存在的第一行/最后一行（歌曲开头/结尾时 k 可能越界）
                int firstK = minK, lastK = maxK;
                for (int k = minK; k <= maxK; k++) {
                    int ii = baseIdx + k;
                    if (ii >= 0 && ii < ls.size()) { firstK = k; break; }
                }
                for (int k = maxK; k >= minK; k--) {
                    int ii = baseIdx + k;
                    if (ii >= 0 && ii < ls.size()) { lastK = k; break; }
                }
                // ===== 先排版：长行自动换行，按实际高度累加，放不下的行直接不画 =====
                final boolean big = bigMusic();
                // 大窗顶部放宽到卡片安全区上沿附近，底部最多到 SB-4；小窗保持原边界。
                final float BOT = big ? (SB - 4f) : (SB - 6f);
                final float TOP = big ? (BIG_LYRIC_TOP + 4f) : (artY() - 12f);
                final float PAD = 4f;
                final float maxW = big ? LYRIC_MAX_W : ((SL + 556) - lx);

                // 偏移 8：支持 k = -8..7
                final int OFF = 8, SPAN = 16;
                float[] yOf = lyY;
                float[] szOf = lySz;
                String[] elOf = lyEl;
                int[] colOf = lyCol;
                android.text.StaticLayout[] layOf = lyLay;
                boolean[] hasOf = lyHas;
                java.util.Arrays.fill(hasOf, false);
                java.util.Arrays.fill(yOf, 0f);

                // 1) 为每个 k 建 layout（当前句完整折行，其余句最多 3 行）
                for (int k = minK; k <= maxK; k++) {
                    int i = baseIdx + k;
                    if (i < 0 || i >= ls.size()) continue;
                    int si = k + OFF;
                    if (si < 0 || si >= SPAN) continue;
                    int rel = i - idx;
                    float size = (rel == 0) ? curS : (rel == -1 ? prevS : farS);
                    String el = (rel == 0) ? "lcur" : (rel < 0 ? "lprev" : "lfar");
                    Typeface tf = tfFor(el);
                    txt.setTypeface(tf);
                    txt.setFakeBoldText(fakeBoldFor(el));
                    txt.setTextSize(size);
                    txt.setTextAlign(Paint.Align.LEFT);
                    String text = ls.get(i);
                    int slot = k + 4;
                    android.text.StaticLayout sl = null;
                    if (slot >= 0 && slot < slCache.length) {
                        sl = slCache[slot];
                        // 只比较"文本引用 + 字号 + 宽度"，不再拼字符串：
                        // 每帧拼十几个字符串会疯狂触发 GC（实测 HeapTaskDaemon 吃掉 10 秒 CPU）
                        boolean stale = sl == null
                                || slText[slot] != text
                                || !el.equals(slEl[slot])
                                || slWidth[slot] != (int) maxW
                                || Math.abs(slSize[slot] - size) > 0.5f;
                        if (stale) {
                            android.text.StaticLayout.Builder sb = android.text.StaticLayout.Builder
                                    .obtain(text, 0, text.length(), txt, Math.max(24, (int) maxW))
                                    .setIncludePad(false)
                                    .setLineSpacing(2f, 1.05f);    // 换行句内部行距 ≈34，小于句间 44
                            if (rel != 0) sb.setMaxLines(3);
                            sl = sb.build();
                            slCache[slot] = sl;
                            slText[slot] = text;
                            slEl[slot] = el;
                            slWidth[slot] = (int) maxW;
                            slSize[slot] = size;
                        }
                    }
                    if (sl == null) continue;
                    layOf[si] = sl;
                    szOf[si] = size;
                    elOf[si] = el;
                    colOf[si] = el(el);
                    hasOf[si] = true;
                }

                // 2) 以当前句为锚点：当前句完整显示，上下句只放完整块
                int curK = 0;
                if (idx >= 0 && idx < ls.size()) {
                    int ck = idx - baseIdx;
                    if (ck >= 0 && ck <= maxK && hasOf[ck + OFF]) curK = ck;
                }
                int curSi = curK + OFF;
                if (hasOf[curSi]) {
                    final float GAPV = big ? 18f : 8f;
                    float curS0 = szOf[curSi];
                    // 纵向位置沿用原锚点；字号缩小时仍按原字号锚点定位
                    float curTop = baseY + slotShift - curS - progress * lineH;

                    android.text.StaticLayout curLay = layOf[curSi];
                    float curExt = curLay.getLineCount() > 1 ? curLay.getHeight() : curS0;
                    float availH = BOT - TOP - 2f * PAD;
                    if (curExt > availH) {
                        String cel = elOf[curSi];
                        String ctext = ls.get(baseIdx + curK);
                        float fs = curS0;
                        while (curExt > availH && fs > 8f) {
                            fs = Math.max(8f, fs - 2f);
                            txt.setTypeface(tfFor(cel));
                            txt.setFakeBoldText(fakeBoldFor(cel));
                            txt.setTextSize(fs);
                            txt.setTextAlign(Paint.Align.LEFT);
                            curLay = android.text.StaticLayout.Builder
                                    .obtain(ctext, 0, ctext.length(), txt, Math.max(24, (int) maxW))
                                    .setIncludePad(false)
                                    .setLineSpacing(2f, 1.05f)
                                    .build();
                            curS0 = fs;
                            curExt = curLay.getLineCount() > 1 ? curLay.getHeight() : curS0;
                        }
                        layOf[curSi] = curLay;
                        szOf[curSi] = curS0;
                    }

                    float minTop = TOP + PAD;
                    float maxTop = BOT - PAD - curExt;
                    if (maxTop < minTop) maxTop = minTop;
                    if (curTop < minTop) curTop = minTop;
                    else if (curTop > maxTop) curTop = maxTop;
                    yOf[curSi] = curTop + curS0;

                    float nextTop = curTop + curExt + GAPV;
                    for (int k = curK + 1; k <= maxK; k++) {
                        int si = k + OFF;
                        if (si >= SPAN || !hasOf[si]) break;
                        float ext = layOf[si].getLineCount() > 1 ? layOf[si].getHeight() : szOf[si];
                        if (nextTop + ext > BOT - PAD) break;   // 只画完整句块
                        yOf[si] = nextTop + szOf[si];
                        nextTop += ext + GAPV;
                    }
                    float prevBottom = curTop - GAPV;
                    for (int k = curK - 1; k >= minK; k--) {
                        int si = k + OFF;
                        if (si < 0 || !hasOf[si]) break;
                        float ext = layOf[si].getLineCount() > 1 ? layOf[si].getHeight() : szOf[si];
                        float prevTop = prevBottom - ext;
                        if (prevTop < TOP + PAD) break;        // 只画完整句块
                        yOf[si] = prevTop + szOf[si];
                        prevBottom = prevTop - GAPV;
                    }
                }

                // 3) 绘制
                cv.save();
                cv.clipRect(0f, TOP, getWidth(), BOT);
                for (int k = minK; k <= maxK; k++) {
                    int si = k + OFF;
                    if (si < 0 || si >= SPAN || !hasOf[si]) continue;
                    android.text.StaticLayout sl = layOf[si];
                    float size = szOf[si];
                    String elLyric = elOf[si];
                    int color = colOf[si];
                    float y = yOf[si];
                    if (y == 0f) continue;                      // 没排到位置 = 放不下
                    float extent = sl.getLineCount() > 1 ? sl.getHeight() : size;
                    float glyphTop = y - size;
                    // 排布阶段已只保留完整句块，这里再兜底跳过区外项。
                    if (glyphTop < TOP - 1f || glyphTop + extent > BOT + 1f) continue;

                    Typeface tf = tfFor(elLyric);
                    txt.setTypeface(tf);
                    txt.setFakeBoldText(fakeBoldFor(elLyric));
                    txt.setTextSize(size);

                    cv.save();
                    cv.translate(lx, y - size);
                    if (ClusterStyle.strokeOn(elLyric)) {
                        float sw = ClusterStyle.strokeW(elLyric, size * 0.10f) * (size / Math.max(1f, curS));
                        if (sw > 0f) {
                            txt.setStyle(Paint.Style.STROKE);
                            txt.setStrokeWidth(sw);
                            txt.setStrokeJoin(Paint.Join.ROUND);
                            txt.setColor(strokePaint(elLyric));
                            sl.draw(cv);
                        }
                    }
                    txt.setStyle(Paint.Style.FILL);
                    txt.setColor(color);
                    float eb = extraBoldFor(elLyric);
                    if (eb > 0f) {
                        cv.save(); cv.translate(-eb, 0f); sl.draw(cv); cv.restore();
                        cv.save(); cv.translate(eb, 0f); sl.draw(cv); cv.restore();
                        cv.save(); cv.translate(0f, -eb); sl.draw(cv); cv.restore();
                        cv.save(); cv.translate(0f, eb); sl.draw(cv); cv.restore();
                    }
                    sl.draw(cv);
                    cv.restore();
                }
                cv.restore();
            } else {
                // 没有歌词时给一句明确的状态，免得在车上看不出是"没歌"还是"监听没绑上"
                String hint;
                int hintColor = FG_DIM2;
                if (MediaListener.album.length() > 0) {
                    hint = MediaListener.album;
                } else if (!MediaListener.connected) {
                    hint = "媒体未连接";
                    hintColor = nightMode ? 0xFF7A6A58 : 0xFF8A7358;
                } else {
                    hint = MediaListener.title.length() > 0 ? "\u2014\u2014" : "等待播放";
                }
                T(cv, hint, lx, lyricBaseY(aboveLines()) - 4f, 21f, hintColor, med, Paint.Align.LEFT);
            }
            // 进度条已移除
        }

        /* ---------- 转动的唱片 ---------- */
        private Bitmap discBmp;
        private Bitmap discSrc;
        private float discPx;
        /** 唱片当前所在矩形：只刷这一块就能让旋转平滑，不用重画整条歌词带。 */
        final RectF discRect = new RectF();
        private final RectF discDst = new RectF();
        /** 累计旋转角度：只有正在播放时才累加，暂停/未播放保持静止不跳变。 */
        private float discDeg;
        private long discAt;

        private void drawDisc(Canvas cv) {
            if (!musicOn()) return;
            float size = artSize();
            Bitmap src = MediaListener.art;
            if (discBmp == null || discSrc != src || discPx != size) {
                discSrc = src;
                discPx = size;
                int s = Math.max(16, (int) size);
                discBmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(discBmp);
                Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
                p.setColor(0xFF101A2B);
                c.drawCircle(s / 2f, s / 2f, s / 2f, p);
                if (src != null) {
                    // 用 BitmapShader 画圆：比 clipPath 稳，不会有方角残留
                    BitmapShader sh = new BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                    Matrix m = new Matrix();
                    float k = Math.max(s / (float) src.getWidth(), s / (float) src.getHeight());
                    m.setScale(k, k);
                    m.postTranslate((s - src.getWidth() * k) / 2f, (s - src.getHeight() * k) / 2f);
                    sh.setLocalMatrix(m);
                    Paint pp = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
                    pp.setShader(sh);
                    c.drawCircle(s / 2f, s / 2f, s / 2f, pp);
                } else {
                    txt.setTypeface(light);
                    txt.setTextSize(s * 0.45f);
                    txt.setColor(0x555C7FA8);
                    txt.setTextAlign(Paint.Align.CENTER);
                    txt.setStyle(Paint.Style.FILL);
                    c.drawText("\u266a", s / 2f, s * 0.68f, txt);
                }
                // 中心孔 + 内圈
                Paint hole = new Paint(Paint.ANTI_ALIAS_FLAG);
                hole.setColor(0xFF0A1220);
                c.drawCircle(s / 2f, s / 2f, s * 0.085f, hole);
                hole.setStyle(Paint.Style.STROKE);
                hole.setStrokeWidth(1.5f);
                hole.setColor(0x55FFFFFF);
                c.drawCircle(s / 2f, s / 2f, s * 0.085f, hole);
            }

            float cx = artX() + size / 2f, cy = artY() + size / 2f;
            discRect.set(cx - size / 2f - 2f, cy - size / 2f - 2f, cx + size / 2f + 2f, cy + size / 2f + 2f);
            // 只有真的在出声才转：暂停 / 未播放 / 换曲间隙都保持当前角度静止
            long nowMs = android.os.SystemClock.elapsedRealtime();
            if (MediaListener.playing) {
                if (discAt > 0L) discDeg = (discDeg + (nowMs - discAt) / 20000f * 360f) % 360f;
                discAt = nowMs;
            } else {
                discAt = 0L;   // 重新播放时从当前角度接续，不跳回 0 度
            }
            float deg = discDeg;
            cv.save();
            cv.rotate(deg, cx, cy);
            bmp.setFilterBitmap(false);   // 旋转时关掉双线性：视觉差别几乎看不出来，每帧省一半光栅化成本
            bmp.setAlpha(255);
            discDst.set(cx - size / 2f, cy - size / 2f, cx + size / 2f, cy + size / 2f);
            cv.drawBitmap(discBmp, null, discDst, bmp);
            cv.restore();
            line.setStyle(Paint.Style.STROKE);
            line.setColor(0x337FB4FF);
            line.setStrokeWidth(1.2f);
            cv.drawCircle(cx, cy, size / 2f, line);
        }

        private String live(double v) { return v > 0 ? String.valueOf((int) v) : "--"; }
        private String fmt(double v) {
            return v > 0 ? String.format(java.util.Locale.US, "%.1f", v) : "--";
        }

        /** 0 是有效值（纯电油耗就是 0.0），只有负数/NaN 才显示 -- */
        private String fmtRate(double v) {
            if (Double.isNaN(v) || v < 0) return "--";
            return String.format(java.util.Locale.US, "%.1f", v);
        }
    }
}
