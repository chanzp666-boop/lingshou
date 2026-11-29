package com.byd.ls.cluster.data;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * 音乐播放器包名白名单。
 *
 * 只允许这些 App 的 MediaSession / 媒体通知驱动仪表音乐卡；视频 App 即使正在播放，
 * 也不会因为“第一个 PLAYING”被误选。新增播放器时在这里补一行即可。
 */
final class MusicPackages {
    private static final Set<String> ALLOWED = new HashSet<>(Arrays.asList(
            // 国内手机版
            "com.tencent.qqmusic",
            "com.kugou.android",
            "cn.kuwo.player",
            "com.netease.cloudmusic",
            "com.luna.music",
            "cmccwm.mobilemusic",
            // 国内车机版
            "com.tencent.qqmusiccar",
            "com.kugou.android.auto",
            "cn.kuwo.kwmusiccar",
            "com.netease.cloudmusic.iot",
            "com.luna.music.car",
            // 海外主流
            "com.apple.android.music",
            "com.spotify.music",
            "com.google.android.apps.youtube.music",
            "com.amazon.mp3",
            "deezer.android.app",
            "com.aspiro.tidal",
            "com.soundcloud.android",
            // 本地 / 发烧播放器
            "com.hiby.music",
            "com.fiio.music",
            "com.maxmpz.audioplayer",
            "com.aimp.player",
            "com.foobar2000.foobar2000",
            "in.krosbits.musicolet",
            // 系统播放器
            "com.miui.player",
            "com.huawei.music",
            "com.android.music"
    ));

    private MusicPackages() {
    }

    static boolean isMusic(String pkg) {
        return pkg != null && ALLOWED.contains(pkg);
    }
}
