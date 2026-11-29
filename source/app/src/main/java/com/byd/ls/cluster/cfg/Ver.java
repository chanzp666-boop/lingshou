package com.byd.ls.cluster.cfg;

/**
 * 版本号：卡片右上角、助理界面标题都从这里取。
 *
 * 1.5.4.44：以前写死 "v4.9.8"，与 app/build.gradle 的 versionName 长期不一致，
 * 现场排障容易看错版本。改为直接读 BuildConfig，只改 build.gradle 一处。
 */
public final class Ver {
    public static final String TAG = "v" + com.byd.ls.BuildConfig.VERSION_NAME;
    private Ver() {}
}
