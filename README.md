# 灵手 · 灵手仓库（公开版）

> **非商业许可**：本仓库采用 **PolyForm Noncommercial License 1.0.0**，仅允许个人学习、研究、测试等非商业用途；禁止销售、付费分发、商业产品/服务集成。商业使用需另行取得作者书面授权。完整条款见 [LICENSE](LICENSE)。

DiLink 4.0（Android 10）车机应用：主屏全屏手势 + 仪表屏自绘卡片（车辆信息/歌词）+ 三指空调控制。
单 APK，不改系统 App，不依赖 root/Shizuku；特权操作走内置 adblib → `127.0.0.1:5555` 的 uid 2000 shell。

这是公开专用仓库，**历史 Release 只增不删**：

- 公开包：`com.byd.ls` / `versionCode 2702` / `versionName 1.5.9`
- 公开版使用独立 release 证书签名

> 首次安装直接安装 APK；已装 1.5.8 及更早公开版可直接升级到 1.5.9。

## 下载

- `apk/lingshou-1.5.9.apk` — 1.5.9 公开版
- `apk/lingshou-1.5.8.apk` — 1.5.8 历史版本（保留）
- `apk/lingshou-1.5.7.apk` — 1.5.7 历史版本（保留）
- `apk/lingshou-1.5.6.2.apk` — 1.5.6.2 历史版本（保留）
- `apk/lingshou-1.5.4.46.apk` — 1.5.4.46 历史版本（保留）
- `apk/lingshou-1.5.4.6.apk` — 1.5.4.6 历史版本（保留）
- `apk/lingshou-1.5.3.apk` — 1.5.3 历史版本（保留）
- `apk/SHA256SUMS.txt` — APK 校验值
- [`VERSION_HISTORY.md`](VERSION_HISTORY.md) — 公开版逐版变更与踩坑记录

| 项 | 值 |
|---|---|
| 包名 | `com.byd.ls` |
| versionCode / versionName | `2702` / `1.5.9` |
| 大小 | 1,635,979 B |
| SHA-256 | `db65cc6fe3a69f8868773c7b14551d19ec71552fa7cff771eabd57e41624541a` |
| 签名 | 独立公开 release 证书，证书 SHA-256 `3920e540903d9be162d43c534c5cb8d0fc7c611c07d5036fd6e0176661780843` |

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

- 主界面改为 **手势 / 仪表 / 设置** 三标签：手势页保留核心开关、边缘宽度、灵敏度、投屏开关、运行状态、自动点击弹窗；仪表页左列仪表卡片/音乐、右列油耗/胎压；设置页第一行两列（ADB 权限授权｜打开 ADB 调试），下方维护卡（日志 / 压制小迪 / BYD 日志）与熄火保活卡整宽顺排。
- **打开 ADB 调试**：新增原生入口，按多媒体版本分流（旧固件 `ADBSettingsActivity`，新固件 `LogControlAndTestToolsActivity`）；ADB 授权文案统一为「一键获取ADB」，手动授权走 `connectForAuthorization`（`abortOnUnauthorised=false`）。
- **熄火功能保活**：ACC OFF 时主进程持 `PARTIAL_WAKE_LOCK`，每 20s 经 adblib(uid2000) 调 `service call power 9`（`wakeUp`），每 10s 调 `service call power 37 null` 压回背光，每 30s 补 Wi-Fi/定位；不静默降级 LocalChannel。
- **自动点击弹窗**：白名单只认开机「智能领航设置成功」提示与远程导航推送弹窗，点「确定」（首击 100ms + 重试 100ms、单点 330,308、最多 5 次）；手势页右列底部开关，关闭即停止探测并释放性能。
- **进程身份与维护**：主进程名 `com.byd.autovideo`（包名仍 `com.byd.ls`），看门狗/native/ADB 判活同步适配；新增「压制小迪」开关与 BYD 诊断日志加固（开机/亮屏重放状态）。
- **稳定性修复**：adblib drain 200ms 截断慢命令修复；`AdbKeepAlive` 空闲重连假失败修复；`stopNavWatch` 精确匹配 `^ls-nav$`；`CardActivity` 熄屏自愈判定回退 app 上下文；清理死代码。
- 构建验证：JDK 17，`testReleaseUnitTest assembleRelease` **BUILD SUCCESSFUL**；**178 tests / 0 failures / 0 errors / 2 skipped**；`lintDebug` 通过；APK `versionCode=2699`、`versionName=1.5.6.2`；公开证书 SHA-256 与旧公开包一致；本轮仅静态核对不装车。

