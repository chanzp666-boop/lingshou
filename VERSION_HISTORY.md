# 版本历史与踩坑记录（公开版）

> 本文只记录**公开仓**的版本线：`1.5-public`（2690）到当前 `1.5.9`（2702）。
>
> 逐版完整发布记录见 `CHANGELOG.md`；本文按版本补「做了什么 / 遇到什么坑 / 怎么收口」，方便升级和回溯。

## 0. 当前状态

| 项 | 值 |
|---|---|
| 当前公开版 | `1.5.9` / versionCode `2702` |
| 包名 | `com.byd.ls` |
| 签名 | 独立公开 release 证书，证书 SHA-256 `3920e540903d9be162d43c534c5cb8d0fc7c611c07d5036fd6e0176661780843` |
| 当前 APK | `apk/lingshou-1.5.9.apk`，1,635,979 B |
| SHA-256 | `db65cc6fe3a69f8868773c7b14551d19ec71552fa7cff771eabd57e41624541a` |
| 升级 | 已装 `1.5.8` / 2701 及更早公开版可直接覆盖升级 |
| 许可 | PolyForm Noncommercial License 1.0.0；仅限非商业使用 |

---

## 一、公开版逐版记录

| 版本 | code | 日期 | 做了什么 | 坑 / 收口 |
|---|---:|---|---|---|
| 1.5.9 | 2702 | 2026-12-18 | 车辆信息卡片（油耗+胎压合并，总开关）；状态元素独立开关与统一样式入口；回收强度显示（三路候选取首个有效值）；自适应熄火保活（20/60/120s 退避、网络恢复拉活、Tailscale `tun0` 可选等待）；设置页标题与按钮对齐修复 | 全关仍写 flag=0，不拉空卡片；状态文字与油耗/胎压解耦但共用总开关；回收 0 是有效值不能用 liveCode 吃掉；没装 Tailscale 的机器只按网络状态放宽。194 tests / 0 failures / 0 errors / 2 skipped；lint 通过；仅静态核对不装车 |
| 1.5.8 | 2701 | 2026-12-18 | 进程身份优化：运行时主进程回到 `com.byd.ls`，applicationInfo.processName 保留 `com.byd.autovideo` 走 AccOffWhite 白名单；全部组件显式 process；看门狗/native/adblib/helper 判活同步；去掉 15 字符前缀兜底 | 升级后旧看门狗按旧名判活，只会拉起不会强杀；App 启动按 sha256 自动替换。193 tests / 0 failures / 0 errors / 2 skipped；lint 通过；仅静态核对不装车 |
| 1.5.7 | 2700 | 2026-12-18 | 卡片静止态按数据显示变化重绘 / 息屏不可见暂停；车辆数据常驻单线程 + 3s 油耗节流；FID 20 字段白名单 + 不可见跳过；看门狗热循环内建读取 + 巡检降频；样式写队列串行化；歌词当前句完整折行/超高缩字号；helper 导航拉起与 logcat 清理；熄火保活竞态修复；分块写文件校验加固 | 193 tests / 0 failures / 0 errors / 2 skipped；lint 通过；仅静态核对不装车 |
| 1.5.6.2 | 2699 | 2026-12-17 | 设置页三标签（手势/仪表/设置）；打开 ADB 调试原生入口按多媒体版本分流；熄火功能保活（adblib uid2000 `service call power 9/37`）；自动点击弹窗（首击 100ms+重试 100ms、单点 330,308）；进程身份 `com.byd.autovideo`；压制小迪与 BYD 日志加固；adblib drain/AdbKeepAlive/stopNavWatch/CardHeal 修复 | UI：设置页第一行 ADB 授权｜打开 ADB 调试两列，下方维护卡与熄火保活卡整宽；ADB 手动授权路径 `connectForAuthorization`；178 tests / 0 failures / 0 errors / 2 skipped；lint 通过；仅静态核对不装车 |
| 1.5.4.46 | 2698 | 2026-11-29 | 恢复链节拍收口：TICK 快速窗 15s、常态 30s、丢失 10s；看门狗 60s 闸门；卡片心跳新鲜时跳过 heal；`CardActivity` 复用歌词区 `Rect` | 旧逻辑 TICK/心跳/看门狗会重复 heal，卡片心跳还新鲜时也扫。164 tests / 0 failures / 0 errors |
| 1.5.4.6 | 2697 | 2026-11-26 | 同步 1.5.4.6 功能：`FeatureGate` 全关门控、导航 `amapsig` 早信号、小窗歌词静态帧停绘、QQ/酷狗候选回退、歌词主源 1.8s + 三源对冲 9s 总预算 | ADB 手动授权走 `connectForAuthorization`；160 tests / 0 failures / 0 errors / 2 skipped |
| 1.5.3 | 2696 | 2026-11-23 | 空调由双指改三指：三指左右风量、上下温度；1/2/4 指不参与，2 指透传；HUD 固定原厂深灰；helper 单实例锁 | 双指地图/图片缩放被空调截断；`ShellManager.exec` 超时重试会重复拉起 `ls-finger-touch`，必须 `flock` + 对象锁 |
| 1.5.2 | 2695 | 2026-11-23 | 全关即停：卡片总开关与 5 个元素开关改 `commit()`；跨进程 `ls_card_any.flag` + `/sdcard/clusterlab_card_any.txt`；`:guard` 与 shell 看门狗读 flag | `:guard` 旧 SP 缓存会让全关后仍每 15s 拉空 `CardActivity`；只改内存 `apply()` 时进程被杀会把全关回滚成开 |
| 1.5.1.3 | 2694 | 2026-11-23 | 胎压改为迪加优先、单一数据源：`127.0.0.1:8988/api/getVal` 四轮全部有效就锁定；5s 内无完整四轮才允许原生映射；冷启动不恢复旧胎压快照 | 只返回 1–3 轮时不能锁定，否则另外几轮长期空着；锁定后原生 FID/instrument 不能再覆盖；返回 bar 需 ×100 |
| 1.5.1.2 | 2693 | 2026-11-22 | 胎压降级：其他 BYD 车型原生 instrument 四轮缺失/异常（含 4094）时，从迪加本地 HTTP 补缺失轮位，不覆盖正常原生值 | 不同车型原生四轮 ID 不一致；迪加未装、8988 未开、超时都要静默回原生；4 轮并发但成功 5s、失败 15s 退避，不要高频重复打 |
| 1.5.1.1 | 2692 | 2026-11-22 | 修新车机 ADB 授权不弹窗：手动「一键启动 / 修复」改走 `connectForAuthorization`，`abortOnUnauthorised=false`，第二次 AUTH 真正发送 `AUTH_RSAPUBLICKEY` | 旧路径 `abort=true` 会在发公钥前终止，车机永远不弹「允许 USB 调试吗」；`adb_trusted` 门槛从未写入，不能拿它判已授权；自动授权仍关闭 |
| 1.5.1 | 2691 | 2026-11-21 | 公开正式版：休眠/重启后主动重绑通知监听，媒体修复节拍 10 分钟→2 分钟；繁体歌名按简体候选重试并清旧负缓存；双指空调 HUD 固定原厂深灰 | 休眠后媒体封面/歌词长时间空白；繁体歌名被负缓存误杀；HUD 跟随日夜模式会变色 |
| 1.5-public | 2690 | 2026-11-21 | 首次公开构建：独立 release 证书；恢复保活权限 | 使用独立 release 证书签名；构建需自行配置公开 release keystore |

