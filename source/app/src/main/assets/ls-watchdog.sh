#!/system/bin/sh
# 灵手 shell 侧看门狗（UID 2000 / DiLink 4.0）
#
# 为什么需要它：
#   App 内的多层守护（native daemon、:guard、RTC 心跳、BOOT_COMPLETED）全部跑在
#   com.byd.ls 自己的 UID 下。这台车机熄火是「整机 suspend」而不是断电，唤醒时没有任何
#   广播，BOOT_COMPLETED 永远不来；进程一旦被清，就没有任何东西能把它拉回来。
#   本脚本常驻在 UID 2000：只能被 suspend 冻结，不会被按 UID 清理，唤醒后 sleep 到期
#   立刻巡检 —— 这是唯一能覆盖「休眠唤醒」的一层。
#
# 1.5.4.35 熄火/点火的实车链路（2026-11-28 20:08 取证）：
#   熄火时 AccModeManagerService.killApplications() 以 "quickboot" 为由 force-stop 名单外应用
#   （灵手、迪友桌面、豆包语音键都在内；迪加靠 vanpss 调 setPkg2AccWhiteList 免死）。
#   点火后无障碍有两种坏态，各只有一种解法：
#     A. 组件卡在 Binding services（不在 Bound）—— 让进程彻底死一次（force-stop），系统自动清条目并重绑。
#     B. 既不在 Bound 也不在 Binding —— AMS 没有任何待处理 bind，只有名单变更事件才会触发重绑 → 翻转本服务名单项。
#   ACC OFF 期间拉起/bindService 都会被 ssc_skip 拦掉，任何动作无效，一律等 ACC ON。
#
# 用法：
#   sh /data/local/tmp/ls-watchdog.sh loop    # 常驻（单例）
#   sh /data/local/tmp/ls-watchdog.sh once    # 单次检查
#
# 日志：/data/local/tmp/ls-watchdog.log    单例：/data/local/tmp/ls-watchdog.pid

PKG=com.byd.ls
MAIN_PROC=com.byd.autovideo
# 主进程名 16 字符，/proc/<pid>/comm 会截断到 15；判活只能看 cmdline（全名+15 字符前缀都试）。
APP_UID=$(dumpsys package "$PKG" 2>/dev/null | sed -n 's/.*userId=\([0-9][0-9]*\).*/\1/p' | head -n 1)
# 1.5.4.44：/proc 根可覆盖，只为单测能喂假进程树；车机上永远是默认 /proc。
PROC=${PROC:-/proc}
A11Y=$PKG/$PKG.service.LsAccessibilityService
A11Y_SHORT=$PKG/.service.LsAccessibilityService
# 1.5.4.34：Bound 段打印的是服务 label（"label=灵手 · 全屏手势…"），不是组件名；组件名只出现在
# Enabled services 段。1.5.4.33 把匹配改成纯组件名后 a11y_bound() 恒为 false（实车 19:32 复盘）。
# 两种形式都认：label 行是本车 Q 固件的现实，组件名留给打印组件名的 ROM。
# 注意必须用 grep -E：本车 toybox grep 不支持 BRE 的 "\|"（实车验证 B=0 / C=1）。
A11Y_BOUND_MATCH='label=灵手|LsAccessibilityService'
MAIN=$PKG/.ui.MainActivity
BOOTRECV=$PKG/$PKG.receiver.BootReceiver
TICK=$PKG.cluster.TICK
RESTART=$PKG.action.RESTART
RESTARTRX=$PKG/$PKG.receiver.RestartReceiver
CARD=$PKG/$PKG.cluster.ui.CardActivity
NLS=$PKG/$PKG.cluster.data.MediaListener
LOG=/data/local/tmp/ls-watchdog.log
PIDFILE=/data/local/tmp/ls-watchdog.pid
STAMP=/data/local/tmp/ls-watchdog.a11y
HEAL=/data/local/tmp/ls-heal.req
TICKSTAMP=/data/local/tmp/ls-watchdog.tick   # 上一轮循环墙钟秒（识别休眠唤醒）
HEALHIST=/data/local/tmp/ls-watchdog.heal.hist  # 硬恢复时间戳，用于 10 分钟限流
CARD_FLAG=/sdcard/clusterlab_card_any.txt      # App 主进程写的卡片总开关，0=全关
SELF_APK=/data/local/tmp/ls-self.apk
SELF_TS=/data/local/tmp/ls-self-reinstall.ts
SELFHIST=/data/local/tmp/ls-self-reinstall.hist  # 本地重装时间戳，24h 内最多 3 次（1.5.4.33）
SELF_LOG=/data/local/tmp/ls-self-install.log
FLIPSTAMP=/data/local/tmp/ls-watchdog.flip   # 上次翻转名单的时间戳：10s 内不重复翻，避免 hard_recover 的两次 soft 连翻 4 次

log() { echo "$(date +%m-%d_%H:%M:%S) $*" >> "$LOG" 2>/dev/null; }

trimlog() {
  [ -f "$LOG" ] || return 0
  sz=$(wc -c < "$LOG" 2>/dev/null)
  set -- $sz
  sz=${1:-0}
  if [ "$sz" -gt 65536 ]; then
    tail -n 100 "$LOG" > "$LOG.tmp" 2>/dev/null && mv "$LOG.tmp" "$LOG"
  fi
}

