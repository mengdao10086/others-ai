#!/usr/bin/env sh
# 防杀失效诊断测试.sh（PC 用 adb，手机用 MT 管理器终端本地 shell）
#
# 用法:
#   sh 防杀失效诊断测试.sh [包名] [--watch N]
#     包名         可选，默认 com.flydigi.waspwing.experimental
#     --watch N    可选，抓 N 秒实时 logcat 让用户复现（默认 8 秒；0 表示不抓）
#
# 运行环境:
#   PC：有 adb 且 adb devices 能看到设备时，自动走 adb shell
#   手机：无可用 adb 时，直接在本机跑 logcat/dumpsys/ps/content/dmesg（需 root）
#
# 环境变量:
#   ANDROID_SERIAL  PC 多设备时指定序列号
#
# 结果:
#   同目录 防杀失效诊断结果.log（脚本自己创建/覆盖）
#
# 说明:
#   - 只读诊断，不修改设备状态（不 force-stop、不 pm clear、不清 logcat）。
#   - 覆盖四组：① kill/exit-info/lmkd；② LSPosed 注入；③ 进程/userId/userTable；④ 按钮链 logcat。
#   - PC 需要 adb + 已连接设备；手机需要 root（su）。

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
运行环境:
  PC：有 adb 且已连接设备时自动走 adb
  手机：无可用 adb 时直接本地运行（需 root）
环境变量:
  ANDROID_SERIAL  PC 多设备时指定序列号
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

# ---------- 运行环境检测 ----------
ADB="adb"
MODE=phone
if command -v adb >/dev/null 2>&1 && adb devices 2>/dev/null | grep -qE '[[:space:]]device$'; then
    MODE=pc
    if [ -n "${ANDROID_SERIAL:-}" ]; then
        ADB="adb -s $ANDROID_SERIAL"
    fi
fi

HAS_TEE=0
if command -v tee >/dev/null 2>&1; then HAS_TEE=1; fi

: > "$OUT"
stamp() { date '+%Y-%m-%d %H:%M:%S'; }

# 输出到终端并追加到结果文件；无 tee 时用 >> 兜底
emit() {
    if [ "$HAS_TEE" -eq 1 ]; then
        tee -a "$OUT"
    else
        while IFS= read -r l; do
            printf '%s\n' "$l"
            printf '%s\n' "$l" >> "$OUT"
        done
    fi
}

section() { printf '\n[%s] ===== %s =====\n' "$(stamp)" "$*" | emit; }
line() { printf '[%s] %s\n' "$(stamp)" "$*" | emit; }

# 在设备（PC 模式）或本机（手机模式）执行一条命令串
run_sh() {
    if [ "$MODE" = pc ]; then
        line "\$ $ADB shell $1"
        $ADB shell "$1" 2>&1 | while IFS= read -r l; do
            printf '[%s] %s\n' "$(stamp)" "$l"
        done | emit
    else
        line "\$ $1"
        sh -c "$1" 2>&1 | while IFS= read -r l; do
            printf '[%s] %s\n' "$(stamp)" "$l"
        done | emit
    fi
}