### 许可变更（2026-11-22）

- 公开仓改为 **PolyForm Noncommercial License 1.0.0**：允许个人学习、研究、测试等非商业用途；禁止销售、付费分发、商业产品/服务集成。
- 商业使用需另行取得作者书面授权；完整条款见 `LICENSE`。
- 本次变更不改变当时 `1.5.1.2` APK 内容，该包 SHA-256 仍为 `74bdc7bc47e639c66b71a00e2148a2c50e739b2e277a14d50edec98623be5765`。

---

## 二、公开版高频坑

### 2.1 版本与签名

- 使用独立 release 证书和独立 versionCode（269x）。
- 仓库内不要放设备 ID、token、keystore 等私有信息。

### 2.2 ADB 授权不弹窗

- 症状：新车机上点「一键启动 / 修复」，车机不弹「允许 USB 调试吗」，拿不到 uid 2000。
- 根因：adblib 默认 `abortOnUnauthorised=true`，在发 `AUTH_RSAPUBLICKEY` 之前就终止。
- 修法：手动授权走 `connectForAuthorization`，`abortOnUnauthorised=false`；连接保持到用户点允许或 60s 超时。
- 不要打开自动授权：`AUTO_AUTH_ENABLED` 保持 false，避免开机/心跳重复弹窗。

### 2.3 胎压跨车型兼容

