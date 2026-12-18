# 变更记录

> 按版本看「做了什么 / 遇到什么坑 / 怎么收口」，见 [`VERSION_HISTORY.md`](VERSION_HISTORY.md)；本文件保留完整发布记录。

## 1.5.9（versionCode 2702，2026-12-18）

- **版本**：`versionCode 2702` / `versionName 1.5.9`；包名 `com.byd.ls`，独立公开 release 签名。公开 code 2702 保证已装 1.5.8 / 2701 及更早公开版可直接覆盖升级。
- **车辆信息卡片**：仪表页右列原「油耗卡片」+「胎压卡片」合并为一张「车辆信息卡片」，新增卡片总开关；综合油耗、本次油耗、本次电耗、胎压、状态文字各自独立开关。
- **状态元素**：新增「状态元素（油耗/胎压/状态文字 的颜色·大小·粗细·描边）」统一入口；状态文字与油耗/胎压解耦，单独关闭状态不影响油耗与胎压。
- **回收强度**：接入 `Setting.SET_DR_ENERGY_FB`、`OPERATION_MODE`、`INSTRUMENT_MODE` 三路候选，按顺序取首个有效值，状态行显示「回收标准 / 回收较大」；回收值变化会触发静态层重建。
- **自适应熄火保活**：ACC OFF 后按 20s→60s→120s 退避唤醒；网络恢复即拉活，装了 Tailscale（`com.tailscale.ipn`）时等待 `tun0` 在线，未安装则只按网络状态放宽；去掉强制开 Wi-Fi/定位。设置页「熄火功能保活」改为「熄火保活」。
- **设置页 UI**：状态卡片标题改为「车辆信息卡片」；油耗上下移动按钮移到文字下方左对齐；修复熄火保活开关被裁切、与上方开关不对齐。
- **构建/验证**：JDK 17，`testReleaseUnitTest` **BUILD SUCCESSFUL**；**194 tests / 0 failures / 0 errors / 2 skipped**；`lintDebug` 通过；`clean assembleRelease` 通过；APK 1,635,979 B，sha256 `db65cc6fe3a69f8868773c7b14551d19ec71552fa7cff771eabd57e41624541a`；公开证书 SHA-256 校验与旧公开包一致；aapt2 静态核对 `versionCode=2702`、`versionName=1.5.9`。
- **未装车说明**：本轮仅单测 + lint + aapt2 静态核对，不装车；实车使用需自行确认 ADB 授权与权限行为。
- **产物**：`apk/lingshou-1.5.9.apk`；历史 `v1.5.8`、`v1.5.7`、`v1.5.6.2`、`v1.5.4.46`、`v1.5.4.6`、`v1.5.3` 的 tag、Release 与 APK 保留。

## 1.5.8（versionCode 2701，2026-12-18）

- **版本**：`versionCode 2701` / `versionName 1.5.8`；包名 `com.byd.ls`，独立公开 release 签名。公开 code 2701 保证已装 1.5.7 / 2700 及更早公开版可直接覆盖升级。
- **进程身份**：实际运行主进程名回到 `com.byd.ls`，与包名一致；`<application android:process="com.byd.autovideo">` 保留为 `applicationInfo.processName`，只用于 quickboot `AccOffWhite` 白名单匹配。所有组件显式 `android:process="com.byd.ls"`，`:guard` 仍为 `com.byd.ls:guard`。
- **判活同步**：看门狗 `MAIN_PROC`、native `lsguard` 判活、adblib `mainPids`、helper `--navwatch` 全部改按 `com.byd.ls`；去掉 16 字符 comm 截断的 15 字符前缀兜底。
- **升级兼容**：从 1.5.7 及更早版本覆盖安装后，App 首次启动按脚本 sha256 自动替换旧看门狗；旧脚本只会尝试拉起、不会强杀新进程。
- **构建/验证**：JDK 17，`testReleaseUnitTest assembleRelease` **BUILD SUCCESSFUL**；**193 tests / 0 failures / 0 errors / 2 skipped**；`lintDebug` 通过；APK 1,631,887 B，sha256 `d7bf8331aa84487b66fc740bac549e46ad7adb065df5cdf4481e78a7b933611c`；公开证书 SHA-256 校验与旧公开包一致；aapt2 静态核对 `versionCode=2701`、`versionName=1.5.8`、各组件 `process=com.byd.ls`、application `process=com.byd.autovideo`。
- **未装车说明**：本轮仅单测 + lint + aapt2 静态核对，不装车；实车使用需自行确认 ADB 授权与权限行为。
- **产物**：`apk/lingshou-1.5.8.apk`；历史 `v1.5.7`、`v1.5.6.2`、`v1.5.4.46`、`v1.5.4.6`、`v1.5.3` 的 tag、Release 与 APK 保留。

