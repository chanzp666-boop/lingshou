# 源码快照说明

本目录是 **灵手 1.5.6.2 公开版（versionCode 2699 / versionName 1.5.6.2）** 的源码快照，
包名 `com.byd.ls`，使用独立 release 签名。

## 与发布包的关系

- 根目录 `apk/lingshou-1.5.6.2.apk` 由本源码构建；SHA256 见 `apk/SHA256SUMS.txt`。
- 源码使用独立公开 release 证书签名；证书与私钥不在仓库内。
- 同一公开签名可直接升级；已装 1.5.4.46 及更早公开版可直接升级。

## 本版内容

新增与更新：

- `app/src/main/java/com/byd/ls/ProcessIdentity.kt`：运行时主进程 `com.byd.ls`，`applicationInfo.processName=com.byd.autovideo` 仅用于白名单；
- `app/src/main/java/com/byd/ls/service/AccKeepAlive.kt`、`PopupAutoConfirm.kt`：熄火保活与自动点击弹窗；
- `app/src/main/java/com/byd/ls/shell/XiaodiSwitch.kt`、`BydLogSwitch.kt`、`app/src/main/java/com/byd/ls/ui/DevToolsEntry.kt`：压制小迪、BYD 日志加固、打开 ADB 调试；
- `app/src/main/java/com/byd/ls/receiver/LocalActionReceiver.kt`（不导出）：本地通知自愈动作；
- `app/src/main/assets/readfd.dex`、`byd-log-toggle.sh`：压制小迪/BYD 日志运行时资源；
- `app/src/main/java/com/byd/ls/cluster/FeatureGate.java`：统一功能门控；`TyreSource.java`：胎压单一数据源仲裁。

运行时资源：

- `app/src/main/assets/ls-helper.apk`（41073 B）、`finger-touch`、`ls-watchdog.sh` 等随包提供。

## 构建

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 17)
export LS_PUBLIC_STORE_FILE=/path/to/lingshou-public-release.jks
export LS_PUBLIC_STORE_PASSWORD=...
export LS_PUBLIC_KEY_ALIAS=lingshou-public
export LS_PUBLIC_KEY_PASSWORD=...
./tools/build.sh clean testReleaseUnitTest assembleRelease
```

需自备独立 release keystore；不要复用任何 debug 证书。

## 许可

本源码快照采用 **PolyForm Noncommercial License 1.0.0**，仅允许非商业用途；商业使用需另行取得作者书面授权。完整条款见仓库根目录 [LICENSE](../LICENSE)。第三方依赖仍按各自许可证使用。