# 冷启动保护：/data/local/tmp 的 TICKSTAMP 会跨重启保留，旧逻辑把“上次开机到本次开机”
# 的时间差误判成 suspend→resume，开机 60s 后直接 am force-stop 自己。
# uptime 足够短时只重置计时，不做硬恢复，也不重建还没 attach 的卡片窗口。
# 用 shell 内建 read 读 /proc/uptime，避免每轮 fork cut。
uptime_sec() {
  up=""
  IFS=' .' read -r up _ 2>/dev/null < /proc/uptime || return 1
  [ -n "$up" ] && echo "$up"
}

in_boot_guard() {
  up=$(uptime_sec); [ -n "$up" ] || return 1
  [ "$up" -lt 120 ]
}

# 系统把 ComponentName 写成 com.byd.ls/.service.X；工程里写全名。
# beta5 只比全名，车机回读短名 → 永远判“不在名单” → 每轮追加一份，
# 制造重复项并让 AMS 反复 bind。两种写法都认。
a11y_in_list() {
  case ":$1:" in
    *":$A11Y:"*|*":$A11Y_SHORT:"*) return 0 ;;
  esac
  return 1
}

alive() {
  # 主进程名 com.byd.autovideo 是 16 字符，Linux comm 会截断到 15，不能按 comm 判活；
  # 这里按 /proc/<pid>/cmdline 完整匹配，排除 native 守护（comm=ls.guard），并用
  # App UID 排除其它同 cmdline 的残留进程。pidof 同时试全名和 15 字符前缀。
  #
  # 1.5.7 CPU：loop 热路径用 CACHED_PID 做内建复核，零 fork；只有 PID 失效才走
  # pidof/扫描 /proc。FAST_CHECK 只有常驻 loop 会打开，单测保持原逐次判活语义。
  MAIN_PID=""
  cand=""
  if [ "${FAST_CHECK:-0}" = "1" ] && [ -n "${CACHED_PID:-}" ]; then
    p=$CACHED_PID
    if [ -r "$PROC/$p/cmdline" ]; then
      c=""
      IFS= read -r -d "" c 2>/dev/null < "$PROC/$p/cmdline" || :
      if [ "$c" = "$MAIN_PROC" ]; then
        cm=""
        IFS= read -r cm 2>/dev/null < "$PROC/$p/comm" || :
        if [ "$cm" != "ls.guard" ]; then
          uid=""
          if [ -n "$APP_UID" ] && [ -r "$PROC/$p/status" ]; then
            while IFS= read -r l; do
              case "$l" in
                Uid:*) set -- $l; uid=$2; break ;;
              esac
            done < "$PROC/$p/status"
          fi
          if [ -z "$APP_UID" ] || [ -z "$uid" ] || [ "$uid" = "$APP_UID" ]; then
            MAIN_PID=$p
            return 0
          fi
        fi
      fi
    fi
  fi
  # pidof 全名在 16 字符时可能匹配不到（内核 comm 截断）；再试 15 字符前缀。
  cand=$(pidof "$MAIN_PROC" 2>/dev/null) $(pidof "${MAIN_PROC%?}" 2>/dev/null)
  if [ -z "$cand" ]; then
    # 裁剪版 toybox 没有 pidof 时，直接扫 /proc；只在没有候选时走这条慢路径。
    for d in "$PROC"/[0-9]*; do
      [ -d "$d" ] || continue
      p=${d##*/}
      [ -r "$d/cmdline" ] || continue
      # 用 shell 内建 read 读首个 NUL 分隔参数，不能再起 tr|head：车机上每条
      # toybox 管线约 43ms CPU，pidof 无候选全扫 200+ 进程会顶满单核。
      c=""
      IFS= read -r -d "" c 2>/dev/null < "$d/cmdline" || :
      [ "$c" = "$MAIN_PROC" ] && cand="$cand $p"
    done
  fi
  [ -n "$cand" ] || return 1
  for p in $cand; do
    if [ ! -r "$PROC/$p/cmdline" ]; then
      # cmdline 读不到（受限环境）：保守判活，宁可漏拉不可狂拉。
      MAIN_PID=$p
      CACHED_PID=$p
      return 0
    fi
    c=""
    IFS= read -r -d "" c 2>/dev/null < "$PROC/$p/cmdline" || :
    if [ -z "$c" ]; then
      # cmdline 读不到（受限环境）：保守判活，宁可漏拉不可狂拉。
      MAIN_PID=$p
      CACHED_PID=$p
      return 0
    fi
    [ "$c" = "$MAIN_PROC" ] || continue
    cm=""
    IFS= read -r cm 2>/dev/null < "$PROC/$p/comm" || :
    [ "$cm" = "ls.guard" ] && continue
    if [ -n "$APP_UID" ]; then
      uid=""
      if [ -r "$PROC/$p/status" ]; then
        while IFS= read -r l; do
          case "$l" in
            Uid:*) set -- $l; uid=$2; break ;;
          esac
        done < "$PROC/$p/status"
      fi
      [ -z "$uid" ] || [ "$uid" = "$APP_UID" ] || continue
    fi
    MAIN_PID=$p
    CACHED_PID=$p
    return 0
  done
  return 1
}

