package com.byd.ls.cluster.data;

import com.byd.ls.cluster.cfg.ClusterDebug;
import com.byd.ls.cluster.FeatureGate;


/**
 * 车辆数据。
 *
 * 油耗口径：1.4.55 起只显示车机自身「最近段综合油耗」直读值（1246785586）；
 * 本类不再做累计寄存器/滚动窗口自算，也没有自算兜底。
 */
public class VehicleData {
    public static volatile int[] pressure = new int[]{-1, -1, -1, -1};
    public static volatile double elecPHM = 0;     // kWh/100km
    public static volatile double fuelPHM = 0;     // L/100km
    public static volatile double totalPHM = 0;    // L/100km（综合）
    public static volatile boolean ok = false;
    public static volatile String lastError = "";

    /** 胎压上次读取时刻（单独节流）。 */
    private static long lastPressureAt = 0L;

    /** 数据来源：车机直读时为“车机”；没有有效值时为“无”。 */
    public static volatile String statSource = "无";

    private static long lastTry = 0L;
    private static volatile boolean busy = false;
    private static volatile long lastApiLogAt = 0L;
    private static volatile long lastFidLogAt = 0L;
    private static volatile long lastStatsAt = 0L;

    private static volatile long busySince = 0L;

    /**
     * 1.5.7：卡片静止态重绘门控。只在界面真正显示的字段变化时递增；
     * CardView 的 tick 比较版本，没变就不整屏 invalidate。
     */
    private static final java.util.concurrent.atomic.AtomicLong REV =
            new java.util.concurrent.atomic.AtomicLong(0L);