## 1.5.4.46 恢复链节拍收口（历史）

- 恢复链节拍按状态分档：TICK 快速窗 15s、常态 30s、丢失 10s；看门狗 60s 闸门；卡片心跳新鲜时跳过 heal，减少无效轮询。
- `CardActivity` 复用歌词区 `Rect`，避免每帧新建对象；恢复链与渲染链保持解耦。
- 保留 1.5.4.6 的全关门控、导航 `amapsig` 早信号、小窗歌词静态帧停绘、QQ/酷狗歌词候选回退。
- 构建验证：JDK 17，`testReleaseUnitTest assembleRelease` **BUILD SUCCESSFUL**；**164 tests / 0 failures / 0 errors**；APK `versionCode=2698`、`versionName=1.5.4.46`。

## 1.5.4.6 功能基线（历史）

- 完整同步主线 1.5.4.6 的功能与性能：`FeatureGate` 全关门控、导航 `amapsig` 早信号、小窗歌词静态帧停绘、歌词候选回退。
- 歌词加载改为主源先行 1.8s、超时三源对冲、总预算 9s；音乐关闭时立即取消在途请求并作废旧 generation。
- 导航识别改用 helper 从 `AmapService` 提取 `mIsBYDMapNaving` 早信号；信号失效才进入像素兜底，减少每秒截屏，小窗/大窗切换更快。
- 小窗歌词只在行号或文本变化时重绘，静止帧不再触发整层重建。
- QQ/酷狗歌词按“同名 + 同时长（±1.5s）”回退候选，首选版本无歌词时继续取可用版本，修复《壁上观》等被优选候选误杀的问题。
- 构建验证：JDK 17，`testReleaseUnitTest assembleRelease` **BUILD SUCCESSFUL**；**160 tests / 0 failures / 0 errors / 2 skipped**；APK `versionCode=2697`、`versionName=1.5.4.6`。

## 1.5.3 三指空调与深浅跟随


- 空调控制由双指改为三指：三指左右滑=风量，上下滑=温度；1/2/4 指不参与，2 指恢复透传，地图/图片双指缩放不再被空调截断。
- `finger-touch` 只在三指时截断物理触摸并发质心采样；`AcFeature` 只在 `C,3` 亮 HUD，`GestureEngine` 只接受 3 指。
- 主界面与仪表卡片继续跟随车机系统 `uiMode` 切换深/浅色；空调 HUD 固定 DiLink 5 原厂深灰，不随深浅模式变色。
- `AcFeature` 增加对象锁 + helper `flock` 单实例锁，避免 adblib 超时重试拉起两个 `ls-finger-touch`。
- 同一公开 release 签名，已装 1.5.2 可直接升级。
- 构建验证：JDK 17，`assembleRelease` **BUILD SUCCESSFUL**；手势单测通过；APK `versionCode=2696`、`versionName=1.5.3`。

## 1.5.2 全关即停修复（历史）

- 卡片总开关新增跨进程 flag：私有 `filesDir/ls_card_any.flag`，公共 `/sdcard/clusterlab_card_any.txt`；`:guard` 与 shell 看门狗都读它，不再依赖各自进程里的旧 SP 缓存。
- 全关后 `ClusterCardKeeper.heal()` 直接跳过；shell 看门狗 `ensure_card()` 在 `flag=0` 时不再执行 `am start-activity`，不再每 15s 反复拉起空 `CardActivity`。
- 卡片总开关与 5 个元素开关改为 `commit()` 同步落盘；切完全关后进程被杀，重启也不会把“全关”回滚成“开”。
- 重开任一卡片功能：flag 变 1，`:guard` 与看门狗恢复卡片；全关保持无 `CardActivity` 窗口。
- 同一公开 release 签名，已装 1.5.1.3 可直接升级。
- 构建验证：JDK 17，`testReleaseUnitTest assembleRelease` **BUILD SUCCESSFUL**；**159 tests / 0 failures / 0 errors / 2 skipped**（新增 `CardFlagDiskTest` 5 项）。

## 1.5.1.3 胎压优先迪加

- 四轮胎压优先从迪加本地 HTTP `127.0.0.1:8988` 的 `/api/getVal` 读取；启动后给迪加 5 秒完整四轮返回窗口。
- 迪加四轮全部有效即锁定为唯一数据源；此后原生 FID/instrument 的胎压映射不再写入四轮。迪加临时失败保留最后一次迪加值，不回退映射。
- 5 秒内迪加没有返回完整四轮值时，才允许原生映射表写入；迪加稍后返回完整四轮会立即切回并锁定。
- 迪加只返回 1–3 轮时不锁定，避免另外三轮长期空着；单位兼容 kPa，返回 bar 时自动 ×100。
- 全程只走本机回环，不增加公网流量；迪加未安装/8988 未启动时静默走原生映射，不影响启动。
- 同一公开 release 签名，已装 1.5.1.2 可直接升级。