# 进程启动时长（秒），解析失败返回 -1。
# beta5 实车教训：13:12:19 刚拉起，13:12:45 App 请求硬恢复就 force-stop；
# 进程只活了 26s，force-stop 把通知监听解绑，系统 10 分钟后才重绑，歌词空 10 分钟。
# 刚起 5 分钟内绝不 force-stop，交给 ensure_a11y 继续软重绑。
process_age_sec() {
  alive || { echo -1; return; }
  # 首选内建路径：读 /proc/<pid>/stat 第 22 字段 starttime 与 /proc/uptime 算年龄，
  # 避免每 5s fork 一次 ps|awk。读不到时回退旧 ps 路径（单测假 pid 走这里）。
  line=""
  if IFS= read -r line 2>/dev/null < "$PROC/$MAIN_PID/stat"; then
    rest=${line##*) }
    i=1
    start=""
    for f in $rest; do
      if [ "$i" -eq 20 ]; then start=$f; break; fi
      i=$((i + 1))
    done
    if [ -n "$start" ]; then
      up=""
      IFS=' .' read -r up _ 2>/dev/null < /proc/uptime
      if [ -n "$up" ]; then
        age=$((up - start / 100))
        [ "$age" -lt 0 ] && age=0
        echo "$age"
        return
      fi
    fi
  fi
  et=$(ps -A -o PID,ETIME 2>/dev/null | awk -v pid="$MAIN_PID" '$1==pid {print $2; exit}')
  [ -n "$et" ] || { echo -1; return; }
  # ps 输出异常（某些 toybox 只给 PID+NAME）时不要把它塞进算术表达式。
  case "$et" in *[!0-9:-]*) echo -1; return ;; esac
  days=0
  case "$et" in
    *-*) days=${et%%-*}; et=${et#*-};;
  esac
  secs=$(printf '%s\n' "$et" | awk -F: '{if (NF==3) print $1*3600+$2*60+$3; else if (NF==2) print $1*60+$2; else print $1}')
  [ -n "$secs" ] || secs=0
  echo $((days * 86400 + secs))
}

# 1.5.4.35：ACC OFF 期间系统刚以 quickboot 杀过本包，此时拉起进程 / bindService 都被 ssc_skip 拦
# （实车 20:08:43 连续 Unable to bind），任何恢复动作无效，只会误判悬空并触发重装。
# mDirty 的 bit0 = ACC（1=on，0=off）。dumpsys 失败时按「不知道」返回假，走原逻辑。
acc_off() {
  dumpsys accmodemanager 2>/dev/null | grep -qE "^[[:space:]]*mDirty=0"
}

# 进程不在：只发显式广播拉起，绝不 am start 主界面（会弹主界面）。
# shell 发的广播默认带 EXCLUDE_STOPPED_PACKAGES，被 ROM 清理过的包处于 stopped 态时
# 一条都收不到 —— 必须显式加 -f 0x20（FLAG_INCLUDE_STOPPED_PACKAGES），这是以前
# "广播无效" 的唯一原因。
ensure_process() {
  alive && return 0
  acc_off && return 0
  # 1.5.4.39：进程不在、但系统侧还挂着本服务的 Binding 悬空记录（指向已死进程）时，
  # 直接拉起会让新进程继承这条死记录，只能再 force-stop 一次。实车 22:18 唤醒：
  # 22:18:24 检测 → 拉起 → 撞悬空 → 等 10s 年龄门槛 → 22:18:38 force-stop → 22:18:57 才绑，共 33s。
  # 进程本来就不在，force-stop 不会打断任何绑定，相当于用一次空操作换掉一次无效启动 + 10s 等待。
  if a11y_binding; then
    log "进程不在且 Binding 悬空，先 force-stop 清死记录"
    am force-stop "$PKG" >/dev/null 2>&1
  else
    log "进程不在，发 RESTART 广播拉起（静默）"
  fi
  am broadcast -a "$RESTART" -n "$RESTARTRX" -f 0x20 >/dev/null 2>&1
  sleep 2
  if alive; then log "RESTART 拉起成功"; return 0; fi
  log "RESTART 无效，发 TICK 广播（带 stopped 标志）"
  am broadcast -a "$TICK" -n "$BOOTRECV" -f 0x20 >/dev/null 2>&1
  sleep 2
  if alive; then log "TICK 拉起成功"; return 0; fi
  # 休眠唤醒后系统会用 ssc_skip 拦掉广播和 bindService，但 shell 的显式 Activity 启动仍可放行。
  # 只拉 display 1 的仪表卡片，不碰主界面；FLAG_INCLUDE_STOPPED_PACKAGES 用于清 stopped 态。
  log "广播均被拦截，直接拉仪表卡片（display 1）"
  am start-activity --display 1 -f 0x04000020 -n "$CARD" >/dev/null 2>&1
  sleep 2
  if alive; then log "直接拉起成功"; return 0; fi
  log "拉起失败，等下一轮（不弹界面）"
}

