#!/usr/bin/env bash
# 防杀失效诊断测试.sh（PC 侧 adb 脚本，Git Bash）
#
# 用法:
#   sh 防杀失效诊断测试.sh [包名] [--watch N]
#     包名         可选，默认 com.flydigi.waspwing.experimental
#     --watch N    可选，抓 N 秒实时 logcat 让用户复现（默认 8 秒；0 表示不抓）
#
# 环境变量:
#   ANDROID_SERIAL  多设备时指定序列号，例如 ANDROID_SERIAL=xxxx sh ...
#
# 结果:
#   同目录 防杀失效诊断结果.log（脚本自己创建/覆盖）
#
# 说明:
#   - 只读诊断，不修改设备状态（不 force-stop、不 pm clear、不清 logcat）。
#   - 覆盖四组：① kill/exit-info/lmkd；② LSPosed 注入；③ 进程/userId/userTable；④ 按钮链 logcat。
#   - 需要 adb + 已连接设备 + root（su）。

set -u

DIR=$(cd "$(dirname "$0")" && pwd)
OUT="$DIR/防杀失效诊断结果.log"

PKG="com.flydigi.waspwing.experimental"
PKG_EXPLICIT=0
WATCH=8

usage() {
    cat <<EOF
用法: sh $(basename "$0") [包名] [--watch N]
  包名         可选，默认 com.flydigi.waspwing.experimental
  --watch N    可选，抓 N 秒实时 logcat 让用户复现（默认 8 秒；0 表示不抓）
环境变量:
  ANDROID_SERIAL  多设备时指定序列号
结果:
  $OUT
EOF
}

while [ $# -gt 0 ]; do
    case "$1" in
        --watch)
            [ $# -ge 2 ] || { echo "--watch 需要秒数"; exit 1; }
            WATCH="$2"; shift 2 ;;
        -h|--help)
            usage; exit 0 ;;
        -*)
            echo "未知参数: $1"; usage; exit 1 ;;
        *)
            if [ "$PKG_EXPLICIT" -eq 0 ]; then PKG="$1"; PKG_EXPLICIT=1; else echo "多余参数: $1"; usage; exit 1; fi
            shift ;;
    esac
done

case "$PKG" in
    *[!A-Za-z0-9._:]*) echo "包名含非法字符: $PKG"; exit 1 ;;
esac
case "$WATCH" in
    ''|*[!0-9]*) echo "--watch 必须是整数秒"; exit 1 ;;
esac

ADB="adb"
if [ -n "${ANDROID_SERIAL:-}" ]; then
    ADB="adb -s $ANDROID_SERIAL"
fi

: > "$OUT"
stamp() { date '+%F %T'; }
section() { printf '\n[%s] ===== %s =====\n' "$(stamp)" "$*" | tee -a "$OUT"; }
line() { printf '[%s] %s\n' "$(stamp)" "$*" | tee -a "$OUT"; }

# 把命令输出逐行加时间戳后 tee 到结果日志
adb_run() {
    line "\$ $ADB $*"
    $ADB "$@" 2>&1 | while IFS= read -r l; do
        printf '[%s] %s\n' "$(stamp)" "$l"
    done | tee -a "$OUT"
}

# su 命令：MSYS_NO_PATHCONV=1 防止 Git Bash 把 /data/... 转成 Windows 路径
adb_su() {
    line "\$ $ADB shell su -c \"$*\""
    MSYS_NO_PATHCONV=1 $ADB shell "su -c '$*'" 2>&1 | while IFS= read -r l; do
        printf '[%s] %s\n' "$(stamp)" "$l"
    done | tee -a "$OUT"
}

# 可选 timeout（没有就不加）
to() {
    if command -v timeout >/dev/null 2>&1; then
        timeout 10 "$@"
    else
        "$@"
    fi
}

# ---------- 前置检查 ----------
section "防杀失效诊断 开始"
line "包名=$PKG  watch=${WATCH}s  serial=${ANDROID_SERIAL:-默认}"

if ! command -v adb >/dev/null 2>&1; then
    line "错误: 未找到 adb（请把 platform-tools 加入 PATH）"
    echo "结果已写入: $OUT"
    exit 1
fi

if ! $ADB get-state 2>/dev/null | grep -q device; then
    line "错误: 未连接设备，或有多台设备未设置 ANDROID_SERIAL"
    echo "结果已写入: $OUT"
    exit 1
fi

if ! to $ADB shell "su -c id" 2>/dev/null | grep -q "uid=0"; then
    line "错误: 需要 root（su -c id 未返回 uid=0）"
    echo "结果已写入: $OUT"
    exit 1
fi
line "root 检查通过"

