package com.byd.ls.cluster.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicPackagesTest {

    @Test
    fun `music phone and car packages are allowed`() {
        val music = listOf(
            "com.tencent.qqmusic",
            "com.tencent.qqmusiccar",
            "com.kugou.android",
            "com.kugou.android.auto",
            "cn.kuwo.player",
            "cn.kuwo.kwmusiccar",
            "com.netease.cloudmusic",
            "com.netease.cloudmusic.iot",
            "com.luna.music",
            "com.luna.music.car",
            "com.apple.android.music",
            "com.spotify.music",
            "com.google.android.apps.youtube.music",
            "com.hiby.music",
            "com.fiio.music",
            "com.maxmpz.audioplayer",
            "com.miui.player",
            "com.huawei.music"
        )
        music.forEach { assertTrue("应放行音乐包: $it", MusicPackages.isMusic(it)) }
    }

    @Test
    fun `video and unknown packages are rejected`() {
        listOf(
            "com.tencent.qqlive",
            "com.qiyi.video",
            "com.youku.phone",
            "tv.danmaku.bili",
            "com.ss.android.ugc.aweme",
            "com.example.video",
            null
        ).forEach { assertFalse("不应放行: $it", MusicPackages.isMusic(it)) }
    }
}