# 手势前台服务被系统掐掉：交给 BootReceiver 的 TICK 分支补（non-exported 服务不能被 shell 直启）
ensure_gesture() {
  alive || return 0
  n=$(dumpsys activity services "$PKG" 2>/dev/null | grep -c "GlobalGestureService")
  [ "$n" -gt 0 ] && return 0
  log "手势服务不在，TICK 补拉"
  am broadcast -a "$TICK" -n "$BOOTRECV" -f 0x20 >/dev/null 2>&1
}

# 卡片窗口不在 display 1：普通 am start 对已回收窗口是空操作，必须带 CLEAR_TASK
ensure_card() {
  alive || return 0
  in_boot_guard && return 0
  # 全关后 App 仍有主进程和手势服务，但仪表卡片不能存在；flag=0 时
  # 连空 Activity 都不拉。文件不存在时保持旧行为（兼容升级瞬间）。
  [ "$(cat "$CARD_FLAG" 2>/dev/null)" = "0" ] && return 0
  # 与 Card.CHECK_WIN 同一口径：只数窗口行，避免 dumpsys 其它段落提到类名造成误判
  n=$(dumpsys window windows 2>/dev/null | grep "Window #" | grep -c "cluster.ui.CardActivity")
  [ "$n" -gt 0 ] && return 0
  log "卡片窗口不在，重建 display 1"
  am start-activity --display 1 -f 0x04000000 -n "$CARD" >/dev/null 2>&1
}

# 无障碍：不在名单就合并写回；在名单但 Bound 段里没有 → 按坏态分治（1.5.4.35）：
#   Binding 悬空 → hard_recover（force-stop 解悬空）；既不 Bound 也不 Binding → 翻转名单项。
# 两者都不再直接重装；ACC OFF 期间不动。
ensure_a11y() {
  cur=$(settings get secure enabled_accessibility_services 2>/dev/null)
  if ! a11y_in_list "$cur"; then
    case "$cur" in
      null|"") new="$A11Y_SHORT" ;;
      *) new="$cur:$A11Y_SHORT" ;;
    esac
    log "无障碍不在名单，合并写回"
    settings put secure enabled_accessibility_services "$new" >/dev/null 2>&1
    settings put secure accessibility_enabled 1 >/dev/null 2>&1
    return 0
  fi
  en=$(settings get secure accessibility_enabled 2>/dev/null)
  [ "$en" = "1" ] || settings put secure accessibility_enabled 1 >/dev/null 2>&1
  alive || return 0
  ds=$(dumpsys accessibility 2>/dev/null)
  bound=$(printf %s "$ds" | awk "/Bound services/{f=1;next} /Enabled services/{f=0} f" | grep -cE "$A11Y_BOUND_MATCH")
  if [ "$bound" -gt 0 ]; then rm -f "$STAMP"; return 0; fi
  # 单次判不出来不动手：dumpsys 偶发缺段，连续两轮才算真故障
  if [ ! -f "$STAMP" ]; then
    echo 1 > "$STAMP" 2>/dev/null
    log "无障碍疑似未绑定（bound=0），下一轮复核"
    return 0
  fi
  rm -f "$STAMP" 2>/dev/null
  log "无障碍连续两轮未绑定（名单已含本服务）"
  if acc_off; then
    log "ACC OFF，不做恢复动作（等 ACC ON）"
    return 0
  fi
  if a11y_binding; then
    log "Binding 悬空 → 交给硬恢复（force-stop 解悬空）"
    hard_recover 1
  else
    soft_rebind_a11y || hard_recover 1
  fi
}

# 1.4.102：硬恢复 —— 由本脚本（UID 2000，独立进程）执行。
# App 自己用 adblib 跑「force-stop 自己」时，杀进程会掐掉 socket，adbd 对整个会话发
# SIGHUP → 后半段 RESTART 根本没执行（1.4.94–1.4.99 全栽在这）。本脚本是外部进程，
# 杀 App 不影响它跑完后半段。
a11y_bound() {
  dumpsys accessibility 2>/dev/null | awk "/Bound services/{f=1;next} /Enabled services/{f=0} f" | grep -qE "$A11Y_BOUND_MATCH"
}

# AMS 正在 bind（Binding services 段里有灵手）：此时 force-stop 只会把绑定打断。
a11y_binding() {
  dumpsys accessibility 2>/dev/null | grep "Binding services" | grep -q "LsAccessibilityService"
}

# 休眠唤醒后 AMS 可能把 ServiceRecord 清掉，只留下 Binding services 里的悬空条目。
# 1.5.4.33 曾对这种态直接重装；1.5.4.35 实车证明让进程死一次即可解（force-stop），重装只作兜底。
media_listener_ok() {
  dumpsys notification --noredact 2>/dev/null |
    awk '/Live notification listeners/{f=1;next} /Snoozed notification listeners/{f=0} f' |
    grep -q "$PKG"
}

# 唤醒后系统可能只保留 NLS 的悬空记录，不重新 bind；切歌时新通知才会触发绑定。
# 用 shell 的 disallow/allow 主动重绑，通常不需要重装 App。
media_listener_rebind() {
  log "唤醒后通知监听未绑定，shell disallow/allow 重绑"
  cmd notification disallow_listener "$NLS" >/dev/null 2>&1
  sleep 1
  cmd notification allow_listener "$NLS" >/dev/null 2>&1
  sleep 2
}