# root 命令；命令体经 stdin 交给 root sh，绕开 su -c 对整串的引号处理。
# 若设备 su 不转发 stdin，可改用：su 0 sh -c "$1"
run_su() {
    if [ "$MODE" = pc ]; then
        line "\$ $ADB shell su -c sh <<< $1"
        printf '%s\n' "$1" | MSYS_NO_PATHCONV=1 $ADB shell su -c sh 2>&1 | while IFS= read -r l; do
            printf '[%s] %s\n' "$(stamp)" "$l"
        done | emit
    else
        line "\$ su -c sh <<< $1"
        printf '%s\n' "$1" | su -c sh 2>&1 | while IFS= read -r l; do
            printf '[%s] %s\n' "$(stamp)" "$l"
        done | emit
    fi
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
line "模式=$MODE（pc=adb，phone=本机）  包名=$PKG  watch=${WATCH}s  serial=${ANDROID_SERIAL:-默认}"

if [ "$MODE" = pc ]; then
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
else
    if ! to su -c id 2>/dev/null | grep -q "uid=0"; then
        line "错误: 需要 root（su -c id 未返回 uid=0）"
        echo "结果已写入: $OUT"
        exit 1
    fi
fi
line "root 检查通过"

# ---------- ① kill / exit-info / lmkd ----------
section "① 死因：am_kill / am_proc_died / exit-info / lmkd"
run_sh "logcat -b events -v time -d | grep -E 'am_kill|am_proc_died|am_low_memory|am_force_stop|am_anr|am_crash' | tail -120"
run_sh "dumpsys activity exit-info '$PKG' 2>/dev/null || echo 'exit-info 不可用（ROM 不支持）'"
run_su "dmesg | grep -iE \"lowmemorykiller|lmkd|kill\" | tail -50"

# ---------- ② LSPosed 注入 ----------
section "② LSPosed：模块是否注入 android / hook 是否报错"
run_sh "pm list packages | grep -i mengdao"
run_sh "dumpsys package com.mengdao.lsposedtoolkit 2>/dev/null | grep -E 'versionName|enabled'"
run_su "ls -l /data/adb/lspd/log/ 2>/dev/null; ls -l /data/adb/modules/lsposed/log/ 2>/dev/null"
run_su "grep -iE \"mengdao|NoSwipeToKillHook|PowerPolicyReader\" /data/adb/lspd/log/* 2>/dev/null | tail -120"
run_sh "logcat -v time -d | grep -E 'LSPosed|LSPosedFramework|mengdao|NoSwipeToKillHook|PowerPolicyReader' | tail -80"

# ---------- ③ 进程 / userId / userTable ----------
section "③ 进程 / userId / userTable"
run_sh "ps -A | grep '$PKG'"
run_sh "dumpsys activity processes | grep -A8 '$PKG'"
QUERY="content query --uri content://com.miui.powerkeeper.configure/userTable --where \"pkgName='$PKG'\""
run_sh "$QUERY"
run_sh "pm list users 2>/dev/null || true"

# ---------- ④ 按钮链 logcat ----------
section "④ 按钮链：doOneKeyClean / RecentsReceiver / ProcessSceneCleaner / killOnce / 旁路"
run_sh "logcat -v time -d | grep -E 'doOneKeyClean|RecentsReceiver|ProcessSceneCleaner|ProcessCleanerBase|killOnce|ProcessMemoryCleaner|ProcessKiller' | tail -200"

# 可选实时抓取（让用户在这一步点“清后台”按钮）
if [ "$WATCH" -gt 0 ]; then
    section "④b 实时 logcat（${WATCH}s，请现在点击“清后台”按钮复现）"
    PAT="am_kill|am_proc_died|am_low_memory|am_force_stop|am_anr|doOneKeyClean|RecentsReceiver|ProcessSceneCleaner|ProcessCleanerBase|killOnce|ProcessMemoryCleaner|ProcessKiller"
    if [ "$MODE" = pc ]; then
        LOGCAT="$ADB logcat"
    else
        LOGCAT="logcat"
    fi
    if command -v timeout >/dev/null 2>&1; then
        timeout "$WATCH" $LOGCAT -v time -b events -b main 2>&1 | grep -E "$PAT" | while IFS= read -r l; do
            printf '[%s] %s\n' "$(stamp)" "$l"
        done | emit
    else
        TMP="$DIR/.防杀失效诊断.watch.$$"
        $LOGCAT -v time -b events -b main > "$TMP" 2>&1 &
        LP=$!
        sleep "$WATCH"
        kill "$LP" 2>/dev/null
        wait "$LP" 2>/dev/null
        grep -E "$PAT" "$TMP" | while IFS= read -r l; do
            printf '[%s] %s\n' "$(stamp)" "$l"
        done | emit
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