    /** 常驻单线程，替代每次 refresh 新建 Thread（原约每 1.4s 一次临时线程）。 */
    private static final java.util.concurrent.ExecutorService WORKER =
            java.util.concurrent.Executors.newSingleThreadExecutor(new java.util.concurrent.ThreadFactory() {
                @Override public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "LsVehRefresh");
                    t.setDaemon(true);
                    return t;
                }
            });

    public static long revision() { return REV.get(); }
    private static void bumpRevision() { REV.incrementAndGet(); }

    /** 与 CardView 的 live() 同口径：<=0 都显示 "--"，归为同一显示值。 */
    private static int liveCode(double v) { return v > 0 ? (int) v : -1; }

    /** 与 CardView 的 fmtRate() 同口径：NaN/负值显示 "--"，其余保留 1 位小数。 */
    private static long rateCode(double v) {
        if (Double.isNaN(v) || v < 0) return Long.MIN_VALUE;
        return Math.round(v * 10.0);
    }

    /** 当前会显示到卡片上的字段指纹；任何一项变化才需要重绘。 */
    private static long displaySignature() {
        long h = 17;
        int[] p = pressure;
        h = 31 * h + liveCode(p[0]); h = 31 * h + liveCode(p[1]);
        h = 31 * h + liveCode(p[2]); h = 31 * h + liveCode(p[3]);
        h = 31 * h + rateCode(elecPHM);
        h = 31 * h + rateCode(fuelPHM);
        h = 31 * h + rateCode(totalPHM);
        h = 31 * h + rateCode(nElecPHM);
        h = 31 * h + rateCode(nFuelLast);
        h = 31 * h + liveCode(nRange);
        h = 31 * h + liveCode(nSoc);
        h = 31 * h + liveCode(nCellMaxV * 10.0);
        h = 31 * h + liveCode(nCellMinV * 10.0);
        h = 31 * h + liveCode(nCellTempMax);
        h = 31 * h + liveCode(nCellTempMin);
        h = 31 * h + liveCode(nHvVolt);
        h = 31 * h + liveCode(nInsulation);
        h = 31 * h + liveCode(nInsideTemp * 10.0);
        h = 31 * h + liveCode(nExteriorTemp * 10.0);
        h = 31 * h + liveCode(nChargeGun);
        h = 31 * h + liveCode(nSocSave);
        h = 31 * h + liveCode(nSuspension);
        // 回收强度 0 是有效值（标准），不能用 liveCode 把 0 吃掉
        h = 31 * h + Math.round(nRecycleOpMode);
        h = 31 * h + Math.round(nRecycleInstrMode);
        h = 31 * h + Math.round(nRecycleFb);
        h = 31 * h + liveCode(nTyreLF); h = 31 * h + liveCode(nTyreRF);
        h = 31 * h + liveCode(nTyreLB); h = 31 * h + liveCode(nTyreRB);
        h = 31 * h + liveCode(nTyreTempLF); h = 31 * h + liveCode(nTyreTempRF);
        h = 31 * h + liveCode(nTyreTempLB); h = 31 * h + liveCode(nTyreTempRB);
        h = 31 * h + (statSource == null ? 0 : statSource.hashCode());
        return h;
    }

    public static void refresh(final android.content.Context ctx) {
        // 1.5.3beta2：油耗/胎压全关时，连 800ms 的取数节拍都不再进入。
        if (!FeatureGate.card() || !FeatureGate.vehicle()) return;
        long now = android.os.SystemClock.elapsedRealtime();
        // 看门狗：真机上遇到过刷新线程卡住（原生读取或文件打开被占），
        // busy 卡在 true 就再也不刷新，界面整片空白。卡超过 15 秒就强制解锁。
        if (busy && now - busySince > 15000L) {
            ClusterDebug.e("CLUSTERLAB", "刷新卡死 " + (now - busySince) + "ms，强制解锁");
            busy = false;
        }
        // 600ms：和迪友抓取周期对齐，减少无谓的 Shizuku/HTTP 往返
        if (busy || now - lastTry < 800) return;
        lastTry = now;
        busy = true;
        busySince = now;
        WORKER.execute(new Runnable() {
            @Override public void run() {
                long sigBefore = displaySignature();
                try {
                    if (FeatureGate.tyre()) {
                        // 胎压：迪加优先；5s 无完整返回才允许原生 FID/映射表；迪加锁死后不再读映射。
                        long nowP = android.os.SystemClock.elapsedRealtime();
                        TyreSource.maybeFallback();
                        if (nowP - lastPressureAt >= 2000) {
                            lastPressureAt = nowP;
                            TyreSource.poll();
                        }
                        applyTyreSource();
                    }

                    // 1.4.118 / 1.4.164：整表 fid 后台轮询（1 s 缓存）；ADAS 两条 fid 另有 300 ms 快通道。
                    try {
                        // 界面每 800 ms 轮一次；整表快照 1 s 换新，ADAS 状态由 refreshAdas 快通道补上。
                        com.byd.ls.shell.FidDirect.Snapshot fs = com.byd.ls.shell.FidDirect.refresh(ctx, false);
                        if (fs != null && fs.at != appliedFidAt) {
                            appliedFidAt = fs.at;
                            applyFidSnapshot(fs);
                        }
                        if (FeatureGate.adas()) refreshAdas();
                    } catch (Throwable t) {
                        ClusterDebug.e("CLUSTERLAB", "fid FAIL " + t);
                    }

                    if (FeatureGate.fuel()) {
                        // 1.5.7：油耗/电耗直读由原来的约 1.4s 一次（随 700ms tick+800ms 节流）
                        // 对齐到 3s，接近车机自身更新节拍，减少无谓 binder。
                        long nowS = android.os.SystemClock.elapsedRealtime();
                        if (nowS - lastStatsAt >= 3000L) {
                            lastStatsAt = nowS;
                            pollStats(ctx);
                        }
                    }
                    // 电耗也走累计口径，不再混用迪加的行程值
                    ok = true;
                    long nowApi = System.currentTimeMillis();
                    if (nowApi - lastApiLogAt >= 30_000L) {
                        lastApiLogAt = nowApi;
                        ClusterDebug.e("CLUSTERLAB", "api p=" + pressure[0] + "/" + pressure[1]
                                + "/" + pressure[2] + "/" + pressure[3]
                                + " e=" + String.format(java.util.Locale.US, "%.1f", elecPHM)
                                + " f=" + String.format(java.util.Locale.US, "%.1f", fuelPHM)
                                + " t=" + String.format(java.util.Locale.US, "%.1f", totalPHM));
                    }
                } catch (Throwable t) {
                    lastError = String.valueOf(t);
                    ClusterDebug.e("CLUSTERLAB", "api FAIL " + t);
                } finally {
                    if (displaySignature() != sigBefore) bumpRevision();
                    busy = false;
                }
            }
        });
    }

    /**
     * 把一次 fid 快照落到各个量上（1.4.118）。
     *
     * 只覆盖「本车确实回了有效值」的项，其余保持原值或 -1／NaN —— 无效 fid 一律不写，
     * 避免把 -1 当成真实读数（用错值比不显示更糟，见 refresh 里的胎压注释）。
     */
    private static volatile long appliedFidAt = -1L;

    /**
     * 1.4.164：把 ADAS 专用快通道（300 ms 两条 fid）并入当前状态。
     * 只覆盖有效值；云辇读不到时保留上次有效值，由绘制层决定是否隐藏。
     */
    public static void refreshAdas() {
        if (!FeatureGate.card() || !FeatureGate.adas()) return;
        // 1.5.4.22：保电/云辇改事件驱动；这里只保证监听已挂上，不再读 FID。
        android.content.Context ctx = com.byd.ls.LsApp.appContext();
        if (ctx != null) com.byd.ls.shell.BydDirect.registerAdasListener(ctx);
    }

    /** BYDAuto charging/setting 推送：保电 1/2、云辇 1/2，直接更新并重绘。 */
    public static void onAdasEvent(int ev, double value) {
        if (!FeatureGate.adas()) return;
        boolean changed = false;
        if (ev == 1186988086 && value >= 1 && value <= 2 && nSocSave != value) {
            nSocSave = value;
            changed = true;
        }
        if (ev == 938475528 && value >= 1 && value <= 2 && nSuspension != value) {
            nSuspension = value;
            changed = true;
        }
        Runnable r = adasInvalidator;
        if (changed) {
            bumpRevision();
            if (r != null) r.run();
        }
    }

    /** 1.4.164：ADAS 快通道值变化时通知卡片重绘，别等 700 ms 的 tick。 */
    private static volatile Runnable adasInvalidator;

    public static void setAdasInvalidator(Runnable r) {
        adasInvalidator = r;
    }

    private static void applyFidSnapshot(com.byd.ls.shell.FidDirect.Snapshot s) {
        fidAt = s.at;
        fidCount = s.values.size();
        long nowFid = System.currentTimeMillis();
        if (nowFid - lastFidLogAt >= 30_000L) {
            lastFidLogAt = nowFid;
            ClusterDebug.e("CLUSTERLAB", "fid n=" + s.values.size() + "/" + s.raw.size()
                    + " soc=" + s.value("soc") + " rng=" + s.value("evRangeKm") + "/" + s.value("fuelRangeKm")
                    + " cell=" + s.value("maxCellVoltage") + "/" + s.value("minCellVoltage")
                    + " hv=" + s.value("hvVoltage") + " ins=" + s.value("insulationKohm")
                    + " in/out=" + s.value("insideTemp") + "/" + s.value("exteriorTemp")
                    + " gun=" + s.value("chargeGunState")
                    + " socSave=" + s.value("socSaveMode") + " susp=" + s.value("suspensionMode")
                    + " rec=" + s.value("recycleFb") + "/" + s.value("driveMode") + "/" + s.value("workMode"));
        }
        double v;
        // 胎压四轮只能有一个源：迪加锁定后，FID 映射表这条线一律不写。
        if (FeatureGate.tyre() && TyreSource.mappingAllowed()) {
            v = s.value("tirePressFL"); if (!Double.isNaN(v) && v > 0) { nTyreLF = v; if (isPlausiblePressure(v)) pressure[0] = (int) v; }
            v = s.value("tirePressFR"); if (!Double.isNaN(v) && v > 0) { nTyreRF = v; if (isPlausiblePressure(v)) pressure[1] = (int) v; }
            v = s.value("tirePressRL"); if (!Double.isNaN(v) && v > 0) { nTyreLB = v; if (isPlausiblePressure(v)) pressure[2] = (int) v; }
            v = s.value("tirePressRR"); if (!Double.isNaN(v) && v > 0) { nTyreRB = v; if (isPlausiblePressure(v)) pressure[3] = (int) v; }
        }
        // 1.4.119：综合油耗直读（50km 等效，仪表口径）。没有偏置、没有电耗折算 —— 车机给什么就是什么。
        v = s.value("fuelConsumption");
        if (!Double.isNaN(v) && v > 0.05 && v < 60) { nFuelPHM = v; totalPHM = v; }
        v = s.value("soc");               if (!Double.isNaN(v)) nSoc = v;
        // 1.4.156：保电开关/云辇模式只接受枚举范围内的值，-1/255 这类哨兵不覆盖已有有效值。
        // 事件已接管后，整表 FID 只负责首次填充，不能反覆盖新事件。
        if (FeatureGate.adas()) {
            v = s.value("socSaveMode");       if (nSocSave < 0 && !Double.isNaN(v) && v >= 0 && v <= 3) nSocSave = v;
            v = s.value("suspensionMode");    if (nSuspension < 0 && !Double.isNaN(v) && v >= 1 && v <= 2) nSuspension = v;
            // 回收没有事件通道，只能靠快照；这里必须允许覆盖（1.5.6beta7.3 实车复现过只取首次值不更新）。
            v = s.value("driveMode");         if (nRecycleOpMode < 0 && !Double.isNaN(v) && v >= 0 && v <= 15) nRecycleOpMode = v;
            v = s.value("workMode");          if (nRecycleInstrMode < 0 && !Double.isNaN(v) && v >= 0 && v <= 15) nRecycleInstrMode = v;
            v = s.value("recycleFb");         if (!Double.isNaN(v) && v >= 0 && v <= 15) nRecycleFb = v;
        }
        v = s.value("evRangeKm");         if (!Double.isNaN(v)) nRange = v;
        v = s.value("insideTemp");        if (!Double.isNaN(v)) nInsideTemp = v;
        v = s.value("exteriorTemp");      if (!Double.isNaN(v)) nExteriorTemp = v;
        v = s.value("maxCellVoltage");    if (!Double.isNaN(v)) nCellMaxV = v;
        v = s.value("minCellVoltage");    if (!Double.isNaN(v)) nCellMinV = v;
        v = s.value("maxBatTemp");        if (!Double.isNaN(v)) nCellTempMax = v;
        v = s.value("minBatTemp");        if (!Double.isNaN(v)) nCellTempMin = v;
        v = s.value("hvVoltage");         if (!Double.isNaN(v)) nHvVolt = v;
        // 绝缘：BMS 在高压未就绪时报 65534（0xFFFE 哨兵），实车正常值 18xxx kΩ。
        v = s.value("insulationKohm");    if (!Double.isNaN(v) && v > 0 && v < 60000) nInsulation = v;
        v = s.value("chargeGunState");    if (!Double.isNaN(v)) nChargeGun = (int) v;
    }

    /** 累计寄存器：3s 轮询一次，界面每 1.5s 就能拿到最新值。 */
    /**
     * 迪友的算法：本次行程累计 ÷ 本次里程。
     * 数据来自迪加 /api/tripStatistics 的开放行程（closed=false）。
     */

    /**
     * 1.4.16：直读车机口径（启迪桌面同路径）。
     *
     * `getLastFuelConPHMValue()` 就是仪表上那个"最近段综合油耗"，已经含油+电的折算，
     * 所以只用滞回平滑，绝不再叠加 elecPHM/KWH_PER_L（1.4.119 起连「显示偏置」也删了，
     * 见 docs/13 §11：那个 +0.1 是早期自算口径的补丁，直读后就是错的值）。
     * 读不到（helper 未就绪/类不可加载）返回 false，调用方回退自算。
     */
    // ==== 原生缓存（1.4.18：全部车辆量来自 BYD framework，不再有第三方 App）====
    private static volatile double nFuelPHM = Double.NaN;   // 1246785586 综合油耗（50km 等效，仪表口径）
    private static volatile double nFuelLast = Double.NaN;  // 1032863782 最近段油耗（纯油，本车不下发）
    private static volatile double nFuelInst = Double.NaN;  // 1246760996 瞬时油耗（HEV 模式才推）
    public static volatile double nTyreTempLF = -1, nTyreTempRF = -1, nTyreTempLB = -1, nTyreTempRB = -1;
    private static volatile double nElecPHM = Double.NaN;   // getLastElecConPHMValue
    public static volatile double nFuelTotal = -1;          // 1246760976 累计燃油（L）
    public static volatile double nElecTotal = -1;          // 1032871984 累计电耗（kWh）
    private static volatile double nMileage = -1;           // getTotalMileageValue
    private static volatile boolean nativeOk = false;
    private static volatile boolean seeded = false;
    /** 1.4.72：上次值快照（迪友同款：进程常驻握着快照；我们重启后先从文件恢复，收到实时值即覆盖） */
    // 1.4.46+：监听推送得到的量（刻度见 refreshFromEvents 注释）
    public static volatile double nSpeed = Double.NaN;
    public static volatile double nTyreLF = -1, nTyreRF = -1, nTyreLB = -1, nTyreRB = -1;
    public static volatile double nLowVolt = -1, nHighVolt = -1, nCurrent = -1, nRemainPower = -1, nSoc = -1;
    /** 1.4.156：SOC 保电开关（1009:1186988086）与云辇 C 模式（1023:938475528）。-1 = 未知。 */
    public static volatile double nSocSave = -1, nSuspension = -1;
    /** 1.5.9：能量回收强度候选三条，按 SET_DR_ENERGY_FB → OPERATION_MODE → INSTRUMENT_MODE 取第一个有效值。 */
    public static volatile double nRecycleOpMode = -1, nRecycleInstrMode = -1, nRecycleFb = -1;

    /** 保电开关实读 2=强制、1=智能；语义未确认时宁可不显示，避免把哨兵当状态。 */
    public static String socSaveLabel() {
        if (nSocSave == 2) return "强制保电";
        if (nSocSave == 1) return "智能保电";
        return "";
    }

    /** 云辇 C：1=舒适、2=运动（1.4.135 实车定标）。 */
    public static String suspensionLabel() {
        if (nSuspension == 1) return "云辇舒适";
        if (nSuspension == 2) return "云辇运动";
        return "";
    }

    /**
     * 能量回收强度文案（用户 2026-12-14 定稿：只两个词——「回收标准」「回收较大」）。
     *
     * 三条候选都还没在实车定标，先按「SET_DR_ENERGY_FB → OPERATION_MODE → INSTRUMENT_MODE」
     * 顺序取第一个有效值；0/1 视为标准、2 视为较大，其它值一律不显示（用错值比不显示更糟）。
     */
    public static String recycleLabel() {
        double v = nRecycleFb >= 0 ? nRecycleFb
                : (nRecycleOpMode >= 0 ? nRecycleOpMode : nRecycleInstrMode);
        if (v == 0 || v == 1) return "回收标准";
        if (v == 2) return "回收较大";
        return "";
    }

    // ==== 1.4.118：fid 直读快照（FidDirect，一次 app_process 读 129 条）====
    /** 最近一次 fid 快照的读取时刻；0 表示从未成功。 */
    public static volatile long fidAt = 0L;
    /** 上一次成功快照里可用的参数条数（诊断用）。 */
    public static volatile int fidCount = 0;
    /** 续航（km）；-1 无值。 */
    public static volatile double nRange = -1;
    /** 车内/车外温（°C）。 */
    public static volatile double nInsideTemp = -1, nExteriorTemp = -1;
    /** 电芯最高/最低电压（V）、最高/最低温度（°C）。 */
    public static volatile double nCellMaxV = -1, nCellMinV = -1, nCellTempMax = -1, nCellTempMin = -1;
    /** 高压母线电压（V）、绝缘电阻（kΩ）。 */
    public static volatile double nHvVolt = -1, nInsulation = -1;
    /** 充电枪连接状态（枚举，见 FidCatalog 的 chargeGunState）。 */
    public static volatile int nChargeGun = -1;

    /**
     * 一次 app_process 批量读全部原生量（`--batch statistic …`），5 秒缓存。
     * 失败只记状态，不抛异常；上层按 NaN/-1 处理。
     */
    // ==== 1.4.32：直读车机（binder txn9），event 从 FeatureIds 运行时常量里自动匹配 ====
    private static volatile boolean evLoaded = false;
    private static volatile int evFuel = -1;
    private static volatile int evMileage = -1;
    private static final int DEV_STATISTIC = 1014;   // BYDAutoStatisticDevice.mDeviceType（实测）

    private static int pickEvent(String dump, String key, int dflt) {
        if (dump == null || dump.isEmpty()) return dflt;
        for (String kv : dump.split(";")) {
            int i = kv.indexOf('=');
            if (i <= 0) continue;
            if (kv.substring(0, i).contains(key)) {
                try { return (int) Double.parseDouble(kv.substring(i + 1).trim()); } catch (Throwable ignored) {}
            }
        }
        return dflt;
    }

    private static void loadEvents(android.content.Context ctx) {
        if (evLoaded && com.byd.ls.shell.BydDirect.isListenerRegistered()) return;
        evLoaded = true;
        // 与迪友同架构：在 App 进程内注册监听（推送路径无权限检查）
        try { com.byd.ls.shell.BydDirect.registerStatisticListener(ctx); } catch (Throwable ignored) {}
        try {
            String dump = com.byd.ls.shell.VehicleBridge.dumpStatics(
                ctx, "android.hardware.bydauto.BYDAutoFeatureIds");
            evFuel = pickEvent(dump, "STATISTIC_LAST_FUEL_CON_PHM", evFuel);
            evMileage = pickEvent(dump, "STATISTIC_MILEAGE", evMileage);
            ClusterDebug.e("CLUSTERLAB-NATIVE",
                "events fuel=" + evFuel + " mileage=" + evMileage + " (" + (dump == null ? "null" : dump.length() + "B") + ")");
        } catch (Throwable t) {
            ClusterDebug.e("CLUSTERLAB-NATIVE", "loadEvents 失败: " + t);
        }
    }

    /**
     * 直读车机综合油耗（binder txn9 getIntArray）。
     * 车机自己的值本身就是准的 → **不做里程增量门控**，直接显示。
     */
    private static boolean pollNativeFuel(android.content.Context ctx) {
        // 1.4.132（第二档第 10 条）：app 域 getter 优先。
        // 实测 shell 域（uid 2000）调同一接口被 SecurityException 拒，app 域 4.5000 与仪表一字不差，
        // 且这条完全不用 helper —— 引擎/通道怎么抖都不影响油耗。
        try {
            // 1.4.151：本次油耗/本次电耗的 fid（1246760976 / 1032871984）在本固件恒 -1，
            // 事件也几乎不推；改走 app 域方法直读「最近段」值，与仪表「最近50公里平均能耗」同源。
            java.util.Map<String, String> m = com.byd.ls.shell.BydDirect.read(
                    ctx, "statistic",
                    "getLast50KmEqualFuelConValue,getLastFuelConPHMValue,getLastElecConPHMValue");
            if (m != null) {
                double lf = parseRate(m.get("getLastFuelConPHMValue"), 60);
                if (!Double.isNaN(lf)) nFuelLast = lf;
                double le = parseRate(m.get("getLastElecConPHMValue"), 100);
                if (!Double.isNaN(le)) nElecPHM = le;
            }
            String raw = m == null ? null : m.get("getLast50KmEqualFuelConValue");
            if (raw != null && !raw.startsWith("ERR")) {
                double av = Double.parseDouble(raw);
                if (av > 0.05 && av < 60) {
                    statSource = "车机";
                    applyDirect(av);
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        loadEvents(ctx);
        if (evFuel <= 0) return false;
        String r = com.byd.ls.shell.VehicleBridge.binderRead(ctx, DEV_STATISTIC, String.valueOf(evFuel));
        Double parsed = parseBinderValue(r);
        if (parsed == null) return false;
        double v = parsed;
        if (v <= 0 || v > 10000) return false;
        // 刻度：车机多为 0.1 L/100km；若值明显是整数倍（>60）按 0.1 折算
        if (v > 60) v = v / 10.0;
        statSource = "车机";
        applyDirect(v);
        return true;
    }

    /** 1.4.151：最近段油耗/电耗转正数；0 是有效值（纯电行驶时油耗就是 0），负数/ERR 才当无值。 */
    private static double parseRate(String raw, double max) {
        if (raw == null || raw.startsWith("ERR")) return Double.NaN;
        try {
            double v = Double.parseDouble(raw.trim());
            return v >= 0 && v <= max ? v : Double.NaN;
        } catch (Throwable t) {
            return Double.NaN;
        }
    }

    /** 解析 binder9 回包 "ok=true size=12 ints=result,count,value," → 取 value（成功且非 -10013） */
    private static Double parseBinderValue(String raw) {
        if (raw == null) return null;
        int i = raw.indexOf("ints=");
        if (i < 0) return null;
        String[] parts = raw.substring(i + 5).trim().split(",");
        if (parts.length < 3) return null;
        try {
            int result = (int) Double.parseDouble(parts[0].trim());
            int value = (int) Double.parseDouble(parts[2].trim());
            if (result != 0) return null;
            if (value == -10013) return null;   // 数据未就绪
            return (double) value;
        } catch (Throwable t) { return null; }
    }

    /**
     * 从 App 自己落盘的监听日志读取最新值（1.4.46+，docs/11 §14）。
     *
     * 数据链：BYDAuto 设备 → registerListener(IBYDAutoListener) 推送（**无权限检查**）
     * → BydDirect 落盘 native-events.log（形如 `statistic event=339738632 value=60 dval=0.0`）
     * → 这里读文件尾 16KB 取最新值。**不需要 binder、不需要 helper、不需要任何 BYD 权限**。
     *
     * 刻度来自 framework 的量程常量（编译期常量，dexdump 实证）：
     *   AVERAGE_FUEL_CON_PHM_MAX=51.1 / FUEL_PH_MAX=510 → 油耗 = raw/10
     *   STATISTIC_LAST_ELEC_CON_PHM_MAX=99.9            → 电耗 = raw/10
     *   MILE_TOTAL_MAX=99999999                        → 总里程 = raw/10（实测 486153→48615.3 ✓）
     *   TYRE_PRESSURE_VALUE_MAX=4094                   → 胎压 = raw（kPa）
     */
    private static void refreshFromEvents(android.content.Context ctx) {
        java.io.File f = new java.io.File(ctx.getExternalFilesDir(null), "native-events.log");
        if (!f.exists()) { nativeOk = false; return; }
        long len = f.length();
        if (len <= 0) { nativeOk = false; return; }
        // 1.4.56：**首次全量回灌**。油耗/电耗/四轮胎压这些量只在"值变化"时推，
        // 进程重启后如果不回灌，就会一直是 -1/NaN（实测 20:19 重启后探针全空，
        // 而这些 id 的最后一次推送发生在重启之前，日志里查得到）。
        // 迪友之所以一上车就有数，就是因为它常驻、从不丢这些值——我们用"全量回灌"等价实现。
        snapCtx = ctx;
        restoreSnapshot();
        // 1.4.100：尾巴 64KB 在「高频事件 + 节流」的 47MB 日志里只覆盖几秒，
        // 油耗/胎压的最后一次推送早就在窗口之外 → 回灌等于没做。
        // 先读 512KB；仍缺关键量就全量扫一次（每进程一次）。
        boolean full = !hasCriticalValues() && !fullScanned;
        if (full) fullScanned = true;
        long start = full ? 0 : Math.max(0, len - 524288L);
        String text;
        try {
            java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r");
            try {
                raf.seek(start);
                byte[] buf = new byte[(int) (len - start)];
                raf.readFully(buf);
                text = new String(buf, "UTF-8");
            } finally { raf.close(); }
        } catch (Throwable t) {
            nativeOk = false;
            return;
        }
        parseLines(text);
        seeded = true;
        nativeOk = !Double.isNaN(nMileage) && nMileage > 0;
    }

    /**
     * 纯函数解析（1.4.51 抽出，供单测回放真实车机日志行）。
     * 输入形如 `statistic event=1246785586 value=0 dval=4.6`。
     */
    static void parseLines(String text) {
        for (String line : text.split("\n")) {
            int i = line.indexOf(" event=");
            if (i < 0) continue;
            String rest = line.substring(i + 7).trim();
            int sp = rest.indexOf(' ');
            if (sp < 0) continue;
            int ev;
            try { ev = Integer.parseInt(rest.substring(0, sp)); } catch (Throwable t) { continue; }
            int vi = rest.indexOf("value=");
            if (vi < 0) continue;
            String vs = rest.substring(vi + 6).trim();
            int sp2 = vs.indexOf(' ');
            if (sp2 > 0) vs = vs.substring(0, sp2);
            double raw;
            try { raw = Double.parseDouble(vs); } catch (Throwable t) { continue; }
            // 1.4.50：**double 载荷在 dval 里**（2026-11-09 实车实测）：
            //   statistic event=1246785586 value=0 dval=4.6      → 50km 等效油耗 4.6 L/100km
            //   statistic event=1032863794 value=0 dval=16.1     → 最近段电耗 16.1 kWh/100km
            //   statistic event=1032871984 value=0 dval=5396.5   → 累计电耗 5396.5
            //   tyre      event=1020264488 value=0 dval=30.0     → 胎压 3.00 bar（÷10）
            // 只解析 value 会把它们全当 0 → 卡片显示 "—"（1.4.46/1.4.47 的老问题）。
            double dval = Double.NaN;
            int di = rest.indexOf("dval=");
            if (di >= 0) {
                String ds = rest.substring(di + 5).trim();
                int sp3 = ds.indexOf(' ');
                if (sp3 > 0) ds = ds.substring(0, sp3);
                try { dval = Double.parseDouble(ds); } catch (Throwable t) { }
            }
            applyEvent(ev, raw, dval);
        saveSnapshot();
        }
        nativeOk = !Double.isNaN(nMileage) && nMileage > 0;
    }

    /**
     * 监听回调实时入口（1.4.52）：BydDirect 每收到一条推送就调这里。
     *
     * 为什么不能只靠读日志文件尾：油耗事件（1246785586）实测 10 小时才 1 条，
     * 16KB 尾巴经常不含它 → `fuelPHM=NaN`（2026-11-09 19:45 实车就是这么显示的）。
     * 改成"回调即入内存"，见过一次就一直保留。
     */

    // ==== 1.4.78：上次值快照（迪友同款"上车即有数"）====
    // 车机只在值变化时推；进程重启后若还没变化就一直空。落一份最近值，启动先显示（正常色），
    // 收到实时推送立刻覆盖。写/读都用纯 Java，30 秒一次，失败静默。
    private static final String SNAP_NAME = "last-values.txt";
    private static volatile long lastSnapAt = 0L;
    private static volatile boolean snapRestored = false;
    private static volatile android.content.Context snapCtx = null;

    /** 1.4.100：四轮胎压与综合油耗是否都已有有效值（缺一个就值得全量扫一次） */
    private static boolean hasCriticalValues() {
        if (Double.isNaN(nFuelPHM) || nFuelPHM <= 0) return false;
        if (!isPlausiblePressure(nTyreLF) || !isPlausiblePressure(nTyreRF)
                || !isPlausiblePressure(nTyreLB) || !isPlausiblePressure(nTyreRB)) return false;
        return true;
    }

    /** 公开版：只把 >0 且不超过 500 kPa 的值当有效胎压，4094 等哨兵值也走降级。 */
    private static boolean isPlausiblePressure(double v) {
        return v > 0 && v <= 500;
    }

    /**
     * 把仲裁后的胎压源落到显示字段。
     * 迪加锁定后只抄迪加；映射表仅在 5s 超时后写，且迪加一旦成功就不再写。
     */
    private static void applyTyreSource() {
        if (TyreSource.dijiaLocked()) {
            int[] v = TyreSource.current();
            if (TyreSource.complete(v)) {
                nTyreLF = v[0]; nTyreRF = v[1]; nTyreLB = v[2]; nTyreRB = v[3];
                pressure[0] = v[0]; pressure[1] = v[1]; pressure[2] = v[2]; pressure[3] = v[3];
            }
            return;
        }
        if (TyreSource.mappingAllowed()) {
            // 映射表/原生事件只更新 nTyre，这里补 pressure，保证两个显示字段同源。
            if (isPlausiblePressure(nTyreLF)) pressure[0] = (int) nTyreLF;
            if (isPlausiblePressure(nTyreRF)) pressure[1] = (int) nTyreRF;
            if (isPlausiblePressure(nTyreLB)) pressure[2] = (int) nTyreLB;
            if (isPlausiblePressure(nTyreRB)) pressure[3] = (int) nTyreRB;
        }
    }

    private static volatile boolean fullScanned = false;

    private static void saveSnapshot() {
        android.content.Context ctx = snapCtx;
        if (ctx == null) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastSnapAt < 30_000L) return;
        lastSnapAt = now;
        java.io.FileOutputStream fo = null;
        try {
            java.io.File dir = ctx.getExternalFilesDir(null); if (dir == null) dir = ctx.getFilesDir();
            java.io.File f = new java.io.File(dir, SNAP_NAME);
            // 1.4.100：合并写 + 只写有效值。
            // 旧实现把 -1 / NaN 原样写进文件，重启后 restoreSnapshot 的 v<=0 判断又跳过它们，
            // 结果「快照存在但一个有效值都没有」（实车 last-values.txt 就是 -1/NaN）。
            java.util.HashMap<String, Double> m = new java.util.HashMap<>();
            if (f.exists()) {
                java.io.BufferedReader in = null;
                try {
                    in = new java.io.BufferedReader(new java.io.FileReader(f));
                    String line;
                    while ((line = in.readLine()) != null) {
                        int eq = line.indexOf('=');
                        if (eq <= 0) continue;
                        try { m.put(line.substring(0, eq).trim(), Double.parseDouble(line.substring(eq + 1).trim())); } catch (Throwable t) { }
                    }
                } catch (Throwable ignored) {
                } finally { if (in != null) { try { in.close(); } catch (Throwable ignored) { } } }
            }
            putIfValid(m, "tyreLF", nTyreLF);
            putIfValid(m, "tyreRF", nTyreRF);
            putIfValid(m, "tyreLB", nTyreLB);
            putIfValid(m, "tyreRB", nTyreRB);
            putIfValid(m, "fuel", nFuelPHM);
            putIfValid(m, "elec", nElecPHM);
            StringBuilder sb = new StringBuilder();
            for (String k : new String[]{"tyreLF", "tyreRF", "tyreLB", "tyreRB", "fuel", "elec"}) {
                Double v = m.get(k);
                sb.append(k).append('=').append(v == null ? "NaN" : String.valueOf(v)).append('\n');
            }
            fo = new java.io.FileOutputStream(f);
            fo.write(sb.toString().getBytes("UTF-8"));
        } catch (Throwable ignored) {
        } finally {
            if (fo != null) { try { fo.close(); } catch (Throwable ignored) { } }
        }
    }

    /** 1.4.100：只有有效值才允许进快照（-1 / NaN / 0 都不算有效） */
    private static void putIfValid(java.util.HashMap<String, Double> m, String k, double v) {
        if (Double.isNaN(v) || Double.isInfinite(v) || v <= 0) return;
        m.put(k, v);
    }

    /** 启动恢复一次：有值就直接当显示值用（正常色），实时推送到了自然覆盖 */
    private static void restoreSnapshot() {
        if (snapRestored) return;
        snapRestored = true;
        android.content.Context ctx = snapCtx;
        if (ctx == null) return;
        java.io.BufferedReader br = null;
        try {
            java.io.File dir = ctx.getExternalFilesDir(null); if (dir == null) dir = ctx.getFilesDir();
            java.io.File f = new java.io.File(dir, SNAP_NAME);
            if (!f.exists()) return;
            br = new java.io.BufferedReader(new java.io.FileReader(f));
            String line;
            while ((line = br.readLine()) != null) {
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String k = line.substring(0, eq).trim();
                double v;
                try { v = Double.parseDouble(line.substring(eq + 1).trim()); } catch (Throwable t) { continue; }
                if (v <= 0) continue;
                // 胎压不走旧快照恢复：旧快照可能是原生映射表口径（部分车型四轮全错），
                // 先由 TyreSource 在迪加/映射之间选定唯一数据源，避免开机先亮错值。
                if ("tyreLF".equals(k) || "tyreRF".equals(k) || "tyreLB".equals(k) || "tyreRB".equals(k)) continue;
                else if ("fuel".equals(k) && Double.isNaN(nFuelPHM)) { nFuelPHM = v; totalPHM = v; }
                else if ("elec".equals(k) && Double.isNaN(nElecPHM)) { nElecPHM = v; elecPHM = v; }
            }
        } catch (Throwable ignored) {
        } finally {
            if (br != null) { try { br.close(); } catch (Throwable ignored) { } }
        }
    }

    public static void onNativeEvent(int ev, double raw, double dval) {
        long sig = displaySignature();
        applyEvent(ev, raw, dval);
        if (displaySignature() != sig) bumpRevision();
        nativeOk = !Double.isNaN(nMileage) && nMileage > 0;
        // 1.4.116：实时回调也写快照（30s 节流在 saveSnapshot 内）。这是"1.4.114 遗留的胎压显示 bug"的修复：
        // 原来只有"读日志文件"那条路径才写快照 → 快照可能落后几分钟（实车 247 卡住，内存已是 242/245），
        // 重启后 restoreSnapshot 先显示旧值，要等该轮下一次推送才纠正（左后推送本来就稀疏）。
        saveSnapshot();
    }

    /** event 号 → 物理量（映射见 docs/11 §14 的 3112 常量表） */
    private static void applyEvent(int ev, double raw, double dval) {
        // 有 dval（double 载荷）时优先用它：值直接是工程量，不再 ÷10
        boolean hasD = !Double.isNaN(dval) && !(dval == 0.0 && raw != 0.0);
        switch (ev) {
            case 339738632: nSpeed = raw; break;                       // STATISTIC_SPEED_SIG_VDIS
            case 1246765072: nMileage = raw / 10.0; break;              // TOTAL_MILEAGE
            // ==== 1.4.55：回调即直显，显示值 = 车机值，不做任何换算 ====
            case 1246785586: {                                             // LAST_50KM_EQUAL_FUEL_CON（综合油耗/仪表口径）
                nFuelPHM = hasD ? dval : raw / 10.0;
                if (nFuelPHM > 0.05 && nFuelPHM < 60) totalPHM = nFuelPHM;
                break;
            }
            case 1032863782: {                                             // LAST_FUEL_CON_PHM（最近段油耗，纯油）
                nFuelLast = hasD ? dval : raw / 10.0;
                if (nFuelLast > 0.05 && nFuelLast < 60) fuelPHM = nFuelLast;
                break;
            }
            case 1032863794: {                                             // LAST_ELEC_CON_PHM（最近段电耗）
                nElecPHM = hasD ? dval : raw / 10.0;
                if (nElecPHM > 0 && nElecPHM < 100) elecPHM = nElecPHM;
                break;
            }
            case 1246760976: nFuelTotal = raw / 10.0; break;            // TOTAL_FUEL_CONSUMPTION
            // 1.4.57：HEV 模式才推的两组量（2026-11-09 20:3x 实车）
            case 1246760996: if (hasD) nFuelInst = dval; break;          // STATISTIC_INSTANT_FUEL_CONSUME（瞬时油耗）
            case 1246797848: nTyreTempLF = raw; break;                  // INSTRUMENT LF TYRE_TEMPERATURE
            case 1246797860: nTyreTempRF = raw; break;
            case 1246797872: nTyreTempLB = raw; break;
            case 1246797884: nTyreTempRB = raw; break;
            // 1.5.9：能量回收强度三条候选（快照没有时由原生事件兜底）。
            case 555745294:  nRecycleOpMode = raw; break;               // Energy.ENERGY_OPERATION_MODE
            case 874512420:  nRecycleInstrMode = raw; break;            // Energy.ENERGY_MODE_INSTRUMENT
            case 873463842:  nRecycleFb = raw; break;                   // Setting.SET_DR_ENERGY_FB
            case 1032871984: nElecTotal = hasD ? dval : raw / 10.0; break; // TOTAL_ELEC_CONSUMPTION（dval=5396.5）
            // 1.4.53：**删掉** 1020264488 → nTyreLF 的映射。
            // 该事件是 tyre 设备的 dval（29.0/30.0，×10 后 290/300），与 instrument 的 LF
            // （1246781456，245/290 kPa）抢同一个字段 → 左上胎压忽大忽小，用户实测为「错的」。
            // 轮位一律只认 instrument 的四个 id（INSTRUMENT_2IN1_*_TYRE_PRESSURE，kPa）。
            case 1246781456: if (FeatureGate.tyre() && TyreSource.mappingAllowed()) nTyreLF = raw; break; // INSTRUMENT LF TYRE PRESSURE (kPa)
            case 1246781468: if (FeatureGate.tyre() && TyreSource.mappingAllowed()) nTyreRF = raw; break;
            case 1246781480: if (FeatureGate.tyre() && TyreSource.mappingAllowed()) nTyreLB = raw; break;
            case 1246781492: if (FeatureGate.tyre() && TyreSource.mappingAllowed()) nTyreRB = raw; break;
            case 1147142160: if (raw > 0) nLowVolt = raw / 10.0; break; // LOWEST_BATTERY_VOLTAGE
            case 1147142192: if (raw > 0) nHighVolt = raw / 10.0; break;
            case 1151336480: nCurrent = raw / 10.0; break;             // INSTANTANEOUS_CURRENT
            case 1148190760: nRemainPower = raw; break;                 // REMAINING_BATTERY_POWER
            // 1.4.54：**删掉 1134559272 → nSoc**。实测值 11/30/51/78/138 与 SOC 无关
            // （探针里随车速乱跳），且 BYDAutoFeatureIds 里它不叫 SOC。宁缺勿错，先不显示。
            // 真 SOC 应从 statistic 的 SOC 系 event 或 instrument 的 BATTERY_PERCENT 取，待确证。
            default: break;
        }
    }

    private static volatile long nativeScanAt = 0L;

    private static void refreshNative(android.content.Context ctx) {
        // 被动监听已经收到过推送时，不再每 800ms 回读 512KB 的 native-events.log。
        // 文件只用于冷启动回灌/兜底，30s 一次；这样正常行驶时不再持续磁盘 I/O。
        long now = android.os.SystemClock.elapsedRealtime();
        if (seeded && nativeOk && now - nativeScanAt < 30_000L) return;
        nativeScanAt = now;
        refreshFromEvents(ctx);
    }

    /** 远程探针（1.4.51）：强制刷一次事件日志并回显解出来的量，验收"监听→卡片"整条链。 */
    public static String probeNative(android.content.Context ctx) {
        refreshFromEvents(ctx);
        return snapshot() + " source=" + statSource;
    }

    /** 解出的量的快照（不依赖 Context；探针与单测共用）。 */
    static String snapshot() {
        return "nativeOk=" + nativeOk
            + " speed=" + nSpeed
            + " mileage=" + nMileage
            + " totalPHM=" + nFuelPHM      // 综合油耗（1246785586）
            + " fuelPHM=" + nFuelLast      // 最近段油耗（1032863782）
            + " elecPHM=" + nElecPHM       // 最近段电耗（1032863794）
            + " elecTotal=" + nElecTotal
            + " tyreLF=" + nTyreLF
            + " tyreRF=" + nTyreRF
            + " tyreLB=" + nTyreLB
            + " tyreRB=" + nTyreRB
            + " instFuel=" + nFuelInst
            + " tyreTemp=" + nTyreTempLF + "/" + nTyreTempRF + "/" + nTyreTempLB + "/" + nTyreTempRB;
    }

    public static boolean isNativeOk() { return nativeOk; }

    /** 1.4.151：最近段纯油（L/100km）与最近段电耗（kW·h/100km），供仪表卡只读。 */
    public static double fuelLastRate() { return nFuelLast; }
    public static double elecLastRate() { return nElecPHM; }

    private static boolean pollStatistic(android.content.Context ctx) {
        try {
            if (pollNativeFuel(ctx)) return true;
            double v = nFuelPHM;
            if (Double.isNaN(v) || v <= 0.05 || v > 60) {
                statSource = "无";
                return false;
            }
            statSource = "车机";
            applyDirect(v);   // applyDirect 会把 fuelPHM 也置成综合值，下面按纯油/电耗各自的车机值改回来
            if (!Double.isNaN(nFuelLast) && nFuelLast > 0.05 && nFuelLast < 60) fuelPHM = nFuelLast;
            if (!Double.isNaN(nElecPHM) && nElecPHM > 0) elecPHM = nElecPHM;
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 直接落显示值（1.4.53：**读到就用原值**，不再迟滞、不再叠加）。
     *
     * 用户口径：车机给的就是仪表口径（50km 等效油耗），能读到就显示读到的数，
     * 不要自己算——迟滞会让它比仪表慢半拍、看起来"差 0.1"。
     */
    private static synchronized void applyDirect(double total) {
        fuelPHM = total;
        totalPHM = total;
    }

    private static void pollStats(android.content.Context ctx) {
        // 0) 原生批量刷新（一次 app_process，5s 缓存）
        refreshNative(ctx);
        // 1) 最优先：车机自己的「最近段」值（仪表同源）
        if (pollStatistic(ctx)) return;
        statSource = "无";
        if (totalPHM < 0 && !Double.isNaN(nFuelPHM)) totalPHM = nFuelPHM;
    }

}
