# 发布清单

| 项 | 值 |
|---|---|
| 分发类型 | 公开版 |
| 版本 | 1.5.9 |
| versionCode | 2702 |
| 包名 | `com.byd.ls` |
| 主进程名 | 运行时 `com.byd.ls`（与包名一致）；`applicationInfo.processName=com.byd.autovideo` 仅用于 quickboot `AccOffWhite` 白名单匹配 |
| APK | `apk/lingshou-1.5.9.apk` |
| APK 大小 | 1,635,979 B |
| APK SHA256 | `db65cc6fe3a69f8868773c7b14551d19ec71552fa7cff771eabd57e41624541a` |
| 签名 | 独立 release 证书，证书 SHA-256 `3920e540903d9be162d43c534c5cb8d0fc7c611c07d5036fd6e0176661780843` |
| 权限 | 保留 `WAKE_LOCK`、`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`；`LocalActionReceiver` 不导出，`RestartReceiver` 只接收 `com.byd.ls.action.RESTART` |
| ADB 授权 | 用户点「一键获取ADB」走 `connectForAuthorization`（`abortOnUnauthorised=false`）；自动授权关闭 |
| ADB 调试入口 | 设置页「打开 ADB 调试」按多媒体版本分流：旧固件直达 ADB 设置页，新固件走测试工具页 |
| 熄火保活 | 设置页「熄火保活」开关；ACC OFF 时主进程持锁、经 adblib(uid2000) 调 `service call power 9`（wakeUp）/`37 null`（压背光）；唤醒按 20s→60s→120s 退避，网络恢复即拉活，装了 Tailscale（`com.tailscale.ipn`）时等待 `tun0` 在线 |
| 自动点击弹窗 | 手势页右列底部开关；仅识别开机「智能领航设置成功」提示与远程导航推送弹窗，点「确定」；关闭即停止探测并释放性能 |
| 设置页 | 手势 / 仪表 / 设置三标签；设置页第一行两列（ADB 授权｜打开 ADB 调试），下方维护卡（日志/压制小迪/BYD 日志）与熄火保活卡整宽顺排 |
| 维护项 | 压制小迪开关（`readfd.dex` + STOP 广播）、BYD 诊断日志加固（`byd-log-toggle.sh` 开机/亮屏重放） |
| 胎压 | 迪加 `127.0.0.1:8988` 四轮完整返回优先并锁定；5s 无完整返回才走原生映射；锁定后不回退映射 |
| 卡片 | 全关时跨进程 flag=0，`:guard` 与 shell 看门狗都跳过，不拉空 `CardActivity`；重开任一卡片恢复；静止态按数据显示变化重绘，息屏/不可见暂停刷新 |
| 车辆信息卡片 | 仪表页右列油耗卡 + 胎压卡合并为一张卡，带总开关；综合油耗/本次油耗/本次电耗/胎压/状态文字各自独立开关 |
| 状态元素 | 「状态元素」统一入口调整油耗/胎压/状态文字的颜色、大小、粗细、描边；状态文字与油耗/胎压解耦 |
| 回收强度 | 状态行显示「回收标准 / 回收较大」，数据取 `Setting.SET_DR_ENERGY_FB` → `OPERATION_MODE` → `INSTRUMENT_MODE` 首个有效值 |
| 手势 | 三指左右滑=风量，上下滑=温度；1/2/4 指不参与，2 指透传 |
| 导航 | `AmapService` 早信号优先；信号失效才走像素兜底，减少每秒截屏 |
| 歌词 | 主源先行 1.8s、三源对冲、9s 总预算；QQ/酷狗同名同时长候选回退；音乐关闭立即取消；大窗当前句完整折行、上下句仅完整句块、超高自动缩字号 |
| 源码 | `source/`，公开版源码快照 |
| 版本历史 | `VERSION_HISTORY.md`，公开版逐版变更与踩坑记录 |
| 旧版本 | 历史 tag、Release、旧 APK 只增不删；仓库保留 `1.5.4.46`、`1.5.4.6`、`1.5.3` |
| 许可 | PolyForm Noncommercial License 1.0.0（仅限非商业使用；商业使用需另行授权） |

公开版固定包名 `com.byd.ls`，使用独立 release 签名。首次安装直接安装 APK；已装 1.5.8 及更早公开版可直接升级到 1.5.9。
