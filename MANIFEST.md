# 发布清单

| 项 | 值 |
|---|---|
| 分发类型 | 公开版 |
| 版本 | 1.5.6.2 |
| versionCode | 2699 |
| 包名 | `com.byd.ls` |
| 主进程名 | `com.byd.autovideo`（`android:process`，仅进程名伪装；包名保持 `com.byd.ls`） |
| APK | `apk/lingshou-1.5.6.2.apk` |
| APK 大小 | 1,580,217 B |
| APK SHA256 | `8cc4221e7f21dac7de5647be4b0b5106e8477e3c4f0424c1498eb1629b232751` |
| 签名 | 独立 release 证书，证书 SHA-256 `3920e540903d9be162d43c534c5cb8d0fc7c611c07d5036fd6e0176661780843` |
| 远程调试 | 已整体移除：源码/组件/WebSocket 依赖均不存在，无 relay/bootstrap/operator、无入站端口 |
| 权限 | 保留 `WAKE_LOCK`、`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`；无 `ACTION_RPC`；`LocalActionReceiver` 不导出，`RestartReceiver` 只接收 `com.byd.ls.action.RESTART` |
| ADB 授权 | 公开版保留手动授权路径：用户点「一键获取ADB」走 `connectForAuthorization`（`abortOnUnauthorised=false`）；自动授权关闭 |
| ADB 调试入口 | 设置页「打开 ADB 调试」按多媒体版本分流：旧固件直达 ADB 设置页，新固件走测试工具页 |
| 熄火保活 | 设置页开关；ACC OFF 时主进程持锁、经 adblib(uid2000) 调 `service call power 9`（wakeUp）/`37 null`（压背光，无 Tailscale 分支）并每 30s 补 Wi-Fi/定位；ACC ON 恢复 |
| 自动点击弹窗 | 手势页右列底部开关；仅识别开机「智能领航设置成功」提示与远程导航推送弹窗，点「确定」；关闭即停止探测并释放性能 |
| 设置页 | 手势 / 仪表 / 设置三标签；设置页第一行两列（ADB 授权｜打开 ADB 调试），下方维护卡（日志/压制小迪/BYD 日志）与熄火保活卡整宽顺排 |
| 维护项 | 压制小迪开关（`readfd.dex` + STOP 广播）、BYD 诊断日志加固（`byd-log-toggle.sh` 开机/亮屏重放） |
| 不包括 | 远程调试、Root/Fission 提权、优化仪表主题挂载、ADAS 组合卡片（含 10 张 combo 图与 `FeatureGate.combo`） |
| 胎压 | 迪加 `127.0.0.1:8988` 四轮完整返回优先并锁定；5s 无完整返回才走原生映射；锁定后不回退映射 |
| 卡片 | 全关时跨进程 flag=0，`:guard` 与 shell 看门狗都跳过，不拉空 `CardActivity`；重开任一卡片恢复 |
| 手势 | 三指左右滑=风量，上下滑=温度；1/2/4 指不参与，2 指透传 |
| 导航 | `AmapService` 早信号优先；信号失效才走像素兜底，减少每秒截屏 |
| 歌词 | 主源先行 1.8s、三源对冲、9s 总预算；QQ/酷狗同名同时长候选回退；音乐关闭立即取消 |
| 源码 | `source/`，公开版源码快照 |
| 版本历史 | `VERSION_HISTORY.md`，公开版逐版变更与踩坑记录 |
| 旧版本 | 历史 tag、Release、旧 APK 只增不删；仓库保留 `1.5.4.46`、`1.5.4.6`、`1.5.3` |
| 私钥 | 已排除，不在仓库内 |
| 许可 | PolyForm Noncommercial License 1.0.0（仅限非商业使用；商业使用需另行授权） |

公开版固定包名 `com.byd.ls`，使用独立 release 签名。首次安装直接安装 APK；已装 1.5.4.46 及更早公开版可直接升级到 1.5.6.2。