# 车机熄火/亮屏是 quickboot，不是长休眠：看门狗经常来不及用墙钟 gap 识别。
# 新进程起来 120s 内先做无损重绑：A11Y 按坏态分治（Binding 悬空 / 翻名单），NLS 走 allow 二次重试。
# 1.5.4.35：ACC OFF 期间一律不动；A11Y 仍停在 Binding 悬空时交给 hard_recover（force-stop），不再重装。
quick_wake_repair() {
  in_boot_guard && return 0
  age=$(process_age_sec)
  [ "$age" -ge 0 ] && [ "$age" -lt 120 ] || return 0
  if a11y_bound && media_listener_ok; then return 0; fi
  acc_off && return 0

  if ! a11y_bound; then
    if a11y_binding; then
      # 1.5.4.36：悬空态温和重绑不可能成功（实车 20:22:55 连跑 4 次全是无效动作），
      # 直接交给下面的硬恢复分支，省掉 2 次 dumpsys + 1 次名单读。
      log "唤醒后无障碍未绑定且 Binding 悬空，跳温和重绑直接硬恢复"
    else
      log "唤醒后无障碍未绑定，先温和重绑"
      soft_rebind_a11y && log "唤醒后无障碍温和重绑成功"
    fi
  fi

  if ! media_listener_ok; then
    media_listener_rebind
    if ! media_listener_ok; then
      log "通知监听第一次重绑未生效，再试一次"
      media_listener_rebind
    fi
  fi

  if a11y_bound && media_listener_ok; then
    log "唤醒后重绑已恢复"
    return 0
  fi

  ab=0; a11y_bound && ab=1
  ml=0; media_listener_ok && ml=1
  if [ "$ab" = "0" ] && a11y_binding; then
    log "唤醒后仍异常(a11y=$ab nls=$ml, A11Y Binding 悬空)，交给硬恢复（force-stop 解悬空）"
    hard_recover 1 1
  else
    log "唤醒后仍异常(a11y=$ab nls=$ml)，等下一轮重绑"
  fi
}

reinstall_self() {
  now=$(date +%s 2>/dev/null); [ -n "$now" ] || return 0
  last=$(cat "$SELF_TS" 2>/dev/null); [ -n "$last" ] || last=0
  if [ $((now - last)) -lt 1800 ]; then
    log "本地重装冷却中(<30min)，跳过"
    return 0
  fi
  # 1.5.4.33：滚动 24h 内最多 3 次。半绑是本车 AMS 侧的慢性状态（H1），
  # 救不回来时无限重装只会反复触发包扫描 + MY_PACKAGE_REPLACED，拖累同机其它应用。
  self_reinstall_allowed || { log "24h 内本地重装已达 3 次，停止自动重装（等用户手动修复）"; return 0; }
  # 每次重装前都从当前安装包刷新副本，避免 /data/local/tmp 里残留旧版本 APK。
  p=$(pm path "$PKG" 2>/dev/null | head -1 | cut -d: -f2)
  [ -n "$p" ] || { log "本地重装跳过：拿不到 base.apk"; return 0; }
  cp "$p" "$SELF_APK" 2>/dev/null || { log "本地重装跳过：复制 base.apk 失败"; return 0; }
  echo "$now" > "$SELF_TS" 2>/dev/null
  echo "$now" >> "$SELFHIST" 2>/dev/null
  log "无障碍 Binding 悬空，执行本地重装恢复（零流量）"
  pm install -r -d "$SELF_APK" > "$SELF_LOG" 2>&1
  sleep 8
  am broadcast -a "$RESTART" -n "$RESTARTRX" -f 0x20 >/dev/null 2>&1
  sleep 3
  if alive; then log "本地重装后进程已起"; else log "本地重装后进程未起，等下一轮"; fi
}

# 滚动 24h 内最多 3 次本地重装（与 hard_recover_allowed 同一套时间戳账本写法）。
self_reinstall_allowed() {
  now=$(date +%s 2>/dev/null); [ -n "$now" ] || return 0
  [ -f "$SELFHIST" ] || : > "$SELFHIST"
  tmp="$SELFHIST.tmp"
  : > "$tmp" 2>/dev/null
  n=0
  while read -r ts; do
    [ -n "$ts" ] || continue
    if [ $((now - ts)) -lt 86400 ]; then
      echo "$ts" >> "$tmp" 2>/dev/null
      n=$((n + 1))
    fi
  done < "$SELFHIST"
  mv "$tmp" "$SELFHIST" 2>/dev/null
  [ "$n" -lt 3 ]
}