- 不同 BYD 车型的原生 instrument 四轮 ID 不一致，可能缺轮或返回 4094。
- 1.5.1.2 只补缺失轮位；1.5.1.3 改为迪加四轮完整才锁定，半套不锁定。
- 迪加返回 bar 时 `<10` 按 bar 处理并 ×100；kPa 直接使用。
- 锁定后原生 FID/instrument 和旧快照都不能再写胎压；迪加临时失败保留最后一次迪加值，不回退映射。
- 冷启动不要从旧快照恢复胎压，避免先亮旧映射错值；油耗/电耗快照不受影响。

### 2.4 全关之后又自己拉起卡片

- 症状：卡片功能全关，过一会儿仪表又出现空 `CardActivity`。
- 根因：`:guard` 和 shell 看门狗各自缓存了旧 SharedPreferences，没读跨进程 flag。
- 修法：私有 `ls_card_any.flag` + 公共 `/sdcard/clusterlab_card_any.txt` 双写；`:guard` 读 `cardAnyFromDisk()`；看门狗 `ensure_card()` 在 flag=0 时直接返回。
- 开关必须 `commit()` 同步落盘；只 `apply()` 时进程被杀会把全关回滚成开。

### 2.5 三指空调与双指缩放冲突

- 双指被空调截断会破坏地图/图片缩放；1.5.3 起只接受 3 指，1/2/4 指不参与，2 指透传。
- `finger-touch` 只在 `count >= 3` 时截断物理触摸并发质心采样；`AcFeature` 只在 `C,3` 亮 HUD。
- `AcFeature` 对象锁 + helper `flock` 单实例锁必须保留；adblib 超时重试带副作用的 `start` 会拉起两个 `ls-finger-touch`，出现两份 `finger-virtual`。

### 2.6 恢复链不要重复 heal

- 1.5.4.46 把 TICK 分快速窗/稳态/丢失三档，并给看门狗 60s 闸门；卡片心跳新鲜时跳过 `ClusterCardKeeper.heal`。
- 旧逻辑 TICK、心跳、看门狗都在扫，容易重复执行；调节拍时不要改恢复层级，先保证卡片心跳和看门狗职责边界。
- 渲染侧只做 `Rect` 复用这类低风险优化，不要为了省对象改绘制结果。

### 2.7 歌词与导航

- 歌词主源网易云先行 1.8s；超时/未命中才三源对冲，总预算 9s。
- 只有四源都干净返回「没有这首歌」才写 24h 负缓存；任一路网络/解析失败写 miss 会让歌在 24h 内被判死。
- 导航优先读 helper 从 `AmapService` 提取的 `mIsBYDMapNaving` 早信号；信号失效才走像素兜底，不要恢复每秒截屏。
- 小窗歌词只在行号/文本变化时重绘静态层；音乐关闭立即取消在途请求并作废旧 generation。

### 2.8 熄火保活与自动点击弹窗（1.5.6.2）

- 熄火保活必须走 uid2000：主进程 uid10218 调 `wakeUp`/`TurnBacklightOffWithLock` 会被直接拒绝；adblib 不通时不能静默降级 LocalChannel，失败只记日志、下轮重试（20s wakeUp / 10s 压背光 / 30s Wi-Fi+定位）。
- `service call power 9` 的 `wakeUp(long, int, String, String)` 需显式补齐 4 个参数（`i64 uptimeMillis i32 9 s16 ACC_ON s16 com.android.shell`）；`37 null` 压背光。事务码随固件版本可能变化，实车需先确认无 SecurityException。
- 保活只做持锁/唤醒/压背光/网络维持。
- 自动点击弹窗只点白名单两类弹窗（开机「智能领航设置成功」提示 + 远程导航推送弹窗）的「确定」；点位单点 `(330,308)`，首击 100ms + 重试间隔 100ms、最多 5 次；关闭开关即停探测释放性能，不能长期挂在无障碍事件上。

### 2.9 发布与升级

- 公开包必须用独立公开 release 证书签名；不得复用其他 keystore。
- 公开 versionCode 269x 是升级链：2690→2691→2692→2693→2694→2695→2696→2697→2698→2699。
- 历史 tag、Release、APK 只增不删；当前仓库保留 `1.5.6.2`、`1.5.4.46`、`1.5.4.6`、`1.5.3`。
- 发布前至少跑 `testReleaseUnitTest assembleRelease`，核对 `versionCode/versionName`、APK SHA-256 和公开证书；构建成功不等于实车通过。

---

## 三、源码与构建

公开源码在 `source/`，构建需要自己的公开 release keystore；仓库不提供私钥。构建方式见 `README.md`。
