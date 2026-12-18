# 灵手 · 公开版源码

Android 10 车机应用：主屏全屏手势 + 仪表屏自绘卡片（油耗/胎压/音乐歌词）+ 三指空调。
公开版包名 `com.byd.ls`，使用独立 release 签名。

## 版本

- `versionCode 2702` / `versionName 1.5.9`
- 运行时主进程名 `com.byd.ls`（与包名一致）；`applicationInfo.processName=com.byd.autovideo` 仅用于 quickboot `AccOffWhite` 白名单匹配。
- `LocalActionReceiver` 不导出，`RestartReceiver` 只接收 `com.byd.ls.action.RESTART`。
- 保留 `WAKE_LOCK`、`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 权限，保持与历史公开版一致。
- 公开源码中 ADB 命令、无障碍组件、仪表卡片、通知监听、守护进程均按 `com.byd.ls` / `com.byd.autovideo` 解析。

## 1.5.9 车辆信息卡片 / 状态元素开关 / 回收强度 / 自适应熄火保活

- **车辆信息卡片**：仪表页右列原「油耗卡片」+「胎压卡片」合并为一张「车辆信息卡片」，新增卡片总开关；综合油耗、本次油耗、本次电耗、胎压、状态文字各自独立开关。
- **状态元素**：新增「状态元素（油耗/胎压/状态文字 的颜色·大小·粗细·描边）」统一入口；状态文字与油耗/胎压解耦，单独关闭状态不影响油耗与胎压。
- **回收强度**：接入 `Setting.SET_DR_ENERGY_FB`、`OPERATION_MODE`、`INSTRUMENT_MODE` 三路候选，按顺序取首个有效值，状态行显示「回收标准 / 回收较大」；回收值变化会触发静态层重建。
- **自适应熄火保活**：ACC OFF 后按 20s→60s→120s 退避唤醒；网络恢复即拉活，装了 Tailscale（`com.tailscale.ipn`）时等待 `tun0` 在线，未安装则只按网络状态放宽；去掉强制开 Wi-Fi/定位。设置页「熄火功能保活」改为「熄火保活」。
- **设置页 UI**：状态卡片标题改为「车辆信息卡片」；油耗上下移动按钮移到文字下方左对齐；修复熄火保活开关被裁切、与上方开关不对齐。
- 构建验证：JDK 17，`testReleaseUnitTest` **BUILD SUCCESSFUL**；**194 tests / 0 failures / 0 errors / 2 skipped**；`lintDebug` 通过；`clean assembleRelease` 通过；APK `versionCode=2702`、`versionName=1.5.9`；公开证书 SHA-256 与旧公开包一致；本轮仅静态核对不装车。

## 1.5.8 进程身份优化

- 运行主进程名回到 `com.byd.ls`，与包名一致；`<application android:process="com.byd.autovideo">` 保留为 `applicationInfo.processName`，只用于 quickboot `AccOffWhite` 白名单匹配。
- 所有组件（界面、仪表卡片、通知监听、手势、无障碍、开机/重启/心跳/本地广播、JobService）显式 `android:process="com.byd.ls"`，`:guard` 仍是 `com.byd.ls:guard`。
- 看门狗、native 守护、adblib 判活、helper `--navwatch` 统一按 `com.byd.ls` 识别；不再依赖 16 字符进程名的 comm 截断兼容。
- 从 1.5.7 及更早版本升级：App 首次启动会按脚本 sha256 自动换掉旧看门狗，无需手动清理。
- 构建验证：JDK 17，`testReleaseUnitTest assembleRelease` **BUILD SUCCESSFUL**；**193 tests / 0 failures / 0 errors / 2 skipped**；`lintDebug` 通过；APK `versionCode=2701`、`versionName=1.5.8`；公开证书 SHA-256 与旧公开包一致；本轮仅静态核对不装车。

## 1.5.7 性能与稳定性优化

- **卡片渲染**：静止态仅在车辆显示数据变化时重绘；息屏或卡片不可见时暂停刷新与重绘，恢复可见后补一帧；导航轮询由可见态 tick 保活。
- **车辆数据**：刷新改为常驻单线程；油耗/电耗直读节流到 3 秒；FID 只轮询界面使用的 20 个字段，息屏或卡片不可见时跳过整表读取。
- **样式编辑**：样式写入改为单线程串行队列，面板缓存加锁并支持即时回刷，避免快速连点写坏临时文件。
- **歌词排版**：大窗歌词当前句完整折行显示，上下句只放完整句块；当前句超出可视高度时自动缩小字号，避免重叠与截断。
- **看门狗与进程判活**：热循环改用 shell 内建读取 cmdline/uptime，减少 fork；主进程精确匹配；日志裁剪、手势/卡片巡检降频到稳态兜底。
- **稳定性修复**：helper 导航拉起与退出清理 `logcat` 并等待后台进程完成启动；修复熄火保活入口竞态；分块写文件增加字节数/sha256 校验与原子替换；清理死代码。
- 构建验证：JDK 17，`testReleaseUnitTest assembleRelease` **BUILD SUCCESSFUL**；**193 tests / 0 failures / 0 errors / 2 skipped**；`lintDebug` 通过；APK `versionCode=2700`、`versionName=1.5.7`；公开证书 SHA-256 与旧公开包一致；本轮仅静态核对不装车。

## 1.5.6.2 设置页三标签 / 熄火保活 / 自动点击弹窗

- 主界面改为 手势 / 仪表 / 设置 三标签；设置页第一行两列（ADB 权限授权｜打开 ADB 调试），下方维护卡（日志/压制小迪/BYD 日志）与熄火保活卡整宽顺排。
- 「打开 ADB 调试」按多媒体版本分流原生设置页；ADB 授权文案「一键获取ADB」，手动授权走 `connectForAuthorization`（`abortOnUnauthorised=false`）。
- 熄火功能保活：ACC OFF 时主进程持 `PARTIAL_WAKE_LOCK`，经 adblib(uid2000) 每 20s `service call power 9`（wakeUp）、每 10s `service call power 37 null`（压背光）、每 30s 补 Wi-Fi/定位；不静默降级 LocalChannel。
- 自动点击弹窗：仅白名单两类弹窗（开机「智能领航设置成功」提示 + 远程导航推送弹窗）点「确定」，首击 100ms + 重试 100ms、单点 (330,308)、最多 5 次；关闭开关即停探测。
- 进程身份 `com.byd.autovideo` 同步到看门狗/native/adblib 判活；新增压制小迪开关（`readfd.dex`）与 BYD 诊断日志加固（`byd-log-toggle.sh`）。
- 修复：adblib drain 200ms 截断慢命令、AdbKeepAlive 空闲重连假失败、`stopNavWatch` 精确匹配 `^ls-nav$`、`CardActivity` 熄屏自愈判定回退 app 上下文、清理死代码。
- 验证：JDK 17，`testReleaseUnitTest assembleRelease` **BUILD SUCCESSFUL**；**178 tests / 0 failures / 0 errors / 2 skipped**；`lintDebug` 通过；`versionCode=2699`、`versionName=1.5.6.2`。

## 1.5.4.46 恢复链节拍收口（历史）

- 恢复链节拍按状态分档：TICK 快速窗 15s、常态 30s、丢失 10s；看门狗 60s 闸门；卡片心跳新鲜时跳过 heal。
- `CardActivity` 复用歌词区 `Rect`，降低每帧分配。
- 保留 1.5.4.6 的 `FeatureGate` 全关门控、导航 `amapsig` 早信号、小窗歌词静态帧停绘、QQ/酷狗歌词候选回退。
- 全关后停止对应卡片窗口、监听、轮询、线程、网络与歌词请求；重开后恢复。跨进程卡片 flag 继续供 `:guard` 与 shell 看门狗使用。
- 歌词主源先行 1.8s，超时或未命中再启动三源对冲；总预算 9s；只有四源都干净返回“没有这首歌”才写 24h 负缓存。
- 导航优先使用 helper 从 `AmapService` 日志提取的 `mIsBYDMapNaving` 早信号；信号失效才进入像素兜底。
- 小窗歌词行号/文本未变化时不再重绘静态层；QQ/酷狗按同名且时长差 ≤1.5s 回退候选，修复《壁上观》等被首选无词版本误杀的问题。
- 验证：JDK 17，`testReleaseUnitTest assembleRelease` **BUILD SUCCESSFUL**；**164 tests / 0 failures / 0 errors**；`versionCode=2698`、`versionName=1.5.4.46`。

## 1.5.3 三指空调与深浅跟随


- 空调控制由双指改为三指：左右滑=风量，上下滑=温度；1/2/4 指不参与，2 指恢复透传。
- `finger-touch` 只在三指时截断物理触摸并发质心采样；`AcFeature` 只在 `C,3` 亮 HUD，`GestureEngine` 只接受 3 指。
- 主界面与仪表卡片跟随车机系统 `uiMode` 切换深/浅色；空调 HUD 固定 DiLink 5 原厂深灰。
- `AcFeature` 增加对象锁 + helper `flock` 单实例锁，避免 adblib 超时重试拉起多个 `ls-finger-touch`。
- 验证：`assembleRelease` **BUILD SUCCESSFUL**；手势单测通过；`versionCode=2696`、`versionName=1.5.3`。

## 1.5.2 全关即停修复（历史）

- 卡片总开关新增跨进程 flag：私有 `filesDir/ls_card_any.flag`，公共 `/sdcard/clusterlab_card_any.txt`；`:guard` 与 shell 看门狗都读它。
- 全关后 `ClusterCardKeeper.heal()` 直接跳过；shell 看门狗 `ensure_card()` 在 `flag=0` 时不再 `am start-activity`，不再反复拉起空 `CardActivity`。
- 卡片总开关与 5 个元素开关改为 `commit()` 同步落盘；进程切开关后被杀也不会把全关回滚成开。
- 重开任一卡片功能：flag 变 1，`:guard` 与看门狗恢复卡片。
- 构建验证：`testReleaseUnitTest assembleRelease` **BUILD SUCCESSFUL**；159 tests / 0 failures / 0 errors / 2 skipped。

## 1.5.1.3 胎压优先迪加

- 四轮优先读迪加本地 HTTP `127.0.0.1:8988/api/getVal`；启动后给 5 秒完整四轮返回窗口，四轮全部有效即锁定为唯一数据源。
- 锁定后原生 FID/instrument 胎压映射不再写入四轮；迪加临时失败保留最后一次迪加值，不回退映射。
- 5 秒内没有完整四轮才允许原生映射写入；迪加稍后返回完整四轮会立即切回并锁定。半套数据不锁定。
- 4 轮并发、单条 800ms 超时、2 秒节拍；兼容 kPa 与 bar（2.45 → 245 kPa）。
- Manifest 已有 `INTERNET` 与 `usesCleartextTraffic="true"`，无新增权限。

## 1.5.1.2 胎压降级

- 原生 instrument 四轮不全/异常时，从迪加本地 HTTP `127.0.0.1:8988/api/getVal` 补缺失轮位；四轮原生都有效时不请求迪加。
- 4 轮并发，成功 5s 刷新、失败 15s 退避；迪加未装、8988 未开、超时或返回失败时静默保持原生值。
- Manifest 已有 `INTERNET` 与 `usesCleartextTraffic="true"`，无新增权限。

## 1.5.1.1 修复

- 手动「一键启动 / 修复」改走 `AdbLibChannel.connectForAuthorization()`：adblib 以 `abortOnUnauthorised=false` 在第二次 AUTH 发送 `AUTH_RSAPUBLICKEY`，车机才会弹「允许 USB 调试吗」。
- 授权连接保持到用户点「允许」或 60s 超时；成功后可拿 uid 2000 shell。
- 开机静默探测去掉未写入的 `adb_trusted` 门槛：已信任 key 可自动连接；未信任时静默失败，不弹 RSA。
- `AUTO_AUTH_ENABLED` 保持关闭，避免重复弹窗。

## 1.5.1 修复

- 仪表媒体恢复：启动后循环重绑通知监听，`ClusterCardKeeper` 的媒体修复节拍缩短到 2 分钟。
- 歌词冷启动：繁体歌名归一化为简体再搜，清掉旧版误写的 `.lrc.miss` 负缓存。
- 空调 HUD：固定原厂深灰，不跟随系统日/夜模式。

## 构建

要求 JDK 17（不要用 JDK 21 直接跑 AGP 8.1.4）：

```bash
cd source
export JAVA_HOME=$(/usr/libexec/java_home -v 17)
export LS_PUBLIC_STORE_FILE=/path/to/lingshou-public-release.jks
export LS_PUBLIC_STORE_PASSWORD=...
export LS_PUBLIC_KEY_ALIAS=lingshou-public
export LS_PUBLIC_KEY_PASSWORD=...
./tools/build.sh clean testReleaseUnitTest assembleRelease
```

产物：`app/build/outputs/apk/release/app-release.apk`。

公开源码不提供签名私钥；release 构建必须由发布环境注入 keystore。仓库中的
`app/src/main/assets/ls-helper.apk` 与 `finger-touch` 是运行时资源，不是签名材料。

## 目录

```text
app/src/main/java/com/byd/ls/
├── ProcessIdentity.kt  进程身份：运行时 com.byd.ls / 白名单 com.byd.autovideo
├── config/       GesturePrefs
├── service/      手势、边缘层、无障碍自愈、:guard 守护、卡片巡检、熄火保活、自动点击弹窗
├── shell/        adblib 通道、密钥、一键启动、看门狗安装、BydDirect、压制小迪、BYD 日志
├── receiver/     BootReceiver / RestartReceiver / LocalActionReceiver / HeartbeatReceiver
├── guard/        native 双进程守护
├── ui/           主界面（三标签）与「打开 ADB 调试」入口
├── cluster/      仪表卡片
├── helper/       helper FID 表源文件（预编译产物为 assets/ls-helper.apk）
└── util/         LsLog
app/src/main/cpp/ lsguard.cpp
assets/           ls-watchdog.sh、ls-helper.apk、finger-touch、readfd.dex、byd-log-toggle.sh
helper-native/    finger-touch 源码与构建说明
tools/            构建脚本
```

## 许可协议

本源码快照采用 **PolyForm Noncommercial License 1.0.0**，仅允许非商业用途；禁止销售、付费分发、商业产品/服务集成。商业使用需另行取得作者书面授权。完整条款见仓库根目录 [LICENSE](../LICENSE)。

