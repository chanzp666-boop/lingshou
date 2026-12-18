package com.byd.ls.cluster;

import com.byd.ls.config.GesturePrefs;

/**
 * 1.5.3beta2：功能开关的唯一派生状态。
 *
 * 所有“关了就必须彻底停”的入口都从这里取状态，避免各处重复拼
 * showMusic/showTyre/... 导致某条采样漏停。只读偏好，不启动/停止任何线程。
 */
public final class FeatureGate {
    private FeatureGate() {}

    private static GesturePrefs p() {
        return GesturePrefs.INSTANCE;
    }

    /** 状态显示卡片总开关（油耗/胎压/状态共用；音乐卡片不受影响）。 */
    public static boolean statusCard() {
        // 纯 JVM 单测可能没走 GesturePrefs.init；此时按默认开处理，避免解析事件时抛未初始化异常。
        try {
            return p().getShowStatusCard();
        } catch (Throwable ignored) {
            return true;
        }
    }

    /** 油耗元素：受状态显示卡片总开关门控。 */
    public static boolean fuel() {
        return statusCard() && (p().getShowTotal() || p().getShowOil() || p().getShowElec());
    }

    /** 胎压元素：受状态显示卡片总开关门控。 */
    public static boolean tyre() {
        try {
            return statusCard() && p().getShowTyre();
        } catch (Throwable ignored) {
            return true;
        }
    }

    /** 保电/云辇/回收状态元素：受状态显示卡片总开关门控。 */
    public static boolean adas() {
        try {
            return statusCard() && p().getShowStatus();
        } catch (Throwable ignored) {
            return true;
        }
    }

    public static boolean music() {
        return p().getShowMusic();
    }

    /** 油耗/胎压/状态任一需要车辆数据。 */
    public static boolean vehicle() {
        return fuel() || tyre() || adas();
    }

    /** 整个仪表窗口是否需要存在。音乐独立；状态卡片需至少一个元素开启。 */
    public static boolean card() {
        return p().getClusterEnabled() && (vehicle() || music());
    }

    /** 全屏导航优化开关。 */
    public static boolean full() {
        return p().getProjectionFullOnBoot();
    }

    /** 音乐大小窗识别只在“音乐开且全屏优化关”时需要。 */
    public static boolean nav() {
        return music() && !full();
    }
}