## 1.5.7（versionCode 2700，2026-12-18）

- **版本**：`versionCode 2700` / `versionName 1.5.7`；包名 `com.byd.ls`，独立公开 release 签名。公开 code 2700 保证已装 1.5.6.2 / 2699 及更早公开版可直接覆盖升级。
- **性能**：卡片静止态仅在显示数据变化时重绘；息屏/不可见暂停刷新与重绘；车辆数据刷新改常驻单线程，油耗/电耗直读节流到 3 秒；FID 仅轮询 20 个显示字段并跳过不可见期整表读取；看门狗热循环改内建读取，日志/手势/卡片巡检降频；样式写入串行化。
- **歌词排版**：大窗当前句完整折行显示，上下句仅保留完整句块，当前句超高自动缩小字号。
- **稳定性修复**：helper 导航拉起/退出清理 `logcat` 并等待后台进程完成启动；熄火保活入口竞态修复与背光巡检 20s；pid cmdline 读取优化；分块写文件增加字节数/sha256 校验与原子替换；清理死代码。
- **构建/验证**：JDK 17，`testReleaseUnitTest assembleRelease` **BUILD SUCCESSFUL**；**193 tests / 0 failures / 0 errors / 2 skipped**；`lintDebug` 通过；APK 1,631,971 B，sha256 `171e169baf6f3d2973ab08b8bc2f350765b512a06c098823e87df85fd339b22d`；公开证书 SHA-256 校验与旧公开包一致；aapt2 静态核对 `versionCode=2700`、`versionName=1.5.7`、主进程 `com.byd.autovideo`。
- **未装车说明**：本轮仅单测 + lint + aapt2 静态核对，不装车；实车使用需自行确认 ADB 授权与权限行为。
- **产物**：`apk/lingshou-1.5.7.apk`；历史 `v1.5.6.2`、`v1.5.4.46`、`v1.5.4.6`、`v1.5.3` 的 tag、Release 与 APK 保留。

## 1.5.6.2（versionCode 2699，2026-12-17）