# 1.5.0-beta5：硬恢复前先做一次无损重绑。成功就不 force-stop；这是 beta4 自杀循环的第一道闸。
# 1.5.4.33：只「补名单 + enabled=1」，不再摘/回自己的条目——那是对共享名单的
# read-modify-write，会与迪加 b1 的写回互相覆盖（迪友桌面偶发丢无障碍的来源之一），
# 且半绑态下摘/回实测无效（1.4.91/1.4.92）。
# 1.5.4.35：实测把「半绑」拆成两种坏态后分治——Binding 悬空时翻名单确实无效；
# 但「既不 Bound 也不 Binding」时 AMS 没有待处理 bind，只有翻名单才会触发重绑
# （实车 20:10:52 翻转 → 20:10:58 Bound；此前 1.5.4.34 在这个态上死锁 2 分钟）。
soft_rebind_a11y() {
  alive || return 1
  cur=$(settings get secure enabled_accessibility_services 2>/dev/null)
  if ! a11y_in_list "$cur"; then
    # 1.5.0-beta5：不在名单先合并写回再判定。开机/刚 force-stop 后名单尚未写回，
    # 属"没写上"不是"绑坏了"；直接判失败会把刚拉起的过程误杀（beta4 自杀点之一）。
    case "$cur" in
      null|"") new="$A11Y_SHORT" ;;
      *) new="$cur:$A11Y_SHORT" ;;
    esac
    log "硬恢复前发现不在名单，先合并写回"
    settings put secure enabled_accessibility_services "$new" >/dev/null 2>&1
  elif [ "$(settings get secure accessibility_enabled 2>/dev/null)" = "1" ]; then
    if a11y_binding; then
      log "名单已含本服务且 enabled=1，Binding 悬空时翻名单无效（不摘除）"
      return 1
    fi
    # 进程刚起 10s 内不翻：给系统自然绑定留时间，也避开点火后 startAccOn 的拦截窗口。
    age=$(process_age_sec)
    if [ "$age" -ge 0 ] && [ "$age" -lt 10 ]; then
      log "进程仅 ${age}s，先等系统自然绑定"
      return 1
    fi
    flip_a11y_list
    return $?
  fi
  settings put secure accessibility_enabled 1 >/dev/null 2>&1
  sleep 2
  a11y_bound
}

# 1.5.4.35：既不在 Bound 也不在 Binding —— AMS 没有任何待处理的 bind，只有名单变更事件才会
# 触发 updateServicesLocked → bindLocked。只翻自己一条：先写「去掉自己的其余名单」（其余服务
# 保持 enabled，AMS 不会解绑它们——实车两次翻转迪+方控/迪友桌面始终 Bound），再把自己放回最前。
# 两次写入间留 1 秒让 AMS 处理完变更；其余名单为空时不翻（那会短暂关掉整机无障碍）。
flip_a11y_list() {
  now=$(date +%s 2>/dev/null); [ -n "$now" ] || return 1
  last=$(cat "$FLIPSTAMP" 2>/dev/null); [ -n "$last" ] || last=0
  if [ $((now - last)) -lt 10 ]; then
    log "名单刚翻过($((now - last))s 前)，不重复翻"
    return 1
  fi
  cur=$(settings get secure enabled_accessibility_services 2>/dev/null)
  case "$cur" in null|"") return 1 ;; esac
  others=""
  oldifs=$IFS; IFS=:
  for x in $cur; do
    [ "$x" = "$A11Y" ] || [ "$x" = "$A11Y_SHORT" ] || others="${others:+$others:}$x"
  done
  IFS=$oldifs
  [ -n "$others" ] || { log "名单里只有本服务，不翻转（避免关掉整机无障碍）"; return 1; }
  echo "$now" > "$FLIPSTAMP" 2>/dev/null
  log "既不在 Bound 也不在 Binding，翻转本服务名单项触发系统重绑"
  settings put secure enabled_accessibility_services "$others" >/dev/null 2>&1
  sleep 1
  settings put secure enabled_accessibility_services "$A11Y_SHORT:$others" >/dev/null 2>&1
  sleep 4
  a11y_bound
}

# 10 分钟内最多 1 次 force-stop；超过后只保留温和重绑，避免反复自杀。
hard_recover_allowed() {
  now=$(date +%s 2>/dev/null); [ -n "$now" ] || return 0
  [ -f "$HEALHIST" ] || : > "$HEALHIST"
  tmp="$HEALHIST.tmp"
  : > "$tmp" 2>/dev/null
  n=0
  while read -r ts; do
    [ -n "$ts" ] || continue
    if [ $((now - ts)) -lt 600 ]; then
      echo "$ts" >> "$tmp" 2>/dev/null
      n=$((n + 1))
    fi
  done < "$HEALHIST"
  mv "$tmp" "$HEALHIST" 2>/dev/null
  # 1.5.4.37：由 1 次/10min 放宽到 2 次/10min。实车 20:33:44 确认悬空后，
  # 因 20:24 那次刚用过额度，force-stop 被卡到 20:34:14（白等 36s）。
  # 悬空只有在 10s 年龄门槛后才动手，且 force-stop 后 12s 复核，不会自激。
  [ "$n" -lt 2 ]
}

record_hard_recover() {
  now=$(date +%s 2>/dev/null)
  [ -n "$now" ] && echo "$now" >> "$HEALHIST" 2>/dev/null
  return 0
}