# ---------- ① kill / exit-info / lmkd ----------
section "① 死因：am_kill / am_proc_died / exit-info / lmkd"
adb_run shell "logcat -b events -v time -d | grep -E 'am_kill|am_proc_died|am_low_memory|am_force_stop|am_anr|am_crash' | tail -120"
adb_run shell "dumpsys activity exit-info '$PKG' 2>/dev/null || echo 'exit-info 不可用（ROM 不支持）'"
adb_su "dmesg | grep -iE \"lowmemorykiller|lmkd|kill\" | tail -50"

# ---------- ② LSPosed 注入 ----------
section "② LSPosed：模块是否注入 android / hook 是否报错"
adb_run shell "pm list packages | grep -i mengdao"
adb_run shell "dumpsys package com.mengdao.lsposedtoolkit 2>/dev/null | grep -E 'versionName|enabled'"
adb_su "ls -l /data/adb/lspd/log/ 2>/dev/null; ls -l /data/adb/modules/lsposed/log/ 2>/dev/null"
adb_su "grep -iE \"mengdao|NoSwipeToKillHook|PowerPolicyReader\" /data/adb/lspd/log/* 2>/dev/null | tail -120"
adb_run logcat -v time -d | grep -E "LSPosed|LSPosedFramework|mengdao|NoSwipeToKillHook|PowerPolicyReader" | tail -80

# ---------- ③ 进程 / userId / userTable ----------
section "③ 进程 / userId / userTable"
adb_run shell "ps -A | grep '$PKG'"
adb_run shell "dumpsys activity processes | grep -A8 '$PKG'"
QUERY="content query --uri content://com.miui.powerkeeper.configure/userTable --where \"pkgName='$PKG'\""
adb_run shell "$QUERY"
adb_run shell "pm list users 2>/dev/null || true"

# ---------- ④ 按钮链 logcat ----------
section "④ 按钮链：doOneKeyClean / RecentsReceiver / ProcessSceneCleaner / killOnce / 旁路"
adb_run shell "logcat -v time -d | grep -E 'doOneKeyClean|RecentsReceiver|ProcessSceneCleaner|ProcessCleanerBase|killOnce|ProcessMemoryCleaner|ProcessKiller' | tail -200"

# 可选实时抓取（让用户在这一步点“清后台”按钮）
if [ "$WATCH" -gt 0 ]; then
    section "④b 实时 logcat（${WATCH}s，请现在点击“清后台”按钮复现）"
    PAT="am_kill|am_proc_died|am_low_memory|am_force_stop|am_anr|doOneKeyClean|RecentsReceiver|ProcessSceneCleaner|ProcessCleanerBase|killOnce|ProcessMemoryCleaner|ProcessKiller"
    if command -v timeout >/dev/null 2>&1; then
        timeout "$WATCH" $ADB logcat -v time -b events -b main 2>&1 | grep -E "$PAT" | while IFS= read -r l; do
            printf '[%s] %s\n' "$(stamp)" "$l"
        done | tee -a "$OUT"
    else
        TMP="$DIR/.防杀失效诊断.watch.$$"
        $ADB logcat -v time -b events -b main > "$TMP" 2>&1 &
        LP=$!
        sleep "$WATCH"
        kill "$LP" 2>/dev/null
        wait "$LP" 2>/dev/null
        grep -E "$PAT" "$TMP" | while IFS= read -r l; do
            printf '[%s] %s\n' "$(stamp)" "$l"
        done | tee -a "$OUT"
        rm -f "$TMP"
    fi
fi

# ---------- 判读提示 ----------
section "判读提示"
line "1) am_kill 的 reason 是 swipe up / one key clean / garbage clean / ProcessSceneCleaner → 走 killOnce 正门。"
line "   若该 app 一直是“无限制”且进程仍死，优先查：LSPosed 是否勾选“系统框架(android)”、模块是否启用、system_server 是否重启过（模块更新后必须重启）。"
line "2) reason 是 low memory / lmkd → LMK 后门；reason 是 force-stop / kill background / ProcessMemoryCleaner / PeriodicCleaner → 旁路后门。"
line "3) userTable 行必须 bgControl=noRestrict；userId 必须与 ps/dumpsys 里的进程 userId 一致；分身/工作资料要单独查。"
line "4) LSPosed 日志里没有 (system)[com.mengdao...] 不能证明未注入（成功不打日志），但出现 install failed / killOnce check failed / power policy query failed 就是硬证据。"
line "5) 若 am_kill 没有记录，用 exit-info 和 dmesg lmkd 交叉判断；仍无记录时，重点怀疑 LMK/native cleaner。"
line "6) 本次诊断只读，未修改设备状态。"

section "防杀失效诊断 结束"
line "结果文件: $OUT"
echo "结果已写入: $OUT"