- **版本**：`versionCode 2699` / `versionName 1.5.6.2`；包名 `com.byd.ls`，独立公开 release 签名。公开 code 2699 保证已装 `1.5.4.46` / 2698 及更早公开版可直接覆盖升级。
- **设置页三标签**：主界面改为 手势 / 仪表 / 设置 三标签。手势页保留核心开关、边缘宽度、灵敏度、投屏开关、运行状态、自动点击弹窗；仪表页左列仪表卡片/音乐、右列油耗/胎压；设置页第一行两列（ADB 权限授权｜打开 ADB 调试），下方维护卡（日志 / 压制小迪 / BYD 日志）与熄火保活卡整宽顺排，不留空白列。
- **打开 ADB 调试**：新增原生入口，按多媒体版本号分流：旧固件直达 `ADBSettingsActivity`，新固件走 `LogControlAndTestToolsActivity`；无法判定时按旧固件处理。ADB 授权文案统一为「一键获取ADB」，手动授权走 `connectForAuthorization`（`abortOnUnauthorised=false`）。
- **熄火功能保活**：ACC OFF 时主进程持 `PARTIAL_WAKE_LOCK`，每 20s 经 adblib(uid2000) 调 `service call power 9`（`wakeUp`，WAKE_REASON_ACCON=9），每 10s 调 `service call power 37 null` 压回背光，每 30s 补 `svc wifi enable` + `location_mode 3`；不静默降级 LocalChannel，失败只记日志并下轮重试，以 BootKeeper 实车验证节奏为准。
- **自动点击弹窗**：白名单只认开机「智能领航设置成功」提示与远程导航推送弹窗，点「确定」；首击延迟 100ms + 重试间隔 100ms、单点 (330,308)、最多 5 次，节点点击优先、手势兜底；手势页右列底部开关，关闭即停止探测并释放轮询/无障碍监听。
- **进程身份与守护**：主进程按 `com.byd.autovideo` 运行（`ProcessIdentity`，包名仍为 `com.byd.ls`），`ls-watchdog.sh`、`lsguard.cpp`、`adblib` 判活改为按主进程 cmdline/uid 识别，避开 `:guard` 与旧同名进程；看门狗同步加固停止/拉起逻辑。
- **维护能力**：新增「压制小迪」开关（`XiaodiSwitch` + `readfd.dex`，开机/亮屏保持 STOP，关闭恢复）；新增 BYD 诊断日志加固 `BydLogSwitch` + `byd-log-toggle.sh`（开机/亮屏重放状态，属性/txt 双写，设置页开关）。
- **稳定性修复（1.5.6.1/1.5.6.2）**：adblib `drain` 200ms 截断慢命令修复（超时读尽、pendingClose 收尾）；`AdbKeepAlive` 空闲重连不再假探活失败/白等 2 秒；`stopNavWatch` 的 pkill 改精确匹配 `^ls-nav$` 避免误杀自身 shell；`CardActivity.scheduleSelfHeal` 熄屏判定用 `ClusterExec.ctx()` 回退，避免熄屏销毁后跳过判定；清理 `ClusterCardKeeper.resetForTest()` 死代码；`A11yHealer` 去除不可达旧分支；修复导出面。
- **构建/验证**：JDK 17，`testReleaseUnitTest` / `assembleRelease` **BUILD SUCCESSFUL**；**178 tests / 0 failures / 0 errors / 2 skipped**；`lintDebug` 通过；APK 1,580,217 B，sha256 `8cc4221e7f21dac7de5647be4b0b5106e8477e3c4f0424c1498eb1629b232751`；公开证书 SHA-256 校验与旧公开包一致（`3920e540…`）；aapt2 静态核对 `versionCode=2699`、`versionName=1.5.6.2`、主进程 `com.byd.autovideo`。
- **未装车说明**：本轮仅单测 + lint + aapt2 静态核对，不装车；实车使用需自行确认 ADB 授权与权限行为。
- **产物**：`apk/lingshou-1.5.6.2.apk`；历史 `v1.5.4.46`、`v1.5.4.6`、`v1.5.3` 的 tag、Release 与 APK 保留。

## 1.5.4.46（versionCode 2698，2026-11-29）

- **版本**：`versionCode 2698` / `versionName 1.5.4.46`；包名 `com.byd.ls`，使用独立公开 release 签名。公开 code 2698 保证已装 1.5.4.6 / 2697 可直接覆盖升级。
- **功能同步**：同步 1.5.4.46 恢复链节拍收口，TICK 快速窗 15s、常态 30s、丢失 10s；看门狗 60s 闸门；卡片心跳新鲜时跳过 heal；`CardActivity` 复用歌词 `Rect`，减少每帧分配。
- **保留能力**：全关门控、导航 `amapsig` 早信号、小窗歌词静态帧停绘、QQ/酷狗歌词候选回退仍完整保留。
- **构建/验证**：JDK 17，`testReleaseUnitTest assembleRelease` **BUILD SUCCESSFUL**；**164 tests / 0 failures / 0 errors**；APK 1,522,254 B，sha256 `cb166aab09cfc095bc295a497b81732d06747243e3516519d7c9fda8a495d2d8`；公开证书校验通过。
- **产物**：`apk/lingshou-1.5.4.46.apk`；历史 `v1.5.4.6`、`v1.5.3` 的 tag、Release 与 APK 保留。

## 1.5.4.6（versionCode 2697，2026-11-26）