## 1.5.1.2 胎压降级

- 其他 BYD 车型的原生 instrument 四轮 ID 与本车不一致、读数缺失或异常时，自动从迪加本地 HTTP `127.0.0.1:8988` 的 `/api/getVal` 补缺失轮位。
- 原生四轮都有效时不请求迪加；迪加只补缺，不覆盖正常原生值。
- 迪加未安装、8988 未启动、超时或返回失败时静默保持原生值，不影响启动和现有功能。
- 同一公开 release 签名，已装 1.5.1 / 1.5.1.1 可直接升级。

## 1.5.1.1 修复

- 修复新车机上「ADB 握手失败、车机不弹允许框」：手动「一键启动 / 修复」改走 adblib 的授权模式（`abortOnUnauthorised=false`），真正发送 `AUTH_RSAPUBLICKEY`，adbd 才会显示「允许 USB 调试吗」。
- 授权成功后即可拿到 uid 2000 shell；首次使用必须点一次「一键启动 / 修复」并在车机屏幕上点「允许」。
- 开机静默探测不再依赖从未写入的 `adb_trusted` 标记：已信任 key 的车机可自动连上；未信任时只静默失败，不会弹 RSA。
- 自动授权开关仍保持关闭，避免历史上的弹窗风暴。

## 1.5.1 修复

- 仪表媒体恢复：车机休眠/重启后主动重绑通知监听，缩短媒体修复节拍，封面与歌词不再长时间空白。
- 歌词冷启动：繁体歌名按简体候选重试，清掉旧版误写的歌词负缓存，Apple Music 等繁体曲名也能命中。
- 空调 HUD：固定原厂深灰配色，不再跟随系统日/夜模式变色。

## 功能与权限

- 公开版手势、仪表卡片、媒体、空调、无障碍、看门狗逻辑与历史公开版一致；1.5.1.1 的 ADB 授权修复、1.5.1.2 的胎压降级、1.5.1.3 的胎压优先迪加、1.5.2 的全关即停修复、1.5.3 的三指空调与 helper 单实例锁、1.5.4.6 的全关门控/导航早信号/歌词优化、1.5.4.46 的恢复链节拍收口、1.5.6.2 的设置页三标签/熄火保活/自动点击弹窗/进程身份均已包含在当前包。
- `LocalActionReceiver` 不导出，`RestartReceiver` 只接收 `com.byd.ls.action.RESTART`。
- 保留 `WAKE_LOCK`、`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`，保持与历史公开版一致，减少 OEM 后台策略差异。
- 一键获取 ADB 授权要求用户打开车机 ADB、确认 RSA；`WRITE_SECURE_SETTINGS`、`DUMP` 需要 ADB 授权后才能使用。

## 源码

`source/` 是公开版源码快照。构建要求：

```bash
cd source
export JAVA_HOME=$(/usr/libexec/java_home -v 17)
export LS_PUBLIC_STORE_FILE=/path/to/lingshou-public-release.jks
export LS_PUBLIC_STORE_PASSWORD=...
export LS_PUBLIC_KEY_ALIAS=lingshou-public
export LS_PUBLIC_KEY_PASSWORD=...
./tools/build.sh clean testReleaseUnitTest assembleRelease
```

公开源码需要自己的 release keystore；仓库不提供私钥。构建产物为
`app/build/outputs/apk/release/app-release.apk`。

## 目录

```text
apk/        公开包与 SHA256
source/     公开版 Gradle 工程
CHANGELOG.md
VERSION_HISTORY.md
```

## 许可协议

本项目采用 **PolyForm Noncommercial License 1.0.0**。这是 **source-available** 许可，不是 OSI 定义的开源许可。

- 允许：个人学习、研究、实验、测试、业余项目等非商业用途；非商业前提下可修改和分享。
- 禁止：销售、付费分发、商业产品/服务集成、企业商业运营等任何商业用途。
- 商业使用需另行取得作者书面授权。
- 分享或修改时需保留本许可证及 `Required Notice`。
- 第三方依赖、AndroidX、adblib 等仍按各自许可证使用。

完整条款以 [LICENSE](LICENSE) 为准。