hard_recover() {
  wait_s=${1:-1}
  ignore_boot=${2:-0}
  if [ "$ignore_boot" != "1" ] && in_boot_guard; then
    rm -f "$HEAL" 2>/dev/null
    log "冷启动保护期内，跳过硬恢复(wait=${wait_s}s)"
    return 0
  fi

  # 1.4.169 的卡片窗口判据已移除：卡片在不在不能代表无障碍健康。
  # 无障碍已绑定 → 不做任何破坏性动作。
  if a11y_bound; then
    rm -f "$HEAL" "$STAMP" 2>/dev/null
    log "无障碍已绑定，跳过硬恢复(wait=${wait_s}s)"
    return 0
  fi
  if acc_off; then
    rm -f "$HEAL" "$STAMP" 2>/dev/null
    log "ACC OFF，跳过硬恢复(wait=${wait_s}s)"
    return 0
  fi

  # 进程已经不在时，force-stop 没有意义；只拉起，不制造一次假“自杀”。
  if ! alive; then
    rm -f "$HEAL" "$STAMP" 2>/dev/null
    log "进程不在，先拉起，不做硬恢复(wait=${wait_s}s)"
    ensure_process
    return 0
  fi

  # 1.5.4.36：坏态分治的顺序也要分。Binding 悬空时两次温和重绑 100% 无效
  # （实车 20:22:55/20:23:07/20:23:27 每轮 4 次判定全空跑），所以先判悬空再决定：
  # 悬空 → 不做温和重绑，直接进 force-stop 分支；非悬空 → 才走两次温和重绑。
  age=$(process_age_sec)
  stuck=0
  if a11y_binding; then
    stuck=1
    # 进程刚起 10s 内先等：此时 Binding 还可能是正常绑定在建立（正常 1–2s 完成）。
    # 1.5.4.35 用 60s，实车 20:23:44 还在等，整个坏态拖了 90s。
    if [ "$age" -ge 0 ] && [ "$age" -lt 10 ]; then
      rm -f "$HEAL" "$STAMP" 2>/dev/null
      log "A11Y 停在 Binding services，进程仅 ${age}s，等 10s 后再判"
      return 0
    fi
    log "A11Y 停在 Binding services（悬空），跳过温和重绑直接 force-stop"
  else
    # 先无损重绑（两次快速尝试）；成功则本次不杀进程。
    if soft_rebind_a11y; then
      rm -f "$HEAL" "$STAMP" 2>/dev/null
      log "温和重绑成功，跳过硬恢复(wait=${wait_s}s)"
      return 0
    fi
    log "第 1 次温和重绑未成功，1 秒后重试"
    sleep 1
    if soft_rebind_a11y; then
      rm -f "$HEAL" "$STAMP" 2>/dev/null
      log "第 2 次温和重绑成功，跳过硬恢复(wait=${wait_s}s)"
      return 0
    fi
    log "两次温和重绑均未成功，进入硬恢复判断"
  fi

  # 进程刚起不足 5 分钟：force-stop 只会打断正在建立的绑定。
  # beta5 实车 13:12:19 拉起、13:12:45 被硬恢复，通知监听随即解绑，歌词空 10 分钟。
  # Binding 悬空不受此限：上面的 10s 门槛已经把刚拉起的进程保护过了。
  if [ "$stuck" != 1 ] && [ "$age" -ge 0 ] && [ "$age" -lt 300 ]; then
    rm -f "$HEAL" "$STAMP" 2>/dev/null
    log "进程启动仅 ${age}s（<300s），拒绝 force-stop，交给下一轮软重绑"
    return 0
  fi

  if ! hard_recover_allowed; then
    rm -f "$HEAL" "$STAMP" 2>/dev/null
    log "硬恢复限流：10 分钟内已 2 次，跳过(wait=${wait_s}s)"
    return 0
  fi

  record_hard_recover
  rm -f "$HEAL" "$STAMP" 2>/dev/null
  log "硬恢复开始(wait=${wait_s}s)"
  am force-stop "$PKG" >/dev/null 2>&1
  sleep "$wait_s"
  am broadcast -a "$RESTART" -n "$RESTARTRX" -f 0x20 >/dev/null 2>&1
  sleep 2
  # force-stop 后立即做一次无障碍巡检；不要等下一轮 60s。
  ensure_a11y
  ensure_card
  sleep 3
  if alive; then
    log "硬恢复：进程已起"
  else
    am broadcast -a "$TICK" -n "$BOOTRECV" -f 0x20 >/dev/null 2>&1
    sleep 2
    alive && log "硬恢复：TICK 拉起成功" || log "硬恢复：拉起失败，等下一轮"
  fi
  # 实车 force-stop → Bound 用了 21s（19:57:45 → 19:58:06）；等够再判，别把还在建的绑定当失败。
  sleep 12
  if a11y_bound; then log "硬恢复成功：a11y 已绑定"; return 0; fi
  # 不再第二次 force-stop：第一次杀进程已经把包置为 stopped，再杀一次只会
  # 把刚起来的进程重新打断，AMS 更不会重建绑定。
  # 悬空条目仍在（force-stop 没清掉）才用重装兜底；其余交给下一轮按坏态分治。
  if a11y_binding; then
    log "硬恢复后仍 Binding 悬空，本地重装兜底（30min 冷却 / 24h 最多 3 次）"
    reinstall_self
    return 0
  fi
  log "硬恢复后仍未绑定，留给下一轮 ensure_a11y 温和重绑"
  return 0
}