- **版本**：`versionCode 2697` / `versionName 1.5.4.6`；包名 `com.byd.ls`，使用独立公开 release 签名。公开 code 2697 保证已装 1.5.3 / 2696 可直接覆盖升级；显示版本对齐 1.5.4.6。
- **功能同步**：将 1.5.3beta1/beta2 至 1.5.4.6 的公开可同步改动合入公开源码，包括完整全关门控、导航早信号、小窗歌词静态帧停绘、歌词候选回退。
- **全关门控**：新增 `FeatureGate`；卡片/油耗/胎压/音乐关闭后停止对应窗口、监听、轮询、线程、网络与歌词请求；重开后恢复。跨进程卡片 flag 继续供 `:guard` 与 shell 看门狗使用。
- **歌词策略**：主源网易云先行 1.8s，超时或未命中再启动 QQ/酷狗/酷我三源对冲；总预算 9s。只有四源都干净返回“没有这首歌”才写 24h 负缓存；音乐关闭立即断开在途请求并作废旧 generation。
- **导航**：helper 从 `AmapService` 日志提取 `mIsBYDMapNaving` 早信号，`NavState` 优先按 `/data/local/tmp/.nav_sig` 切换；信号失效才进入像素兜底，减少每秒截屏。移除旧 `NavReceiver` 广播路径。
- **小窗歌词**：行号与文本未变化时不再重绘静态层，减少静止帧 CPU 与整层重建。
- **歌词候选回退**：QQ/酷狗首选候选无词时，按同名且时长差 ≤1.5s 继续尝试其他候选，修复《壁上观》等因歌手别名/首选版本无词被误杀的问题。
- **构建/验证**：JDK 17，`testReleaseUnitTest assembleRelease` **BUILD SUCCESSFUL**；**160 tests / 0 failures / 0 errors / 2 skipped**；APK 1,545,771 B，sha256 `a780f52120d6210cde7f2a0189000f6bf214aebfc3c1973e79ab4c6769385dcc`。
- **产物**：`apk/lingshou-1.5.4.6.apk`。
- **历史版本**：`v1.5.2`、`v1.5.3` 的 tag、Release 与 APK 保留，只增不删。

## 1.5.3（versionCode 2696，2026-11-23）


- 空调手势由双指改为三指：三指左右滑=风量，上下滑=温度；1/2/4 指不参与，2 指恢复透传。
- `finger-touch` 只在三指时截断物理触摸并发质心采样；`AcFeature` 只在 `C,3` 亮 HUD，`GestureEngine` 只接受 3 指。
- 主界面与仪表卡片跟随车机系统 `uiMode` 切换深/浅色；空调 HUD 固定原厂深灰。
- `AcFeature` 增加对象锁 + helper `flock` 单实例锁，避免 adblib 重试拉起两个 `ls-finger-touch`。
- 构建验证：JDK 17，`assembleRelease` **BUILD SUCCESSFUL**；手势单测 17/17 通过；`versionCode=2696`、`versionName=1.5.3`。
- 产物：`apk/lingshou-1.5.3.apk`，**1,532,943 B**，sha256 `ff50272f29613564373e08be77a6bb464ca0b7e398feb8c20f4a36052356ba85`。

## 1.5.2（versionCode 2695，2026-11-23）

- “全关即停”修复：卡片总开关新增跨进程 flag，私有 `ls_card_any.flag` + 公共 `/sdcard/clusterlab_card_any.txt`。
- `ClusterCardKeeper.heal()` 全关时直接跳过；shell 看门狗 `ensure_card()` 在 `flag=0` 时不再拉空 `CardActivity`。
- 卡片总开关与 5 个元素开关改为 `commit()` 同步落盘；切完全关后进程被杀，重启不会回滚成开。
- 重开任一卡片功能写 flag=1，`:guard` 与看门狗恢复卡片；全关保持无 CardActivity 窗口。
- 构建验证：JDK 17，`testReleaseUnitTest assembleRelease` **BUILD SUCCESSFUL**；**159 tests / 0 failures / 0 errors / 2 skipped**（新增 `CardFlagDiskTest` 5 项）。
- 产物：`apk/lingshou-1.5.2.apk`，**1,532,963 B**，sha256 `3420d2facf48ae6f5b209e39840486df811f233f888a959e5f246c7c4eb2fa70`。

## 1.5.1.3（versionCode 2694，2026-11-23）

- 四轮胎压改为**迪加优先、单一数据源**：迪加本地 HTTP `127.0.0.1:8988/api/getVal` 读取左前/右前/左后/右后四个轮位。
- 启动后给迪加 5 秒完整四轮返回窗口；四轮全部有效即锁定，此后原生 FID/instrument 映射不再写四轮，迪加临时失败保留最后一次迪加值，不回退映射。
- 5 秒内没有完整四轮才允许原生映射表写入；迪加稍后返回完整四轮会立即切回并锁定。半套数据不锁定，避免另外三轮长期空着。
- 四条并发、单条连接/读取 800ms、2 秒节拍；兼容 kPa 与 bar（<10 视为 bar，×100）。
- 冷启动不再从旧快照恢复胎压，避免开机先亮旧映射错值；油耗/电耗快照恢复不变。
- 构建验证：JDK 17，`testReleaseUnitTest assembleRelease` **BUILD SUCCESSFUL**；**154 tests / 0 failures / 0 errors / 2 skipped**（新增 `TyreSourceTest` 2 项）。
- 产物：`apk/lingshou-1.5.1.3.apk`，**1,532,823 B**，sha256 `8c9fdac171a7bbb9bd379fb1c2bbcff30a43d8b4e7619685a359ffae4ce88f67`。

## 许可变更（2026-11-22）

- 公开仓改为 **PolyForm Noncommercial License 1.0.0**：允许个人学习、研究、测试等非商业用途；禁止销售、付费分发、商业产品/服务集成。
- 商业使用需另行取得作者书面授权；完整条款见 `LICENSE`。
- 本次许可变更不改变当时 1.5.1.2 APK 内容，该包 SHA-256 仍为 `74bdc7bc47e639c66b71a00e2148a2c50e739b2e277a14d50edec98623be5765`。

## 1.5.1.2（versionCode 2693，2026-11-22）

- 新增公开版胎压降级：其他 BYD 车型原生 instrument 四轮 ID 不匹配、读数缺失或出现 4094 等异常值时，从迪加本地 HTTP `127.0.0.1:8988/api/getVal` 补缺失轮位。
- 原生四轮都有效时不请求迪加；迪加只补缺，不覆盖正常原生值，避免影响本车/正常车型。
- 4 轮并发请求，成功 5 秒刷新、失败 15 秒退避；迪加未装、8988 未启动、超时、参数名不匹配或返回失败时静默保持原生值，不阻断启动和刷新。
- 构建验证：JDK 17，`testReleaseUnitTest assembleRelease` **BUILD SUCCESSFUL**；152 个单测，0 失败 / 0 错误（2 跳过）。
- 产物：`apk/lingshou-1.5.1.2.apk`，**1,532,827 B**，sha256 `74bdc7bc47e639c66b71a00e2148a2c50e739b2e277a14d50edec98623be5765`。

## 1.5.1.1（versionCode 2692，2026-11-22）

- 修复新车机 ADB 授权不弹窗：手动「一键启动 / 修复」改走 adblib `abortOnUnauthorised=false`，第二次 AUTH 真正发送 `AUTH_RSAPUBLICKEY`，adbd 才会显示「允许 USB 调试吗」；此前静默路径会在发公钥前主动终止，所以车机一直不弹框。
- 授权成功后可用 uid 2000 shell；首次使用需点一次「一键启动 / 修复」并在车机屏幕点「允许」。
- 开机静默探测去掉从未写入的 `adb_trusted` 门槛：已信任 key 的机器可自动连接；未信任时只静默失败，不弹 RSA。
- `AUTO_AUTH_ENABLED` 仍为 false，避免开机/心跳重复弹窗。
- 版本 `2692` / `1.5.1.1`，独立公开 release 证书。
- 构建验证：JDK 17，`testReleaseUnitTest assembleRelease` **BUILD SUCCESSFUL**；152 个单测，0 失败 / 0 错误（2 跳过）。
- 产物：`apk/lingshou-1.5.1.1.apk`，**1,528,727 B**，sha256 `99046a10c92d7fe24682d7ee18c4b93f1ec44f07a632ab403bd787c0ea22d23b`。

## 1.5.1（versionCode 2691，2026-11-21）

- 公开正式版，包名 `com.byd.ls`，独立公开 release 证书签名。
- 仪表媒体恢复：车机休眠/重启后主动重绑通知监听，媒体修复节拍从 10 分钟缩短到 2 分钟，封面与歌词不再长时间空白。
- 歌词冷启动：繁体歌名按简体候选重试，清掉旧版误写的歌词负缓存，Apple Music 等繁体曲名也能命中。
- 双指空调 HUD：固定原厂深灰配色，不再跟随系统日/夜模式变色。
- 保留 `WAKE_LOCK`、`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 权限。
- 清理旧 tag、旧 Release 和旧 APK，只保留当前版本。

## 1.5-public（versionCode 2690，2026-11-21）

- 首次公开版：包名 `com.byd.ls`，独立 release 证书签名；恢复保活权限。