# App 侧兜底请求文件（只在看门狗自己没来得及动手时才用）
hard_heal() {
  [ -f "$HEAL" ] || return 0
  log "收到 App 硬恢复请求"
  # hard_recover 内部先做无损重绑；失败才在 2 次/10 分钟限流内 force-stop。
  hard_recover 1 1
}

# 1.4.102：休眠唤醒检测 —— 循环被 suspend 冻住，resume 后墙钟会跳。
# 1.5.0-beta5：这里只做无损巡检，不再直接 force-stop。beta4 现场 22:42:36
# 把 78 秒循环延迟误判成唤醒，硬恢复把主进程杀了；唤醒恢复交给 ensure_a11y 和
# App 的显式请求（hard_heal）处理。
# 当前墙钟秒。loop 热路径打开 USE_EPOCH_TIME 后用 mksh 的 $EPOCHREALTIME（零 fork）；
# 单测/无该变量的 shell 回退 date，保证 FAKE_NOW 桩继续生效。
wall_now() {
  if [ "${USE_EPOCH_TIME:-0}" = "1" ] && [ -n "${EPOCHREALTIME:-}" ]; then
    WALL_NOW=${EPOCHREALTIME%%.*}
  else
    WALL_NOW=$(date +%s 2>/dev/null)
  fi
}

resume_check() {
  wall_now; now=$WALL_NOW; [ -n "$now" ] || return 0
  if in_boot_guard; then
    echo "$now" > "$TICKSTAMP" 2>/dev/null
    return 0
  fi
  last=""
  IFS= read -r last 2>/dev/null < "$TICKSTAMP" || :
  [ -n "$last" ] || last=$now
  echo "$now" > "$TICKSTAMP" 2>/dev/null
  gap=$((now - last))
  [ "$gap" -gt 60 ] || return 0
  log "检测到休眠唤醒(gap=${gap}s) → 先温和重绑，不硬杀"
  ensure_process
  ensure_a11y
  ensure_card
}

once() {
  resume_check
  ensure_process
  quick_wake_repair
  hard_heal
  ensure_gesture
  ensure_card
  ensure_a11y
}

# ---------------- loop：单例 + 周期巡检 ----------------
if [ "$1" = "loop" ]; then
  # 1.4.103：单例改用 mkdir 原子锁（pidfile 会被 rm/覆盖，历史上曾同时跑 5 个实例）
  LOCK=/data/local/tmp/ls-watchdog.lock
  if ! mkdir "$LOCK" 2>/dev/null; then
    old=$(cat "$LOCK/pid" 2>/dev/null)
    if [ -n "$old" ] && kill -0 "$old" 2>/dev/null; then
      log "已有看门狗 pid=$old（lock 持有者），本实例退出"
      exit 0
    fi
    rm -rf "$LOCK" 2>/dev/null
    mkdir "$LOCK" 2>/dev/null || { log "拿锁失败，本实例退出"; exit 0; }
  fi
  echo $$ > "$LOCK/pid" 2>/dev/null
  # 1.5.4.37：实车 20:33:39 起日志每行出现两次 → 两个实例同时跑。mkdir 抢锁有 TOCTOU：
  # 两个新实例同时判「旧 pid 已死」，各自 rm -rf + mkdir 都能成功 → 两把「锁」。
  # 写完 pid 后隔 1s 复核归属，并让退出只摘自己的锁。
  sleep 1
  if [ "$(cat "$LOCK/pid" 2>/dev/null)" != "$$" ]; then
    log "抢锁冲突（pid 已被改写），本实例退出"
    exit 0
  fi
  echo $$ > "$PIDFILE"
  trap '[ "$(cat $LOCK/pid 2>/dev/null)" = "$$" ] && rm -rf $LOCK; [ "$(cat $PIDFILE 2>/dev/null)" = "$$" ] && rm -f $PIDFILE; exit 0' EXIT INT TERM
  trimlog
  log "===== LOOP START pid=$$ ====="
  # 1.5.7 CPU：热循环全部走内建/I-O 缓存；休眠 gap 用 EPOCHREALTIME 不再 fork date。
  USE_EPOCH_TIME=1
  FAST_CHECK=1
  CACHED_PID=""
  ensure_process
  quick_wake_repair
  ensure_gesture
  ensure_card
  ensure_a11y
  n=0
  while true; do
    resume_check
    sleep 5
    n=$((n + 1))
    # 稳态只剩 sleep 一个外部进程；日志/手势/卡片/无障碍巡检降到低频兜底。
    if [ $((n % 12)) -eq 0 ]; then trimlog; fi
    ensure_process
    quick_wake_repair
    hard_heal
    if [ $((n % 6)) -eq 0 ]; then ensure_gesture; fi
    if [ $((n % 12)) -eq 0 ]; then ensure_card; fi
    if [ $((n % 12)) -eq 0 ]; then ensure_a11y; fi
  done
elif [ "$1" = "once" ] || [ -z "$1" ]; then
  once
fi
